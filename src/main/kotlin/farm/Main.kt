package farm

import `in`.dragonbra.javasteam.base.ClientMsgProtobuf
import `in`.dragonbra.javasteam.enums.EPersonaState
import `in`.dragonbra.javasteam.enums.EMsg
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserver.CMsgClientGamesPlayed
import `in`.dragonbra.javasteam.steam.authentication.AuthPollResult
import `in`.dragonbra.javasteam.steam.authentication.AuthSessionDetails
import `in`.dragonbra.javasteam.steam.handlers.steamfriends.SteamFriends
import `in`.dragonbra.javasteam.steam.handlers.steamuser.LogOnDetails
import `in`.dragonbra.javasteam.steam.handlers.steamuser.SteamUser
import `in`.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOffCallback
import `in`.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback
import `in`.dragonbra.javasteam.steam.steamclient.SteamClient
import `in`.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager
import `in`.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback
import `in`.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback
import `in`.dragonbra.javasteam.types.SteamID
import `in`.dragonbra.javasteam.util.log.LogListener
import `in`.dragonbra.javasteam.util.log.LogManager
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path
import java.security.Security
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

// ---- config ---------------------------------------------------------------------------------

val STEAM_USER: String = System.getenv("STEAM_USER") ?: ""
val STEAM_PASS: String = System.getenv("STEAM_PASS") ?: ""

/** Pre-obtained refresh token (recommended on Render: its disk is wiped on every restart). */
val REFRESH_TOKEN: String = System.getenv("REFRESH_TOKEN")?.trim() ?: ""

/** Refresh token + guard data persist here so restarts don't need the password again. */
val TOKEN_FILE: Path = Path.of(System.getenv("TOKEN_FILE") ?: "token.txt")

/** Runtime-tunable settings; the web panel changes these live. */
object Config {
    fun parseApps(raw: String): List<Int> =
        raw.split(',', ' ', '\n', ';').mapNotNull { it.trim().toIntOrNull() }.distinct()

    @Volatile var apps: List<Int> = parseApps(System.getenv("FARM_APPS") ?: "")

    @Volatile var name: String = System.getenv("FARM_NAME")?.trim() ?: ""

    /** Password for the web panel. Defaults to the Steam password; PANEL_PASSWORD overrides it. */
    val panelPassword: String? =
        System.getenv("PANEL_PASSWORD")?.takeIf { it.isNotEmpty() } ?: STEAM_PASS.takeIf { it.isNotEmpty() }
}

