package farm

import com.sun.net.httpserver.HttpServer
import `in`.dragonbra.javasteam.base.ClientMsgProtobuf
import `in`.dragonbra.javasteam.enums.EMsg
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserver.CMsgClientGamesPlayed
import `in`.dragonbra.javasteam.steam.authentication.AuthPollResult
import `in`.dragonbra.javasteam.steam.authentication.AuthSessionDetails
import `in`.dragonbra.javasteam.steam.handlers.steamuser.LogOnDetails
import `in`.dragonbra.javasteam.steam.handlers.steamuser.SteamUser
import `in`.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOffCallback
import `in`.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback
import `in`.dragonbra.javasteam.steam.steamclient.SteamClient
import `in`.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager
import `in`.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback
import `in`.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback
import `in`.dragonbra.javasteam.steam.handlers.steamfriends.SteamFriends
import `in`.dragonbra.javasteam.enums.EPersonaState
import `in`.dragonbra.javasteam.types.SteamID
import `in`.dragonbra.javasteam.util.log.LogListener
import `in`.dragonbra.javasteam.util.log.LogManager
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path
import java.security.Security
import java.util.concurrent.CompletionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.CompletableFuture

/** Headless authenticator: always prefers the "approve in Steam app" push; never touches stdin. */
class PushAuthenticator : `in`.dragonbra.javasteam.steam.authentication.IAuthenticator {
    override fun getDeviceCode(previousCodeWasIncorrect: Boolean): CompletableFuture<String> =
        CompletableFuture.failedFuture(IllegalStateException(
            "Steam wants a Guard code, but there is no stdin here. " +
                "Approve the login in the Steam app instead, or run once locally and set REFRESH_TOKEN."
        ))

    override fun getEmailCode(email: String?, previousCodeWasIncorrect: Boolean): CompletableFuture<String> =
        CompletableFuture.failedFuture(IllegalStateException(
            "Steam sent a code to email ($email). Run once locally to log in, then set REFRESH_TOKEN."
        ))

    override fun acceptDeviceConfirmation(): CompletableFuture<Boolean> = CompletableFuture.completedFuture(true)
}

// ---- config from env / defaults ------------------------------------------------------------

val STEAM_USER: String = System.getenv("STEAM_USER") ?: ""
val STEAM_PASS: String = System.getenv("STEAM_PASS") ?: ""
val FARM_APPS: List<Int> = (System.getenv("FARM_APPS") ?: "")
    .split(',', ' ', '\n')
    .mapNotNull { it.trim().toIntOrNull() }
    .distinct()
val FARM_NAME: String = System.getenv("FARM_NAME")?.trim() ?: ""

/** Pre-obtained refresh token (recommended on Render: its disk is wiped on every restart). */
val REFRESH_TOKEN: String = System.getenv("REFRESH_TOKEN")?.trim() ?: ""

/** Refresh token + guard data persist here so restarts don't need the password again. */
val TOKEN_FILE: Path = Path.of(
    System.getenv("TOKEN_FILE") ?: "token.txt"
)

fun log(msg: String) = println("[${java.time.LocalTime.now().withNano(0)}] $msg")

fun main() {
    Security.removeProvider("BC")
    Security.insertProviderAt(BouncyCastleProvider(), 1)

    LogManager.addListener(object : LogListener {
        override fun onLog(source: Class<*>, message: String?, t: Throwable?) {
            log("J/${source.simpleName}: ${message ?: ""}${t?.let { " -> $it" } ?: ""}")
        }

        override fun onError(source: Class<*>, message: String?, t: Throwable?) {
            log("J/${source.simpleName} ERROR: ${message ?: ""}${t?.let { " -> $it" } ?: ""}")
        }
    })

    if (STEAM_USER.isEmpty() || (STEAM_PASS.isEmpty() && REFRESH_TOKEN.isEmpty() && !Files.exists(TOKEN_FILE))) {
        log("FATAL: set STEAM_USER and either REFRESH_TOKEN or STEAM_PASS")
        // keep the web service alive so Render doesn't kill the deploy; nothing will farm though
        keepAliveServer()
        return
    }

    Thread {
        val engine = FarmEngine()
        engine.run()
    }.apply { name = "farm-main"; start() }

    keepAliveServer()
}

