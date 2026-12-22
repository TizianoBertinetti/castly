package com.personal.castly.core.stream

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

/**
 * Motor del receptor web local: gestiona la ventana de vinculación (token QR + PIN de 4 dígitos
 * con protección anti fuerza bruta), autorización por IP + token en tiempo constante, cola de
 * comandos con long-poll instantáneo y telemetría reportada por el navegador.
 */
class WebReceiverEngine(
    private val clock: () -> Long = System::currentTimeMillis
) {
    sealed class PairResult {
        data class Ok(val clientToken: String, val deviceName: String) : PairResult()
        data class Invalid(
            val remainingAttempts: Int,
            val rotated: Boolean,
            val newPin: String? = null
        ) : PairResult()
        data object Closed : PairResult()
        /** Demasiados PIN errados en esta vinculación: solo queda el QR hasta generar un código nuevo. */
        data object Locked : PairResult()
        data object Cooldown : PairResult()
    }

    sealed class PollResult {
        data class Ok(val seq: Long, val commandsJson: List<String>) : PollResult()
        data object Unauthorized : PollResult()
    }

    private data class PairedSession(
        val browser: ConnectedWebReceiver,
        val clientToken: String
    )

    private data class IndexedCommand(val seq: Long, val json: String)

    private val lock = Object()
    private val random = SecureRandom()

    private val _state = MutableStateFlow(WebReceiverState())
    val state: StateFlow<WebReceiverState> = _state.asStateFlow()

    private val _displayPrefs = MutableStateFlow(WebReceiverDisplayPrefs())
    val displayPrefs: StateFlow<WebReceiverDisplayPrefs> = _displayPrefs.asStateFlow()

    /** Se invoca fuera del lock cuando un cliente se desconecta o expira para poder apagar el servidor si no hay cast. */
    @Volatile var onAutoIdle: (() -> Unit)? = null

    private var isPairingOpen = false
    private var pairingInfo: PairingInfo? = null
    private var activePairToken: String? = null
    private var activePairPin: String? = null
    private var failedPinAttempts = 0
    private var cooldownUntilMs = 0L
    /** PIN errados desde que el usuario abrió la vinculación (la rotación del código no lo reinicia). */
    private var totalPinFailures = 0

    private var paired: PairedSession? = null
    private var lastSeenMs = 0L
    private var telemetry: WebReceiverTelemetry? = null
    private var currentDisplayPrefs = WebReceiverDisplayPrefs()

    private val commandQueue = ArrayDeque<IndexedCommand>(COMMAND_BUFFER_SIZE)
    private var nextSeq = 0L
    private var lastDeliveredSeq = 0L
    private var activePollGen = 0L
    private var serverStopped = false

    fun openPairing(ip: String, port: Int): PairingInfo = synchronized(lock) {
        serverStopped = false
        val info = generatePairingLocked(ip, port)
        isPairingOpen = true
        resetPinLimitsLocked()
        publishStateLocked()
        info
    }

    fun closePairing() {
        val shouldNotifyIdle: Boolean
        synchronized(lock) {
            isPairingOpen = false
            pairingInfo = null
            activePairToken = null
            activePairPin = null
            resetPinLimitsLocked()
            publishStateLocked()
            shouldNotifyIdle = !keepServerAliveLocked()
        }
        if (shouldNotifyIdle) onAutoIdle?.invoke()
    }

    fun isPairingOpen(): Boolean = synchronized(lock) { isPairingOpen }

    fun isActive(): Boolean = synchronized(lock) { isPairingOpen || paired != null }

    fun isConnected(): Boolean = synchronized(lock) { isConnectedLocked() }

    fun keepServerAlive(): Boolean = synchronized(lock) { keepServerAliveLocked() }

    fun currentBrowser(): ConnectedWebReceiver? = synchronized(lock) {
        if (isConnectedLocked()) paired?.browser else null
    }

    fun canServePairingAsset(remoteIp: String?): Boolean = synchronized(lock) {
        if (isPairingOpen) return@synchronized true
        val activeIp = paired?.browser?.ip ?: return@synchronized false
        normalizeClientIp(remoteIp) == activeIp
    }

    fun isAuthorized(remoteIp: String?, token: String?): Boolean = synchronized(lock) {
        isAuthorizedLocked(remoteIp, token)
    }

    fun pairWithToken(token: String, remoteIp: String?, userAgent: String?): PairResult = synchronized(lock) {
        if (!isPairingOpen || activePairToken == null) return@synchronized PairResult.Closed
        val clean = token.trim()
        if (clean.isEmpty() || !constantTimeEquals(clean, activePairToken!!)) {
            return@synchronized PairResult.Invalid(
                remainingAttempts = (MAX_PIN_ATTEMPTS - failedPinAttempts).coerceAtLeast(0),
                rotated = false
            )
        }
        completePairingLocked(remoteIp, userAgent)
    }

    fun pairWithPin(pin: String, remoteIp: String?, userAgent: String?): PairResult = synchronized(lock) {
        if (!isPairingOpen) return@synchronized PairResult.Closed
        if (totalPinFailures >= MAX_TOTAL_PIN_FAILURES) return@synchronized PairResult.Locked
        if (activePairPin == null) return@synchronized PairResult.Closed
        val now = clock()
        if (now < cooldownUntilMs) return@synchronized PairResult.Cooldown
        val clean = pin.trim()
        if (clean.length != 4 || !constantTimeEquals(clean, activePairPin!!)) {
            failedPinAttempts++
            totalPinFailures++
            if (totalPinFailures >= MAX_TOTAL_PIN_FAILURES) {
                // El QR (token largo) sigue sirviendo; el PIN queda fuera de juego
                activePairPin = null
                pairingInfo = pairingInfo?.copy(pin = "")
                publishStateLocked()
                return@synchronized PairResult.Locked
            }
            if (failedPinAttempts >= MAX_PIN_ATTEMPTS) {
                val current = pairingInfo
                failedPinAttempts = 0
                // La espera se duplica con cada código quemado: 2 s, 4 s, 8 s, 16 s
                val rotations = totalPinFailures / MAX_PIN_ATTEMPTS
                cooldownUntilMs = now + (ROTATE_COOLDOWN_MS shl (rotations - 1))
                val rotatedInfo = if (current != null) generatePairingLocked(current.ip, current.port) else null
                publishStateLocked()
                return@synchronized PairResult.Invalid(
                    remainingAttempts = 0,
                    rotated = true,
                    newPin = rotatedInfo?.pin
                )
            }
            return@synchronized PairResult.Invalid(
                remainingAttempts = MAX_PIN_ATTEMPTS - failedPinAttempts,
                rotated = false
            )
        }
        completePairingLocked(remoteIp, userAgent)
    }

    fun initDisplayPrefs(prefs: WebReceiverDisplayPrefs) {
        synchronized(lock) {
            currentDisplayPrefs = prefs.copy(playbackRate = 1.0f)
            _displayPrefs.value = currentDisplayPrefs
        }
    }

    fun setPlaybackRate(rate: Float): Boolean = synchronized(lock) {
        val clamped = rate.coerceIn(0.5f, 2.5f)
        currentDisplayPrefs = currentDisplayPrefs.copy(playbackRate = clamped)
        _displayPrefs.value = currentDisplayPrefs
        if (!isConnectedLocked()) return@synchronized false
        enqueueLocked(WebReceiverCommand.SetRate(clamped))
        true
    }

    fun setDisplayPrefs(
        aspectFit: WebAspectFit,
        subtitleSize: WebSubtitleSize,
        subtitleColor: WebSubtitleColor,
        subtitleBackground: WebSubtitleBackground
    ): Boolean = synchronized(lock) {
        val next = currentDisplayPrefs.copy(
            aspectFit = aspectFit,
            subtitleSize = subtitleSize,
            subtitleColor = subtitleColor,
            subtitleBackground = subtitleBackground
        )
        currentDisplayPrefs = next
        _displayPrefs.value = next
        if (!isConnectedLocked()) return@synchronized false
        enqueueLocked(
            WebReceiverCommand.SetDisplay(
                aspectFit = next.aspectFit.wireValue,
                subSize = next.subtitleSize.wireValue,
                subColor = next.subtitleColor.wireValue,
                subBg = next.subtitleBackground.wireValue
            )
        )
        true
    }

    fun enqueue(command: WebReceiverCommand): Long = synchronized(lock) { enqueueLocked(command) }

    private fun enqueueLocked(command: WebReceiverCommand): Long {
        val prev = telemetry
        when (command) {
            is WebReceiverCommand.Load -> {
                telemetry = WebReceiverTelemetry(
                    state = "TRANSITIONING",
                    status = "OK",
                    positionMs = 0L,
                    durationMs = command.durationMs,
                    volume = prev?.volume,
                    muted = prev?.muted,
                    trackUri = command.trackUri,
                    mseSupported = prev?.mseSupported,
                    nativeHlsSupported = prev?.nativeHlsSupported
                )
            }
            WebReceiverCommand.Stop -> {
                telemetry = WebReceiverTelemetry(
                    state = "STOPPED",
                    status = "OK",
                    volume = prev?.volume,
                    muted = prev?.muted,
                    mseSupported = prev?.mseSupported,
                    nativeHlsSupported = prev?.nativeHlsSupported
                )
            }
            else -> Unit
        }
        val seq = ++nextSeq
        if (commandQueue.size >= COMMAND_BUFFER_SIZE) commandQueue.removeFirst()
        commandQueue.addLast(IndexedCommand(seq, command.toJson(seq)))
        lock.notifyAll()
        return seq
    }

    fun awaitCommands(
        sinceSeq: Long,
        timeoutMs: Long,
        remoteIp: String?,
        token: String?
    ): PollResult = synchronized(lock) {
        if (!isAuthorizedLocked(remoteIp, token)) return@synchronized PollResult.Unauthorized
        val myGen = ++activePollGen
        // Despierta a cualquier poll previo del mismo cliente para que no acumule hilos
        lock.notifyAll()
        val start = clock()
        lastSeenMs = start
        val deadline = start + timeoutMs.coerceAtLeast(0L)

        while (true) {
            if (!isAuthorizedLocked(remoteIp, token)) return@synchronized PollResult.Unauthorized
            if (activePollGen != myGen || serverStopped) {
                return@synchronized PollResult.Ok(nextSeq, emptyList())
            }
            val pending = commandQueue.filter { it.seq > sinceSeq }
            if (pending.isNotEmpty()) {
                val maxSeq = pending.last().seq
                if (maxSeq > lastDeliveredSeq) {
                    lastDeliveredSeq = maxSeq
                    lock.notifyAll()
                }
                lastSeenMs = clock()
                return@synchronized PollResult.Ok(maxSeq, pending.map { it.json })
            }
            val remaining = deadline - clock()
            if (remaining <= 0L) break
            try {
                lock.wait(remaining)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }

        if (isAuthorizedLocked(remoteIp, token)) {
            lastSeenMs = clock()
            PollResult.Ok(nextSeq, emptyList())
        } else {
            PollResult.Unauthorized
        }
    }

    fun awaitDelivered(targetSeq: Long, timeoutMs: Long): Boolean = synchronized(lock) {
        val deadline = clock() + timeoutMs.coerceAtLeast(0L)
        while (paired != null && !serverStopped && lastDeliveredSeq < targetSeq) {
            val remaining = deadline - clock()
            if (remaining <= 0L) return@synchronized false
            try {
                lock.wait(remaining)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return@synchronized false
            }
        }
        paired != null && lastDeliveredSeq >= targetSeq
    }

    fun updateTelemetry(
        remoteIp: String?,
        token: String?,
        snapshot: WebReceiverTelemetry
    ): Boolean = synchronized(lock) {
        if (!isAuthorizedLocked(remoteIp, token)) return@synchronized false
        lastSeenMs = clock()
        telemetry = snapshot
        val current = paired
        if (current != null) {
            val nextMse = snapshot.mseSupported ?: current.browser.mseSupported
            val nextHls = snapshot.nativeHlsSupported ?: current.browser.nativeHlsSupported
            if (nextMse != current.browser.mseSupported || nextHls != current.browser.nativeHlsSupported) {
                paired = current.copy(
                    browser = current.browser.copy(
                        mseSupported = nextMse,
                        nativeHlsSupported = nextHls
                    )
                )
                publishStateLocked()
            }
        }
        true
    }

    fun currentTelemetry(): WebReceiverTelemetry? {
        val expired: Boolean
        val result = synchronized(lock) {
            if (paired == null) {
                expired = false
                null
            } else if (!isConnectedLocked()) {
                clearPairedLocked()
                expired = true
                null
            } else {
                expired = false
                telemetry ?: WebReceiverTelemetry(state = "STOPPED")
            }
        }
        if (expired) onAutoIdle?.invoke()
        return result
    }

    fun pruneIfExpired(): Boolean {
        val expired = synchronized(lock) {
            if (paired != null && !isConnectedLocked()) {
                clearPairedLocked()
                true
            } else {
                false
            }
        }
        if (expired) onAutoIdle?.invoke()
        return expired
    }

    fun disconnect(sendCommand: Boolean = true) {
        synchronized(lock) {
            if (paired != null && sendCommand) {
                val seq = ++nextSeq
                if (commandQueue.size >= COMMAND_BUFFER_SIZE) commandQueue.removeFirst()
                commandQueue.addLast(
                    IndexedCommand(seq, WebReceiverCommand.Disconnect("Desconectado desde Castly").toJson(seq))
                )
                lock.notifyAll()
                val deadline = clock() + DISCONNECT_FLUSH_MS
                while (lastDeliveredSeq < seq && !serverStopped) {
                    val remaining = deadline - clock()
                    if (remaining <= 0L) break
                    try {
                        lock.wait(remaining)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
            clearPairedLocked()
        }
    }

    fun onClientBeaconDisconnect(remoteIp: String?, token: String?): Boolean {
        val disconnected = synchronized(lock) {
            if (!isAuthorizedLocked(remoteIp, token)) false
            else {
                clearPairedLocked()
                true
            }
        }
        if (disconnected) onAutoIdle?.invoke()
        return disconnected
    }

    fun onServerStopped() {
        synchronized(lock) {
            serverStopped = true
            isPairingOpen = false
            pairingInfo = null
            activePairToken = null
            activePairPin = null
            resetPinLimitsLocked()
            paired = null
            telemetry = null
            commandQueue.clear()
            publishStateLocked()
            lock.notifyAll()
        }
    }

    private fun generatePairingLocked(ip: String, port: Int): PairingInfo {
        val token = randomToken(PAIR_TOKEN_LENGTH)
        val pin = String.format(Locale.ROOT, "%04d", random.nextInt(10_000))
        val baseUrl = "http://$ip:$port"
        val info = PairingInfo(
            ip = ip,
            port = port,
            baseUrl = baseUrl,
            qrUrl = "$baseUrl/tv/$token",
            pin = pin
        )
        activePairToken = token
        activePairPin = pin
        pairingInfo = info
        return info
    }

    private fun completePairingLocked(remoteIp: String?, userAgent: String?): PairResult.Ok {
        val now = clock()
        val clientIp = normalizeClientIp(remoteIp).ifEmpty { "127.0.0.1" }
        val clientToken = randomToken(CLIENT_TOKEN_LENGTH)
        val deviceId = randomToken(DEVICE_ID_LENGTH)
        val browser = ConnectedWebReceiver(
            deviceId = deviceId,
            name = friendlyBrowserName(userAgent),
            ip = clientIp,
            mseSupported = null,
            connectedAtMs = now
        )
        isPairingOpen = false
        pairingInfo = null
        activePairToken = null
        activePairPin = null
        resetPinLimitsLocked()

        paired = PairedSession(browser, clientToken)
        lastSeenMs = now
        telemetry = WebReceiverTelemetry(state = "STOPPED")
        currentDisplayPrefs = currentDisplayPrefs.copy(playbackRate = 1.0f)
        _displayPrefs.value = currentDisplayPrefs
        commandQueue.clear()
        nextSeq = 0L
        lastDeliveredSeq = 0L
        activePollGen++
        publishStateLocked()
        lock.notifyAll()
        return PairResult.Ok(clientToken, browser.name)
    }

    private fun resetPinLimitsLocked() {
        failedPinAttempts = 0
        cooldownUntilMs = 0L
        totalPinFailures = 0
    }

    private fun clearPairedLocked() {
        paired = null
        telemetry = null
        currentDisplayPrefs = currentDisplayPrefs.copy(playbackRate = 1.0f)
        _displayPrefs.value = currentDisplayPrefs
        commandQueue.clear()
        nextSeq = 0L
        lastDeliveredSeq = 0L
        activePollGen++
        publishStateLocked()
        lock.notifyAll()
    }

    private fun isConnectedLocked(): Boolean =
        paired != null && (clock() - lastSeenMs) < CLIENT_TIMEOUT_MS

    private fun keepServerAliveLocked(): Boolean = isPairingOpen || isConnectedLocked()

    private fun isAuthorizedLocked(remoteIp: String?, token: String?): Boolean {
        val session = paired ?: return false
        if (token.isNullOrBlank()) return false
        if (normalizeClientIp(remoteIp) != session.browser.ip) return false
        return constantTimeEquals(token.trim(), session.clientToken)
    }

    private fun publishStateLocked() {
        _state.value = WebReceiverState(
            pairing = if (isPairingOpen) pairingInfo else null,
            connected = paired?.browser
        )
    }

    private fun randomToken(length: Int): String {
        val chars = TOKEN_ALPHABET
        val sb = StringBuilder(length)
        repeat(length) { sb.append(chars[random.nextInt(chars.length)]) }
        return sb.toString()
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    companion object {
        const val CLIENT_TIMEOUT_MS = 25_000L
        const val MAX_PIN_ATTEMPTS = 5
        const val ROTATE_COOLDOWN_MS = 2_000L
        const val MAX_TOTAL_PIN_FAILURES = 25
        const val COMMAND_BUFFER_SIZE = 32
        private const val DISCONNECT_FLUSH_MS = 250L
        private const val PAIR_TOKEN_LENGTH = 12
        private const val CLIENT_TOKEN_LENGTH = 24
        private const val DEVICE_ID_LENGTH = 8
        private const val TOKEN_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
    }
}

/** Instancia global del motor de receptor web compartida por `MediaStreamServer`, `WebReceiverController` y `CastManager`. */
object WebReceiverHub {
    private val engine = WebReceiverEngine()

    val state: StateFlow<WebReceiverState> get() = engine.state
    val displayPrefs: StateFlow<WebReceiverDisplayPrefs> get() = engine.displayPrefs

    var onAutoIdle: (() -> Unit)?
        get() = engine.onAutoIdle
        set(value) { engine.onAutoIdle = value }

    fun initDisplayPrefs(prefs: WebReceiverDisplayPrefs) = engine.initDisplayPrefs(prefs)
    fun setPlaybackRate(rate: Float): Boolean = engine.setPlaybackRate(rate)
    fun setDisplayPrefs(
        aspectFit: WebAspectFit,
        subtitleSize: WebSubtitleSize,
        subtitleColor: WebSubtitleColor,
        subtitleBackground: WebSubtitleBackground
    ): Boolean = engine.setDisplayPrefs(aspectFit, subtitleSize, subtitleColor, subtitleBackground)

    fun openPairing(ip: String, port: Int): PairingInfo = engine.openPairing(ip, port)
    fun closePairing() = engine.closePairing()
    fun isPairingOpen(): Boolean = engine.isPairingOpen()
    fun isActive(): Boolean = engine.isActive()
    fun isConnected(): Boolean = engine.isConnected()
    fun keepServerAlive(): Boolean = engine.keepServerAlive()
    fun currentBrowser(): ConnectedWebReceiver? = engine.currentBrowser()
    fun canServePairingAsset(remoteIp: String?): Boolean = engine.canServePairingAsset(remoteIp)
    fun isAuthorized(remoteIp: String?, token: String?): Boolean = engine.isAuthorized(remoteIp, token)
    fun pairWithToken(token: String, remoteIp: String?, userAgent: String?): WebReceiverEngine.PairResult =
        engine.pairWithToken(token, remoteIp, userAgent)
    fun pairWithPin(pin: String, remoteIp: String?, userAgent: String?): WebReceiverEngine.PairResult =
        engine.pairWithPin(pin, remoteIp, userAgent)
    fun enqueue(command: WebReceiverCommand): Long = engine.enqueue(command)
    fun awaitCommands(
        sinceSeq: Long,
        timeoutMs: Long,
        remoteIp: String?,
        token: String?
    ): WebReceiverEngine.PollResult = engine.awaitCommands(sinceSeq, timeoutMs, remoteIp, token)
    fun awaitDelivered(targetSeq: Long, timeoutMs: Long): Boolean = engine.awaitDelivered(targetSeq, timeoutMs)
    fun updateTelemetry(remoteIp: String?, token: String?, snapshot: WebReceiverTelemetry): Boolean =
        engine.updateTelemetry(remoteIp, token, snapshot)
    fun currentTelemetry(): WebReceiverTelemetry? = engine.currentTelemetry()
    fun pruneIfExpired(): Boolean = engine.pruneIfExpired()
    fun disconnect(sendCommand: Boolean = true) = engine.disconnect(sendCommand)
    fun onClientBeaconDisconnect(remoteIp: String?, token: String?): Boolean =
        engine.onClientBeaconDisconnect(remoteIp, token)
    fun onServerStopped() = engine.onServerStopped()
}
