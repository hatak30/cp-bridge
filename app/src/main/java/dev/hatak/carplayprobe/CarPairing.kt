package dev.hatak.carplayprobe

import android.content.Context

/**
 * The car this phone has done CarPlay with (its Bluetooth address, saved when the car sends its Wi-Fi
 * details over iAP2). While that car is still paired, Start doesn't make the phone discoverable: a paired
 * car reconnects by itself, and a discoverable phone's Bluetooth (listening every ~1.3 s) shares the radio
 * with the car's 2.4 GHz CarPlay Wi-Fi and made the screen lag (car test 2026-10-15).
 */
object CarPairing {
    private const val PREFS = "car_pairing"
    private const val KEY = "car_mac"

    fun remember(ctx: Context, mac: String) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (p.getString(KEY, null) != mac) {
            p.edit().putString(KEY, mac).apply()
            LogBus.log("pairing: remembered the CarPlay car $mac")
        }
    }

    /** The remembered car's address if it is still paired with this phone, else null (pair it again). */
    fun pairedCar(ctx: Context): String? {
        val mac = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return null
        val adapter = ctx.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter ?: return null
        return runCatching { adapter.bondedDevices.any { it.address.equals(mac, ignoreCase = true) } }
            .getOrDefault(false).let { if (it) mac else null }
    }
}
