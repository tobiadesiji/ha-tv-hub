package uk.co.tsasystems.tvhub.setup

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import uk.co.tsasystems.tvhub.ha.HaOrigin
import java.net.Inet4Address

/** Browse only while the QR screen is visible. Suggestions always require explicit approval. */
@Suppress("DEPRECATION")
class HaDiscovery(context: Context) : NsdManager.DiscoveryListener {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val candidates = linkedMapOf<String, String>()
    private val queue = linkedMapOf<String, NsdServiceInfo>()
    private var resolving = false
    private var active = false

    @Synchronized fun start() {
        if (active || nsd == null) return
        active = true
        runCatching { nsd.discoverServices("_home-assistant._tcp.", NsdManager.PROTOCOL_DNS_SD, this) }
            .onFailure { active = false }
    }

    @Synchronized fun stop() {
        if (!active) return
        active = false
        runCatching { nsd?.stopServiceDiscovery(this) }
        queue.clear()
        candidates.clear()
    }

    @Synchronized fun addresses() = candidates.values.distinct().sorted()

    @Synchronized override fun onServiceFound(info: NsdServiceInfo) {
        if (!active || candidates.size + queue.size >= 12) return
        queue[info.serviceName] = info
        next()
    }

    @Synchronized override fun onServiceLost(info: NsdServiceInfo) {
        queue.remove(info.serviceName)
        candidates.remove(info.serviceName)
    }

    // Older Android NSD implementations permit only one outstanding resolution.
    private fun next() {
        if (resolving || !active || nsd == null) return
        val info = queue.values.firstOrNull() ?: return
        resolving = true
        runCatching {
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(service: NsdServiceInfo, errorCode: Int) = resolved(info, null)
                override fun onServiceResolved(service: NsdServiceInfo) {
                    val address = runCatching parse@{
                        if (service.attributes.containsKey("landingpage")) return@parse null
                        val url = service.attributes["internal_url"]?.toString(Charsets.UTF_8)?.trim().orEmpty()
                        val host = service.host
                        when {
                            url.isNotBlank() -> HaOrigin.server(url)
                            host is Inet4Address && host.isSiteLocalAddress && service.port in 1..65535 ->
                                "http://" + host.hostAddress + ":" + service.port
                            else -> null
                        }
                    }.getOrNull()
                    resolved(info, address)
                }
            })
        }.onFailure { resolved(info, null) }
    }

    @Synchronized private fun resolved(info: NsdServiceInfo, address: String?) {
        resolving = false
        if (!active) return
        if (queue[info.serviceName] === info) {
            queue.remove(info.serviceName)
            if (address != null) candidates[info.serviceName] = address
        }
        next()
    }

    override fun onDiscoveryStarted(serviceType: String) = Unit
    override fun onDiscoveryStopped(serviceType: String) = Unit
    override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = stop()
    override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
}
