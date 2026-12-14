package dev.hatak.carplayprobe

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier

/**
 * Root-free join to the car's Wi-Fi AP via [WifiNetworkSpecifier] (API 29+), replacing the
 * root `cmd wifi connect-network`. The car's AP is a local, internet-less peer network, so we
 * request it with the INTERNET capability removed and bind the process to the resulting
 * [Network] so the in-app receiver's sockets ride that interface (wlan0 on the car AP).
 *
 * Android shows a one-time system dialog asking the user to approve joining the SSID — that's
 * a tap, not root. The network stays up only while the request is held, so keep [callback]
 * registered for the whole CarPlay session and call [release] when done.
 */
class WifiJoin(
    private val context: Context,
    private val onUnavailable: () -> Unit = {},
    private val onLost: () -> Unit = {},
    private val log: (String) -> Unit,
) {
    private var cm: ConnectivityManager? = null
    private var callback: ConnectivityManager.NetworkCallback? = null

    /** [onJoined] fires with the bound [Network] once connected (process is bound to it first). */
    fun join(ssid: String, passphrase: String, onJoined: (Network) -> Unit) {
        val mgr = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (mgr == null) { log("wifi: ConnectivityManager unavailable"); return }
        cm = mgr
        val specifier = WifiNetworkSpecifier.Builder()
            .setSsid(ssid)
            .setWpa2Passphrase(passphrase)
            .build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            // The car AP has no internet — don't require it, or the request never resolves.
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val bound = try { mgr.bindProcessToNetwork(network) } catch (e: Exception) {
                    log("wifi: bindProcessToNetwork threw: ${e.message}"); false
                }
                log("wifi: joined '$ssid' (network=$network, boundProcess=$bound) — NO ROOT")
                try { onJoined(network) } catch (e: Exception) { log("wifi: onJoined hook failed: ${e.message}") }
            }
            override fun onUnavailable() {
                log("wifi: join '$ssid' UNAVAILABLE (user declined, wrong pass, or AP not found)")
                runCatching { onUnavailable() }
            }
            override fun onLost(network: Network) { log("wifi: lost '$ssid' network"); runCatching { onLost() } }
            // Live link state (signal, band, link speed) for the screen-lag diagnostics; no location needed.
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                (caps.transportInfo as? android.net.wifi.WifiInfo)?.let { CarWifiStats.info = it }
            }
        }
        callback = cb
        try {
            mgr.requestNetwork(request, cb)
            log("wifi: requesting join to '$ssid' (WifiNetworkSpecifier; a system approval dialog may appear) …")
        } catch (e: Exception) {
            log("wifi: requestNetwork threw: ${e.message}")
        }
    }

    fun release() {
        val mgr = cm ?: return
        try { mgr.bindProcessToNetwork(null) } catch (_: Exception) {}
        callback?.let { try { mgr.unregisterNetworkCallback(it) } catch (_: Exception) {} }
        callback = null
    }
}

/** The car Wi-Fi link as Android last reported it (WifiJoin's callback), for the screen-lag diagnostics. */
object CarWifiStats {
    @Volatile var info: android.net.wifi.WifiInfo? = null
}