/** Render free tier needs an open port; answer OK to everything. */
private fun keepAliveServer() {
    val port = (System.getenv("PORT") ?: "8080").toInt()
    val server = HttpServer.create(java.net.InetSocketAddress("0.0.0.0", port), 0)
    server.createContext("/") { exchange ->
        val body = "OK".toByteArray()
        exchange.responseHeaders.add("Content-Type", "text/plain")
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }
    server.start()
    log("keep-alive server on :$port")
}

// ---- the engine -----------------------------------------------------------------------------

class FarmEngine : Closeable {

    private val client = SteamClient()
    private val user = client.getHandler<SteamUser>()!!
    private val friends = client.getHandler<SteamFriends>()!!
    private val manager = CallbackManager(client)

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "farm-scheduler").apply { isDaemon = true }
    }

    @Volatile private var running = false
    @Volatile private var wantStop = false
    private var reconnectAttempts = 0
    private var steamId: SteamID? = null

    private var guardData: String? = null
    private var refreshToken: String = REFRESH_TOKEN.ifEmpty {
        if (Files.exists(TOKEN_FILE)) runCatching {
            val lines = Files.readString(TOKEN_FILE).lines()
            guardData = lines.getOrNull(1)?.takeIf { it.isNotBlank() }
            lines.getOrNull(0).orEmpty()
        }.getOrDefault("") else ""
    }

    private val subscriptions = listOf(
        manager.subscribe<ConnectedCallback> { onConnected() },
        manager.subscribe<DisconnectedCallback> { onDisconnected(it) },
        manager.subscribe<LoggedOnCallback> { onLoggedOn(it) },
        manager.subscribe<LoggedOffCallback> { onLoggedOff(it) },
    )

    init {
        scheduler.scheduleWithFixedDelay({
            if (client.isConnected) sendGamesPlayed()
        }, 10, 10, TimeUnit.MINUTES)
    }

    fun run() {
        if (running) return
        running = true
        wantStop = false
        reconnectAttempts = 0
        Thread({ while (running) manager.runWaitCallbacks(500) }, "farm-callbacks").apply { start() }
        connect()
    }

    override fun close() {
        wantStop = true
        running = false
        if (client.isConnected) user.logOff() else client.disconnect()
        subscriptions.forEach { runCatching { it.close() } }
        scheduler.shutdownNow()
    }

    private fun saveToken(token: String, newGuard: String?) {
        guardData = newGuard
        Files.writeString(TOKEN_FILE, token + (guardData?.let { "\n$it" } ?: ""))
    }

    private fun connect() {
        log("Connecting to Steam…")
        client.connect()
    }

    private fun scheduleReconnect() {
        if (!running) return
        val delay = 5L shl reconnectAttempts.coerceAtMost(6)
        reconnectAttempts++
        log("Disconnected. Reconnecting in ${delay}s")
        scheduler.schedule({ connect() }, delay, TimeUnit.SECONDS)
    }

    private fun onConnected() {
        reconnectAttempts = 0
        if (refreshToken.isNotEmpty()) {
            log("Logging on with stored refresh token")
            logOn(refreshToken)
            return
        }
        val details = AuthSessionDetails().apply {
            username = STEAM_USER
            password = STEAM_PASS
            persistentSession = true
            guardData = guardData
            // No stdin on a host: approve through the Steam mobile app push instead of typing a code.
            authenticator = PushAuthenticator()
        }
        log("Authenticating with credentials…")
        try {
            client.authentication.beginAuthSessionViaCredentials(details).whenComplete { session, err ->
                if (err != null) return@whenComplete fail(unwrap(err))
                session.pollingWaitForResult().whenComplete { poll, err2 ->
                    if (err2 != null) return@whenComplete fail(unwrap(err2))
                    onAuthenticated(poll)
                }
            }
        } catch (e: Exception) {
            fail(e.message ?: e.toString())
        }
    }

    private fun onAuthenticated(poll: AuthPollResult) {
        log("Authenticated as ${poll.accountName}")
        if (System.getenv("PRINT_TOKEN") == "true") {
            log("REFRESH_TOKEN=$refreshToken  // copy this into the REFRESH_TOKEN env var, then remove PRINT_TOKEN")
        } else {
            log("Refresh token saved to token.txt. To survive restarts: set PRINT_TOKEN=true once, copy the token into env REFRESH_TOKEN, then unset it.")
        }
        refreshToken = poll.refreshToken
        saveToken(poll.refreshToken, poll.newGuardData)
        logOn(poll.refreshToken)
    }

    private fun logOn(token: String) {
        val details = LogOnDetails(
            username = STEAM_USER,
            accessToken = token,
            shouldRememberPassword = true,
            // Unique per boot so two instances (e.g. phone + server) don't kick each other by session ID.
            loginID = java.util.Random().nextInt() and 0x7FFFFFFF,
        )
        user.logOn(details)
    }

    private fun onLoggedOn(cb: LoggedOnCallback) {
        if (cb.result != EResult.OK) {
            val tokenDead = cb.result == EResult.Expired || cb.result == EResult.AccessDenied || cb.result == EResult.AccountLogonDenied
            log("Logon failed: ${cb.result}")
            if (tokenDead) {
                Files.deleteIfExists(TOKEN_FILE)
                refreshToken = ""
                fail("Token dead; set STEAM_PASS and restart for a fresh login")
            }
            return
        }
        steamId = cb.clientSteamID
        log("Logged on as ${cb.clientSteamID}. Farming $FARM_APPS${if (FARM_NAME.isNotEmpty()) " as '$FARM_NAME'" else ""}")
        friends.setPersonaState(EPersonaState.Online)
        sendGamesPlayed()
    }

    private fun onLoggedOff(cb: LoggedOffCallback) {
        val tokenDead = cb.result == EResult.Expired || cb.result == EResult.AccessDenied ||
            cb.result == EResult.AccountLogonDenied || cb.result == EResult.InvalidPassword
        log("Logged off: ${cb.result}")
        if (tokenDead) {
            Files.deleteIfExists(TOKEN_FILE)
            refreshToken = ""
        }
    }

    private fun onDisconnected(cb: DisconnectedCallback) {
        if (wantStop || cb.isUserInitiated) return
        scheduleReconnect()
    }

    private fun sendGamesPlayed() {
        val msg = ClientMsgProtobuf<CMsgClientGamesPlayed.Builder>(CMsgClientGamesPlayed::class.java, EMsg.ClientGamesPlayed)
        msg.body.clearGamesPlayed()
        if (FARM_NAME.isNotEmpty()) {
            msg.body.addGamesPlayed(
                CMsgClientGamesPlayed.GamePlayed.newBuilder()
                    .setGameId(0L)
                    .setGameExtraInfo(FARM_NAME)
            )
        }
        FARM_APPS.forEach { id ->
            msg.body.addGamesPlayed(CMsgClientGamesPlayed.GamePlayed.newBuilder().setGameId(id.toLong()))
        }
        client.send(msg)
        log("GamesPlayed sent: apps=$FARM_APPS custom='$FARM_NAME'")
    }

    private fun fail(message: String) {
        running = false
        log("FATAL: $message")
        if (client.isConnected) user.logOff() else client.disconnect()
    }

    private fun unwrap(t: Throwable): String {
        val cause = when (t) {
            is CompletionException -> t.cause ?: t
            is java.util.concurrent.ExecutionException -> t.cause ?: t
            else -> t
        }
        return cause.message ?: cause.toString()
    }
}
