package com.personal.castly.cast

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import androidx.core.content.edit
import com.personal.castly.BuildConfig
import com.personal.castly.cast.AndroidTvRemoteProtocol.RemoteEvent
import java.io.Closeable
import java.math.BigInteger
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Calendar
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.security.auth.x500.X500Principal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** En qué paso está el control remoto de la tele. */
enum class AndroidTvRemotePhase { IDLE, CONNECTING, NEEDS_PAIRING, WAITING_CODE, CONNECTED, ERROR }

data class AndroidTvRemoteState(
    val deviceId: String? = null,
    val deviceName: String? = null,
    val phase: AndroidTvRemotePhase = AndroidTvRemotePhase.IDLE,
    /** Mensaje para el usuario (error o ayuda), null si no hay nada que decir. */
    val message: String? = null,
    val isOn: Boolean? = null,
    val volume: Int? = null,
    val volumeMax: Int? = null,
    val muted: Boolean = false
)

/**
 * Control remoto de un **Google TV / Android TV** (protocolo Android TV Remote v2): empareja una vez con
 * el código que muestra la tele y después manda teclas (D-pad, volumen, encendido…). Es independiente
 * del casteo: sirve aunque no haya nada reproduciéndose.
 */
object AndroidTvRemoteController {

    private const val TAG = "AndroidTvRemote"
    private const val KEY_ALIAS = "castly_androidtv_remote"
    private const val PREFS = "android_tv_remote"
    private const val PIN_PREFIX = "pin."

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(AndroidTvRemoteState())
    val state: StateFlow<AndroidTvRemoteState> = _state

    @Volatile private var appContext: Context? = null
    @Volatile private var session: AndroidTvRemoteSession? = null
    @Volatile private var pairing: AndroidTvPairing? = null
    @Volatile private var device: DiscoveredDevice? = null
    private var job: Job? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun isPaired(device: DiscoveredDevice): Boolean = pinFor(device) != null

    /** Abre el control para [target]: si ya estaba emparejado conecta directo, si no pide emparejar. */
    fun open(target: DiscoveredDevice) {
        if (device?.id == target.id && session?.isAlive() == true) return
        closeConnections()
        device = target
        _state.value = AndroidTvRemoteState(target.id, target.friendlyName, AndroidTvRemotePhase.CONNECTING)
        val pin = pinFor(target)
        if (pin == null) {
            setPhase(AndroidTvRemotePhase.NEEDS_PAIRING)
            return
        }
        launchStep { connectSession(target, pin) }
    }

    /** Pide a la tele que muestre el código de emparejamiento. */
    fun startPairing() {
        val target = device ?: return
        setPhase(AndroidTvRemotePhase.CONNECTING)
        launchStep {
            // Al pedir otro código, el intento anterior se corta: si no, la tele sigue esperando el viejo
            runCatching { pairing?.close() }
            val p = AndroidTvPairing(target.address, identity())
            pairing = p
            p.start(clientName = "Castly (${Build.MODEL})")
            closeIfCancelled(p)
            setPhase(AndroidTvRemotePhase.WAITING_CODE, "Escribí el código de 6 caracteres que aparece en la tele.")
        }
    }

    /** Confirma el código que muestra la tele; si está bien, guarda el emparejamiento y conecta. */
    fun submitCode(code: String) {
        val target = device ?: return
        val p = pairing ?: return
        if (AndroidTvRemoteProtocol.normalizeCode(code) == null) {
            setPhase(AndroidTvRemotePhase.WAITING_CODE, "El código tiene 6 caracteres: números y letras de la A a la F.")
            return
        }
        setPhase(AndroidTvRemotePhase.CONNECTING)
        launchStep {
            val pin = try {
                p.finish(code)
            } catch (e: AndroidTvBadCodeException) {
                // Un error de tipeo se detecta antes de mandarlo: la tele sigue esperando, se puede reintentar.
                setPhase(AndroidTvRemotePhase.WAITING_CODE, e.message)
                return@launchStep
            }
            p.close()
            pairing = null
            prefs()?.edit { putString(PIN_PREFIX + target.id, pin) }
            connectSession(target, pin)
        }
    }

    fun sendKey(key: AndroidTvKey) {
        val s = session ?: return
        scope.launch {
            if (!s.sendKey(key)) setPhase(AndroidTvRemotePhase.ERROR, "Se perdió la conexión con la tele.")
        }
    }

    /** Borra el emparejamiento de este TV (por ejemplo si se reseteó la tele). */
    fun forget(target: DiscoveredDevice) {
        prefs()?.edit { remove(PIN_PREFIX + target.id) }
        if (device?.id == target.id) {
            closeConnections()
            _state.value = AndroidTvRemoteState(target.id, target.friendlyName, AndroidTvRemotePhase.NEEDS_PAIRING)
        }
    }

    /** Vuelve a intentar desde el paso que corresponda. */
    fun retry() {
        device?.let(::open)
    }

    fun close() {
        closeConnections()
        device = null
        _state.value = AndroidTvRemoteState()
    }

    // ── Interno ─────────────────────────────────────────────────────────────

