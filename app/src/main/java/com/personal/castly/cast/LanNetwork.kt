package com.personal.castly.cast

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.NetworkInterface
import java.net.URL

/**
 * La red local donde están los TVs. Con una VPN activa la red por defecto del celular es la VPN:
 * el multicast SSDP y los pedidos al TV se irían por el túnel y nunca llegarían. Por eso los
 * sockets hacia el TV se atan explícitamente al Wi-Fi.
 *
 * Sin [init] (tests en JVM) todo cae en el comportamiento normal de Java.
 */
object LanNetwork {

    private const val TAG = "LanNetwork"

    @Volatile
    private var connectivity: ConnectivityManager? = null

    fun init(context: Context) {
        connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    }

    /** El Wi-Fi (o Ethernet) conectado, o null si no hay. */
    fun current(): Network? {
        val cm = connectivity ?: return null
        return try {
            @Suppress("DEPRECATION") // getAllNetworks: la alternativa (callbacks) es asíncrona
            cm.allNetworks.firstOrNull { network ->
                val caps = cm.getNetworkCapabilities(network) ?: return@firstOrNull false
                (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "No se pudo averiguar la red Wi-Fi: ${e.message}")
            null
        }
    }

    /** Cómo está conectado el celular, para explicar por qué no aparece ninguna TV. */
    data class Status(val onWifi: Boolean, val vpnActive: Boolean, val ipv4: String?)

    fun status(): Status {
        val cm = connectivity ?: return Status(onWifi = true, vpnActive = false, ipv4 = null)
        val wifi = current()
        val vpn = try {
            cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        } catch (e: RuntimeException) {
            false
        }
        val ipv4 = wifi?.let { network ->
            runCatching { cm.getLinkProperties(network) }.getOrNull()?.linkAddresses
                ?.map { it.address }?.firstOrNull { it is java.net.Inet4Address }?.hostAddress
        }
        return Status(onWifi = wifi != null, vpnActive = vpn, ipv4 = ipv4)
    }

    /** La interfaz del Wi-Fi (para el multicast), o la primera wlan levantada. */
    fun networkInterface(): NetworkInterface? = try {
        val name = runCatching { current()?.let { connectivity?.getLinkProperties(it)?.interfaceName } }.getOrNull()
        name?.let { NetworkInterface.getByName(it) }
            ?: NetworkInterface.getNetworkInterfaces()?.toList()?.firstOrNull {
                it.isUp && !it.isLoopback && it.supportsMulticast() && it.name.startsWith("wlan")
            }
    } catch (e: Exception) {
        null
    }

    fun openConnection(url: String): HttpURLConnection {
        val target = URL(url)
        val network = current()
        return (network?.openConnection(target) ?: target.openConnection()) as HttpURLConnection
    }

    fun bind(socket: DatagramSocket) {
        val network = current() ?: return
        try {
            network.bindSocket(socket)
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo atar el socket al Wi-Fi: ${e.message}")
        }
    }
}
