package com.personal.castly.ui.cast

import com.personal.castly.cast.LanNetwork

/**
 * Qué decir cuando la búsqueda no encontró ninguna TV: en vez de un "no se encontró" a secas,
 * lo que se puede ver desde el celular (sin Wi-Fi, VPN, la última TV en otra red) y qué revisar.
 */
object NoTvHelp {

    class Advice(val title: String, val tips: List<String>)

    /**
     * @param knownTvHosts IPs de las TVs usadas antes (la más reciente primero).
     */
    fun advise(status: LanNetwork.Status, knownTvHosts: List<String>): Advice {
        if (!status.onWifi) {
            return Advice(
                "El celular no está conectado a una red Wi-Fi",
                listOf(
                    "Conectalo a la misma Wi-Fi que el TV: con datos móviles no se puede encontrar ningún TV.",
                    "Si el TV está conectado por cable, igual tiene que ser al mismo router."
                )
            )
        }
        val tips = mutableListOf<String>()
        if (status.vpnActive) tips += "Hay una VPN activa en el celular: si el TV sigue sin aparecer, probá apagarla un momento."
        tips += "Fijate que el TV esté prendido (no en espera) y que tenga la red activada."
        val phoneNet = status.ipv4?.let(::subnet)
        val lastTv = knownTvHosts.firstOrNull()
        if (phoneNet != null && lastTv != null && subnet(lastTv) != null && subnet(lastTv) != phoneNet) {
            tips += "El último TV que usaste estaba en otra red (${subnet(lastTv)}.x) y el celular está en $phoneNet.x: " +
                "puede que estés conectado a otra Wi-Fi (o a otro router o repetidor)."
        } else {
            tips += "El celular y el TV tienen que estar en la misma Wi-Fi. Si tenés repetidor o dos redes (2.4 GHz y 5 GHz), probá con la otra."
        }
        tips += "Si nada de eso funciona, apagá el TV desde el enchufe un minuto y volvé a buscar."
        return Advice("No se encontró ninguna TV", tips)
    }

    /** "192.168.1.34" -> "192.168.1" (las redes de las casas son /24). */
    internal fun subnet(host: String): String? {
        val parts = host.trim().removePrefix("http://").substringBefore(':').substringBefore('/').split('.')
        if (parts.size != 4 || parts.any { it.toIntOrNull() == null }) return null
        return parts.take(3).joinToString(".")
    }
}
