package farm

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// ---- state the page reads -------------------------------------------------------------------

object Status {
    @Volatile var online: Boolean = false
    @Volatile var paused: Boolean = false
    @Volatile var since: Long = 0L // epoch ms of the current farm session
    @Volatile var personaName: String = ""
    @Volatile var avatarUrl: String = ""
    @Volatile var steamId: String = ""
    @Volatile var hours2w: String = ""
    @Volatile var apps: List<Map<String, String>> = emptyList()
}

private val http = OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build()

private fun httpGet(url: String): String? = runCatching {
    http.newCall(Request.Builder().url(url).get().build()).execute().use { r ->
        if (r.isSuccessful) r.body?.string() else null
    }
}.getOrNull()

private fun xmlTag(xml: String, tag: String): String? =
    Regex("<$tag><!\\[CDATA\\[(.*?)\\]\\]></$tag>").find(xml)?.groupValues?.get(1)
        ?: Regex("<$tag>(.*?)</$tag>").find(xml)?.groupValues?.get(1)

/** Public profile XML: avatar + display name. Works regardless of game-details privacy. */
private fun fetchProfile(steamId: String) {
    val xml = httpGet("https://steamcommunity.com/profiles/$steamId/?xml=1") ?: return
    xmlTag(xml, "avatarFull")?.let { Status.avatarUrl = it }
    xmlTag(xml, "personaName")?.let { Status.personaName = it }
}

private fun storeField(json: String, name: String): String =
    Regex("\"$name\":\"(.*?)\"").find(json)?.groupValues?.get(1)?.replace("\\/", "/") ?: ""

/** Store appdetails: name + header image per AppID. */
private fun fetchApp(appId: Int): Map<String, String> {
    val json = httpGet("https://store.steampowered.com/api/appdetails?appids=$appId&filters=basic&l=english")
    val fallback = "https://cdn.cloudflare.steamstatic.com/steam/apps/$appId/header.jpg"
    if (json == null) return mapOf("appId" to appId.toString(), "name" to "App $appId", "image" to fallback)
    return mapOf(
        "appId" to appId.toString(),
        "name" to storeField(json, "name").ifEmpty { "App $appId" },
        "image" to storeField(json, "header_image").ifEmpty { fallback },
    )
}

/** Community games XML only works with public game details; yields nothing otherwise. */
private fun fetchHours(steamId: String) {
    val xml = httpGet("https://steamcommunity.com/profiles/$steamId/games?tab=all&xml=1&l=english") ?: return
    if (!xml.contains("<games>")) return
    Regex("<hoursPlayed2W>(\\d+)</hoursPlayed2W>").find(xml)?.groupValues?.get(1)?.let { Status.hours2w = it }
}

fun refreshMeta(steamId: String) {
    runCatching {
        fetchProfile(steamId)
        fetchHours(steamId)
        Status.apps = Config.apps.map { fetchApp(it) }
        log("Dashboard meta refreshed: ${Status.apps.joinToString { it["name"].orEmpty() }}")
    }.onFailure { log("Dashboard meta fetch failed: ${it.message}") }
}

private fun jsonStr(v: String): String {
    val e = v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", "")
    return "\"$e\""
}

private fun statusJson(): String {
    val apps = Status.apps.joinToString(",") {
        """{"appId":${it["appId"]},"name":${jsonStr(it["name"].orEmpty())},"image":${jsonStr(it["image"].orEmpty())}}"""
    }
    return """{"online":${Status.online},"paused":${Status.paused},"since":${Status.since},""" +
        """"personaName":${jsonStr(Status.personaName)},"avatarUrl":${jsonStr(Status.avatarUrl)},""" +
        """"steamId":${jsonStr(Status.steamId)},"hours2w":${jsonStr(Status.hours2w)},""" +
        """"farmName":${jsonStr(Config.name)},"apps":[$apps]}"""
}

// ---- auth -----------------------------------------------------------------------------------

private val sessions = ConcurrentHashMap<String, Long>()
private val rnd = SecureRandom()

private fun newSession(): String {
    val bytes = ByteArray(24)
    rnd.nextBytes(bytes)
    val id = bytes.joinToString("") { "%02x".format(it) }
    sessions[id] = System.currentTimeMillis()
    return id
}

