package dev.hatak.carplayprobe

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo

/**
 * Root-free Bonjour advertising for the in-app CarPlay receiver, via Android [NsdManager]
 * (replaces the box's libmdnssd-shark, which needs the root mdnsd-shark daemon).
 *
 * The box's receiver advertises `_carplay-ctrl._tcp` with a tiny TXT record — confirmed by
 * resolving the live box receiver from a Mac (`dns-sd -L`):
 *     Android._carplay-ctrl._tcp.local -> :49431   TXT: id=<deviceID>  srcvers=450.14
 * So we publish the same service type + port + TXT. The car browses `_carplay-ctrl._tcp`
 * and connects to the advertised host:port (our in-app receiver's listen socket).
 */
class NsdCarplayAdvertiser(
    private val context: Context,
    private val log: (String) -> Unit,
) {
    companion object {
        const val SERVICE_TYPE = "_carplay-ctrl._tcp"
        const val SRCVERS = "450.14"
    }

    private var nsd: NsdManager? = null
    private var listener: NsdManager.RegistrationListener? = null
    private val extraListeners = mutableListOf<NsdManager.RegistrationListener>()

    /**
     * Publish the receiver's OWN Bonjour record, captured from the box lib by our mDNS shim.
     * [rawType] is the DNS-SD regtype (e.g. `_airplay._tcp.`), [txt] the raw TXT (TLV). This
     * carries the receiver's real `deviceid`/`features`/`pk`/… so the car does pair-verify
     * against the actual keys — no guessing. Can be called for several service types.
     */
    fun registerRaw(rawType: String, name: String, port: Int, txt: ByteArray, fallbackId: String? = null) {
        val mgr = (nsd ?: (context.getSystemService(Context.NSD_SERVICE) as? NsdManager))?.also { nsd = it }
        if (mgr == null) { log("nsd: NsdManager unavailable"); return }
        val type = rawType.trim().trimEnd('.')              // "_airplay._tcp." -> "_airplay._tcp"
        val attrs = parseTxt(txt)
        // The car matches the Bonjour `id` to the iAP2-authenticated device. If the receiver
        // emitted it empty (no deviceID configured), backfill our phone BT MAC.
        if (fallbackId != null) {
            val cur = attrs["id"]
            if (cur == null || cur.isEmpty()) {
                attrs["id"] = fallbackId.toByteArray(Charsets.US_ASCII)
                log("nsd:   backfilled empty id -> $fallbackId")
            }
        }
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = type
            this.port = port
            for ((k, v) in attrs) {
                if (v == null) setAttribute(k, null as String?) else setAttributeBytes(this, k, v)
            }
        }
        val summary = attrs.entries.joinToString(" ") { (k, v) ->
            when {
                v == null -> k
                v.all { b -> (b.toInt() and 0xFF) in 0x20..0x7E } -> "$k=${String(v, Charsets.US_ASCII)}"
                else -> "$k=0x${v.joinToString("") { b -> "%02x".format(b) }}"
            }
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(s: NsdServiceInfo) {
                log("nsd: registered '${s.serviceName}' $type port $port [${attrs.size} TXT] — NO ROOT")
                log("nsd:   TXT: $summary")
            }
            override fun onRegistrationFailed(s: NsdServiceInfo, err: Int) { log("nsd: $type registration FAILED err=$err") }
            override fun onServiceUnregistered(s: NsdServiceInfo) {}
            override fun onUnregistrationFailed(s: NsdServiceInfo, err: Int) {}
        }
        extraListeners.add(l)
        try {
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
            log("nsd: registering $type '$name' port $port (receiver's own record) …")
        } catch (e: Exception) {
            log("nsd: registerService($type) threw: ${e.message}")
            extraListeners.remove(l)
        }
    }

    // NsdServiceInfo.setAttribute(String, byte[]) is binary-safe but @hide; the public
    // String overload re-encodes as UTF-8 and would corrupt binary TXT values (e.g. pk).
    // Use the byte[] overload by reflection, falling back to a Latin-1 String.
    private var setAttrBytes: java.lang.reflect.Method? = null
    private var setAttrBytesTried = false
    private fun setAttributeBytes(info: NsdServiceInfo, key: String, value: ByteArray) {
        if (!setAttrBytesTried) {
            setAttrBytesTried = true
            setAttrBytes = try {
                NsdServiceInfo::class.java.getMethod("setAttribute", String::class.java, ByteArray::class.java)
            } catch (_: Throwable) { null }
        }
        val m = setAttrBytes
        if (m != null) {
            try { m.invoke(info, key, value); return } catch (_: Throwable) {}
        }
        info.setAttribute(key, String(value, Charsets.ISO_8859_1))
    }

    /** Parse a raw DNS-SD TXT record (repeated [len][key] or [len][key=value]) into attributes. */
    private fun parseTxt(txt: ByteArray): LinkedHashMap<String, ByteArray?> {
        val out = LinkedHashMap<String, ByteArray?>()
        var i = 0
        while (i < txt.size) {
            val len = txt[i].toInt() and 0xFF
            i++
            if (len == 0 || i + len > txt.size) break
            val entry = txt.copyOfRange(i, i + len)
            i += len
            val eq = entry.indexOf('='.code.toByte())
            if (eq < 0) {
                out[String(entry, Charsets.UTF_8)] = null
            } else {
                val key = String(entry.copyOfRange(0, eq), Charsets.UTF_8)
                out[key] = entry.copyOfRange(eq + 1, entry.size)
            }
        }
        return out
    }

    /**
     * Advertise the receiver on [port]. [deviceId] is the TXT `id` (the device MAC/identifier
     * the car ties to the iAP2 session); [name] is the Bonjour instance name.
     */
    fun register(port: Int, deviceId: String, name: String = "Android") {
        val mgr = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (mgr == null) { log("nsd: NsdManager unavailable"); return }
        nsd = mgr
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = SERVICE_TYPE
            this.port = port
            setAttribute("id", deviceId)
            setAttribute("srcvers", SRCVERS)
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(s: NsdServiceInfo) {
                log("nsd: registered '${s.serviceName}' $SERVICE_TYPE port $port (id=$deviceId srcvers=$SRCVERS) — discoverable, NO ROOT")
            }
            override fun onRegistrationFailed(s: NsdServiceInfo, err: Int) {
                log("nsd: registration FAILED err=$err")
            }
            override fun onServiceUnregistered(s: NsdServiceInfo) { log("nsd: unregistered '${s.serviceName}'") }
            override fun onUnregistrationFailed(s: NsdServiceInfo, err: Int) { log("nsd: unregistration failed err=$err") }
        }
        listener = l
        try {
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
            log("nsd: registering $SERVICE_TYPE '$name' port $port …")
        } catch (e: Exception) {
            log("nsd: registerService threw: ${e.message}")
        }
    }

    fun unregister() {
        val mgr = nsd ?: return
        listener?.let { try { mgr.unregisterService(it) } catch (_: Exception) {} }
        listener = null
        for (l in extraListeners) { try { mgr.unregisterService(l) } catch (_: Exception) {} }
        extraListeners.clear()
    }
}