/** The one running engine, so the web panel can reach it. Null until the farm thread is up. */
@Volatile var engine: FarmEngine? = null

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
    } else {
        val e = FarmEngine()
        engine = e
        Thread({ e.run() }, "farm-main").apply { isDaemon = true; start() }
    }

    keepAliveServer()
}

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

    /** Paused = session stays online, but we tell Steam we play nothing. */
    @Volatile var paused = false
        private set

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
            if (client.isConnected && Status.online) sendGamesPlayed()
        }, 10, 10, TimeUnit.MINUTES)
    }

    fun run() {
        if (running) return
        running = true
        wantStop = false
        reconnectAttempts = 0
        Thread({ while (running) manager.runWaitCallbacks(500) }, "farm-callbacks").apply { isDaemon = true; start() }
        connect()
    }

    override fun close() {
        wantStop = true
        running = false
        if (client.isConnected) user.logOff() else client.disconnect()
        subscriptions.forEach { runCatching { it.close() } }
        scheduler.shutdownNow()
    }

    // ---- panel controls -----------------------------------------------------------------------

    fun pause() {
        paused = true
        Status.paused = true
        sendGamesPlayed()
        log("Paused by panel")
    }

    fun resume() {
        paused = false
        Status.paused = false
        sendGamesPlayed()
        log("Resumed by panel")
    }

    fun applySettings(appsRaw: String, nameRaw: String): String {
        val apps = Config.parseApps(appsRaw)
        if (apps.isEmpty() && nameRaw.isBlank()) return "Нужно хотя бы что-то одно: AppID или название"
        Config.apps = apps
        Config.name = nameRaw.trim().take(60)
        sendGamesPlayed()
        log("Settings changed by panel: apps=${Config.apps} name='${Config.name}'")
        Thread { Status.steamId.takeIf { it.isNotEmpty() }?.let { refreshMeta(it) } }
            .apply { isDaemon = true; start() }
        return "ok"
    }

    fun reconnect() {
        log("Reconnect requested by panel")
        Status.online = false
        reconnectAttempts = 0
        client.disconnect() // DisconnectedCallback (not user-initiated) schedules auto-reconnect
    }

    // ---- connection lifecycle -----------------------------------------------------------------

    private fun saveToken(token: String, newGuard: String?) {
        guardData = newGuard
        runCatching { Files.writeString(TOKEN_FILE, token + (newGuard?.let { "\n$it" } ?: "")) }
    }

    private fun connect() {
        if (!running) return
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

    private fun fail(message: String) {
        running = false
        Status.online = false
        log("FATAL: $message")
        if (client.isConnected) user.logOff() else client.disconnect()
    }

    private fun onConnected() {
        if (!running) return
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
            guardData = this@FarmEngine.guardData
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
        refreshToken = poll.refreshToken
        saveToken(poll.refreshToken, poll.newGuardData)
        if (System.getenv("PRINT_TOKEN") == "true") {
            log("REFRESH_TOKEN=${poll.refreshToken}  // copy this into the REFRESH_TOKEN env var, then remove PRINT_TOKEN")
        } else {
            log("Refresh token saved to token.txt.")
        }
        logOn(poll.refreshToken)
    }

    private fun logOn(token: String) {
        user.logOn(
            LogOnDetails(
                username = STEAM_USER,
                accessToken = token,
                shouldRememberPassword = true,
                // Unique per boot so two instances (e.g. phone + server) don't kick each other by session ID.
                loginID = java.util.Random().nextInt() and 0x7FFFFFFF,
            )
        )
    }

    private fun onLoggedOn(cb: LoggedOnCallback) {
        if (!running) return
        if (cb.result != EResult.OK) {
            log("Logon failed: ${cb.result}")
            val tokenDead = cb.result == EResult.Expired || cb.result == EResult.AccessDenied ||
                cb.result == EResult.AccountLogonDenied
            if (tokenDead) {
                Files.deleteIfExists(TOKEN_FILE)
                refreshToken = ""
                fail("Token dead; set STEAM_PASS and restart for a fresh login")
            } else {
                scheduleReconnect()
            }
            return
        }
        steamId = cb.clientSteamID
        Status.online = true
        Status.since = System.currentTimeMillis()
        cb.clientSteamID?.let { id ->
            val sid = id.convertToUInt64().toString()
            Status.steamId = sid
            Thread { refreshMeta(sid) }.apply { isDaemon = true; start() }
        }
        log("Logged on as $steamId. Farming ${Config.apps}${if (Config.name.isNotEmpty()) " as '${Config.name}'" else ""}")
        friends.setPersonaState(EPersonaState.Online)
        sendGamesPlayed()
    }

    private fun onLoggedOff(cb: LoggedOffCallback) {
        Status.online = false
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
        if (!paused) {
            if (Config.name.isNotEmpty()) {
                msg.body.addGamesPlayed(
                    CMsgClientGamesPlayed.GamePlayed.newBuilder().setGameId(0L).setGameExtraInfo(Config.name)
                )
            }
            Config.apps.forEach { id ->
                msg.body.addGamesPlayed(CMsgClientGamesPlayed.GamePlayed.newBuilder().setGameId(id.toLong()))
            }
        }
        client.send(msg)
        log("GamesPlayed sent: ${if (paused) "paused (empty)" else "apps=${Config.apps} custom='${Config.name}'"}")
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
