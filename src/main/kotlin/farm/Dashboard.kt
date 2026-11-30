package farm

import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// ---- state the page reads -------------------------------------------------------------------

object Status {
    @Volatile var online: Boolean = false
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
        Status.apps = FARM_APPS.map { fetchApp(it) }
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
    return """{"online":${Status.online},"since":${Status.since},"personaName":${jsonStr(Status.personaName)},""" +
        """"avatarUrl":${jsonStr(Status.avatarUrl)},"steamId":${jsonStr(Status.steamId)},""" +
        """"hours2w":${jsonStr(Status.hours2w)},"farmName":${jsonStr(FARM_NAME)},"apps":[$apps]}"""
}

// ---- page -----------------------------------------------------------------------------------

private val PAGE: String = runCatching {
    val stream = Thread.currentThread().contextClassLoader?.getResourceAsStream("/dashboard.html")
        ?: object {}.javaClass.getResourceAsStream("/dashboard.html")
    stream?.readAllBytes()?.decodeToString() ?: "<h1>dashboard.html missing</h1>"
}.getOrDefault("<h1>dashboard.html missing</h1>")

/** Render free tier needs an open port; serve the dashboard on it. */
fun keepAliveServer() {
    val port = (System.getenv("PORT") ?: "8080").toInt()
    val server = HttpServer.create(java.net.InetSocketAddress("0.0.0.0", port), 0)

    server.createContext("/api/status") { exchange ->
        val body = statusJson().toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    server.createContext("/") { exchange ->
        val body = PAGE.toByteArray()
        exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    server.executor = Executors.newFixedThreadPool(4)
    server.start()
    log("dashboard on :$port")
}
