package io.horizontalsystems.walletkit.mpc

import android.content.Context
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.URI

internal fun nearbyVaultLabel(name: String): String? = name.takeIf {
    it.isNotBlank() && it.length <= 63 && it.all { character -> character in ' '..'~' }
}

/** mDNS is a convenience only. Trust comes from the invitation and the pinned device IDs. */
class MpcLanDiscovery(context: Context) : AutoCloseable {
    private val nsd = requireNotNull(context.getSystemService(NsdManager::class.java))
    private val network = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
    // A null snapshot means discovery failed. An empty one is still searching.
    private val found = MutableStateFlow<Set<String>?>(emptySet())
    val services = found.asStateFlow()
    private var registration: NsdManager.RegistrationListener? = null
    private var discovery: NsdManager.DiscoveryListener? = null

    fun bindAddress(): String {
        val link = network.getLinkProperties(network.activeNetwork)
        val ip = link?.linkAddresses?.map { it.address }?.filterIsInstance<Inet4Address>()
            ?.firstOrNull { it.isSiteLocalAddress } ?: error("Connect to a private local network")
        return "${ip.hostAddress}:0"
    }

    fun advertise(url: String) {
        val info = NsdServiceInfo().apply {
            serviceName = "Thwallet"
            serviceType = TYPE
            port = URI(url).port
        }
        registration = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) = Unit
        }.also { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, it) }
    }

    @Synchronized
    fun discover() {
        if (discovery != null) return
        found.value = emptySet()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStartDiscoveryFailed(type: String, code: Int) = unavailable(this)
            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
            override fun onServiceFound(info: NsdServiceInfo) = update(this, info.serviceName, true)
            override fun onServiceLost(info: NsdServiceInfo) = update(this, info.serviceName, false)
        }
        discovery = listener
        try {
            nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: RuntimeException) {
            unavailable(listener)
        }
    }

    @Synchronized
    private fun unavailable(listener: NsdManager.DiscoveryListener) {
        if (discovery !== listener) return
        discovery = null
        found.value = null
    }

    @Synchronized
    private fun update(listener: NsdManager.DiscoveryListener, name: String, present: Boolean) {
        if (discovery !== listener) return
        val label = nearbyVaultLabel(name) ?: return
        val names = found.value ?: return
        if (present && names.size >= 16) return
        found.value = if (present) names + label else names - label
    }

    @Synchronized
    override fun close() {
        registration?.let { runCatching { nsd.unregisterService(it) } }
        discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        registration = null
        discovery = null
        found.value = emptySet()
    }

    companion object {
        const val TYPE = "_thwallet-mpc._tcp"
    }
}
