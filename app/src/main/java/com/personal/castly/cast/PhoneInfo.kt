package com.personal.castly.cast

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import com.personal.castly.BuildConfig
import com.personal.castly.core.stream.MediaStreamServer
import com.personal.castly.data.settings.AppSettings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Datos del celular y de la app para el informe de un cast: con qué versión y en qué red se mandó. */
internal fun phoneInfo(context: Context): List<String> = listOfNotNull(
    "Celular: ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
    appVersion(context),
    "Red del celular: ${network(context)}",
    "Ajustes: bloquear publicidad ${yesNo(AppSettings.adBlockEnabled.value)}"
)

private fun yesNo(value: Boolean) = if (value) "sí" else "no"

/** La fecha de instalación dice qué APK tiene (todas las de prueba se llaman igual). */
private fun appVersion(context: Context): String? = runCatching {
    val info = context.packageManager.getPackageInfo(context.packageName, 0)
    val installed = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.ROOT).format(Date(info.lastUpdateTime))
    "Castly ${info.versionName} · ${BuildConfig.BUILD_ID} (${context.packageName}, instalada $installed)"
}.getOrNull()

private fun network(context: Context): String {
    val parts = mutableListOf<String>()
    val cm = context.getSystemService(ConnectivityManager::class.java)
    val active = runCatching { cm?.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
    if (LanNetwork.current() == null) parts += "sin Wi-Fi"
    if (active?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) parts += "VPN activa"
    if (active?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) parts += "internet por datos móviles"
    runCatching {
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION") // la alternativa (NetworkCallback) es asíncrona; banda, señal y velocidad no piden permisos
        val info = wifi.connectionInfo
        if (info != null && info.frequency > 0) {
            val band = when {
                info.frequency >= 5925 -> "6 GHz"
                info.frequency >= 4900 -> "5 GHz"
                else -> "2,4 GHz"
            }
            parts += "Wi-Fi $band, señal ${info.rssi} dBm, ${info.linkSpeed} Mbps"
        }
    }
    MediaStreamServer.localIpAddress()?.let { parts += "IP $it" }
    return parts.joinToString(" · ").ifEmpty { "desconocida" }
}
