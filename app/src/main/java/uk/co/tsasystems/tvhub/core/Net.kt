package uk.co.tsasystems.tvhub.core

import android.content.Context
import android.net.ConnectivityManager
import java.net.Inet4Address

object Net {
    /** The TV's IPv4 address on the active network (Wi-Fi or Ethernet). */
    fun localIp(context: Context): String? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val lp = cm.getLinkProperties(cm.activeNetwork) ?: return null
        return lp.linkAddresses
            .map { it.address }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
    }
}