private fun sessionOf(ex: HttpExchange): String? {
    val cookie = ex.requestHeaders.getFirst("Cookie") ?: return null
    val m = Regex("sid=([0-9a-f]{48})").find(cookie) ?: return null
    val id = m.groupValues[1]
    return if (sessions.containsKey(id)) id else null
}

private fun respond(ex: HttpExchange, code: Int, body: String, contentType: String, setCookie: String? = null) {
    if (setCookie != null) ex.responseHeaders.add("Set-Cookie", setCookie)
    ex.responseHeaders.add("Content-Type", contentType)
    val bytes = body.toByteArray()
    ex.sendResponseHeaders(code, bytes.size.toLong())
    ex.responseBody.use { it.write(bytes) }
}

private fun handleApi(ex: HttpExchange) {
    val path = ex.requestURI.path
    val isPost = ex.requestMethod == "POST"

    // login / logout work without a session
    if (path == "/api/login" && isPost) {
        val form = ex.requestBody.readAllBytes().decodeToString()
        val pass = Regex("(^|&)pass=([^&]*)").find(form)?.groupValues?.get(2) ?: ""
        val decoded = java.net.URLDecoder.decode(pass, "UTF-8")
        val expected = Config.panelPassword
        if (expected != null && decoded == expected) {
            respond(ex, 200, "ok", "text/plain", "sid=${newSession()}; HttpOnly; Path=/; SameSite=Lax; Max-Age=86400")
        } else {
            respond(ex, 401, "wrong password", "text/plain")
        }
        return
    }
    if (path == "/api/logout") {
        sessionOf(ex)?.let { sessions.remove(it) }
        respond(ex, 200, "ok", "text/plain", "sid=; HttpOnly; Path=/; Max-Age=0")
        return
    }

    if (path == "/api/status" && !isPost) {
        respond(ex, 200, statusJson(), "application/json; charset=utf-8")
        return
    }

    // everything below requires the panel session
    if (sessionOf(ex) == null) {
        respond(ex, 401, "unauthorized", "text/plain")
        return
    }

    val e = engine
    when {
        path == "/api/pause" && isPost && e != null -> { e.pause(); respond(ex, 200, "ok", "text/plain") }
        path == "/api/resume" && isPost && e != null -> { e.resume(); respond(ex, 200, "ok", "text/plain") }
        path == "/api/reconnect" && isPost && e != null -> { e.reconnect(); respond(ex, 200, "ok", "text/plain") }
        path == "/api/settings" && isPost && e != null -> {
            val form = ex.requestBody.readAllBytes().decodeToString()
            fun field(n: String): String {
                val raw = Regex("(^|&)$n=([^&]*)").find(form)?.groupValues?.get(2) ?: return ""
                return java.net.URLDecoder.decode(raw.replace("+", "%20"), "UTF-8")
            }
            val err = e.applySettings(field("apps"), field("name"))
            if (err == "ok") respond(ex, 200, "ok", "text/plain")
            else respond(ex, 400, err, "text/plain; charset=utf-8")
        }
        else -> respond(ex, 404, "not found", "text/plain")
    }
}

// ---- pages ----------------------------------------------------------------------------------

private fun resource(name: String): String = runCatching {
    val stream = Thread.currentThread().contextClassLoader?.getResourceAsStream(name)
        ?: object {}.javaClass.getResourceAsStream(name)
    stream?.readAllBytes()?.decodeToString() ?: "<h1>$name missing</h1>"
}.getOrDefault("<h1>$name missing</h1>")

private val DASHBOARD: String by lazy { resource("/dashboard.html") }
private val LOGIN: String by lazy { resource("/login.html") }

/** Render free tier needs an open port; serve the dashboard + panel on it. */
fun keepAliveServer() {
    val port = (System.getenv("PORT") ?: "8080").toInt()
    val server = HttpServer.create(java.net.InetSocketAddress("0.0.0.0", port), 0)

    server.createContext("/api") { ex -> handleApi(ex) }

    server.createContext("/") { ex ->
        if (sessionOf(ex) != null) {
            respond(ex, 200, DASHBOARD, "text/html; charset=utf-8")
        } else {
            respond(ex, 200, LOGIN, "text/html; charset=utf-8")
        }
    }

    server.executor = Executors.newFixedThreadPool(4)
    server.start()
    log("dashboard on :$port (panel ${if (Config.panelPassword != null) "protected" else "OPEN — set STEAM_PASS or PANEL_PASSWORD"})")
}