    private suspend fun connectSession(target: DiscoveredDevice, pin: String) {
        lateinit var s: AndroidTvRemoteSession
        s = AndroidTvRemoteSession(
            host = target.address,
            identity = identity(),
            pinnedSha256 = pin,
            clientInfo = AndroidTvClientInfo(
                model = Build.MODEL ?: "Android",
                vendor = Build.MANUFACTURER ?: "Android",
                appVersion = BuildConfig.VERSION_NAME,
                packageName = BuildConfig.APPLICATION_ID
            ),
            onEvent = ::onRemoteEvent,
            onClosed = { error ->
                if (session === s && _state.value.phase == AndroidTvRemotePhase.CONNECTED) {
                    session = null
                    setPhase(AndroidTvRemotePhase.ERROR, explain(error, "La tele cerró la conexión del control."))
                }
            }
        )
        s.connect()
        closeIfCancelled(s)
        session = s
        setPhase(AndroidTvRemotePhase.CONNECTED, null)
        // Si la tele cortó antes de llegar acá, onClosed no encontró la sesión y nadie más avisa
        if (!s.isAlive() && session === s) {
            session = null
            setPhase(AndroidTvRemotePhase.ERROR, "La tele cerró la conexión del control.")
        }
    }

    /** Conectar bloquea y no se interrumpe: si mientras tanto se eligió otra tele, esta conexión ya no va. */
    private suspend fun closeIfCancelled(connection: Closeable) {
        if (currentCoroutineContext().isActive) return
        connection.close()
        throw CancellationException("Se eligió otra tele")
    }

    private fun onRemoteEvent(event: RemoteEvent) {
        when (event) {
            is RemoteEvent.Started -> _state.update { it.copy(isOn = event.on) }
            is RemoteEvent.Volume -> _state.update {
                it.copy(volume = event.level, volumeMax = event.max.takeIf { m -> m > 0 }, muted = event.muted)
            }
            else -> Unit
        }
    }

    private fun launchStep(block: suspend () -> Unit) {
        job?.cancel()
        job = scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isActive) return@launch // la falla es de la tele anterior
                Log.w(TAG, "Control remoto Android TV: ${e.message}")
                closeConnections()
                setPhase(AndroidTvRemotePhase.ERROR, explain(e, "No se pudo conectar con la tele."))
            }
        }
    }

    private fun explain(error: Throwable?, fallback: String): String {
        val msg = error?.message.orEmpty()
        return when {
            error is AndroidTvRejectedException -> msg
            msg.contains("certificado de la tele cambió") -> msg
            msg.contains("refused", ignoreCase = true) || msg.contains("timed out", ignoreCase = true) ->
                "La tele no responde. Verificá que esté prendida y en el mismo Wi-Fi."
            error is javax.net.ssl.SSLException ->
                "La tele rechazó la conexión segura. Probá \"Olvidar\" y emparejar de nuevo."
            else -> fallback
        }
    }

    private fun setPhase(phase: AndroidTvRemotePhase, message: String? = null) {
        _state.update { it.copy(phase = phase, message = message) }
    }

    private fun closeConnections() {
        job?.cancel()
        job = null
        val s = session
        session = null
        runCatching { s?.close() }
        runCatching { pairing?.close() }
        pairing = null
    }

    private fun prefs(): SharedPreferences? =
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun pinFor(target: DiscoveredDevice): String? = prefs()?.getString(PIN_PREFIX + target.id, null)

    // ── Identidad TLS en AndroidKeyStore ────────────────────────────────────

    @Volatile private var cachedIdentity: AndroidTvIdentity? = null

    /**
     * Certificado autofirmado RSA 2048 que AndroidKeyStore genera junto con la clave; la clave privada
     * nunca sale del almacén seguro. La tele recuerda este certificado al emparejar.
     */
    @Synchronized
    private fun identity(): AndroidTvIdentity {
        cachedIdentity?.let { return it }
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!ks.containsAlias(KEY_ALIAS)) generateKey()
        val cert = ks.getCertificate(KEY_ALIAS) as X509Certificate
        val key = ks.getKey(KEY_ALIAS, null) as PrivateKey
        return AndroidTvIdentity(arrayOf<KeyManager>(SingleKeyManager(cert, key)), cert).also { cachedIdentity = it }
    }

    private fun generateKey() {
        val start = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }.time
        val end = Calendar.getInstance().apply { add(Calendar.YEAR, 30) }.time
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_DECRYPT or KeyProperties.PURPOSE_ENCRYPT
        )
            .setKeySize(2048)
            .setCertificateSubject(X500Principal("CN=Castly"))
            .setCertificateSerialNumber(BigInteger.valueOf(System.currentTimeMillis()))
            .setCertificateNotBefore(start)
            .setCertificateNotAfter(end)
            .setDigests(
                KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512
            )
            // TLS 1.2 firma con PKCS#1 y TLS 1.3 con PSS (Conscrypt lo hace con RSA sin padding).
            .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE, KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1)
            .setRandomizedEncryptionRequired(false)
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").apply {
            initialize(spec)
            generateKeyPair()
        }
    }

    /** Presenta siempre el mismo certificado de cliente (las claves de AndroidKeyStore no van en un KeyManagerFactory). */
    private class SingleKeyManager(
        private val cert: X509Certificate,
        private val key: PrivateKey
    ) : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(KEY_ALIAS)
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = KEY_ALIAS
        override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = KEY_ALIAS
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        override fun getCertificateChain(alias: String?): Array<X509Certificate> = arrayOf(cert)
        override fun getPrivateKey(alias: String?): PrivateKey = key
    }
}
