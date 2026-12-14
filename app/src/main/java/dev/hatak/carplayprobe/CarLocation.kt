package dev.hatak.carplayprobe

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.location.provider.ProviderProperties
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings

/**
 * The car's GPS for the phone's apps (Google Maps etc.): the car sends NMEA over iAP2 and we hand each fix
 * to Android as the GPS position. It keeps working where the phone loses the sky (tunnels, garages), since
 * the car's navigation also dead-reckons. Android only allows that for the app chosen as "mock location
 * app" in developer options, and it's opt-in ([enabled]). If fixes stop for [STALE_MS], the phone's own
 * GPS takes over again.
 *
 * A manual fallback only: the car sends one fix a second, about 1 s late (car log 2026-10-29), so with a
 * clear sky the phone's own GPS tracks better. The app never switches it on by itself.
 */
object CarLocation {
    private const val PREFS = "car_location"
    private const val KEY_ENABLED = "enabled"
    private const val STALE_MS = 3000L
    private const val PROVIDER = LocationManager.GPS_PROVIDER

    private val main = Handler(Looper.getMainLooper())
    private var lm: LocationManager? = null
    private var providerOn = false
    private var fixes = 0
    private val nmea = Nmea()

    fun enabled(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)
    fun setEnabled(ctx: Context, on: Boolean) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply()

    /** Is this app the phone's mock location app (developer options)? */
    fun isMockApp(ctx: Context): Boolean = runCatching {
        ctx.getSystemService(AppOpsManager::class.java)
            .unsafeCheckOpNoThrow(AppOpsManager.OPSTR_MOCK_LOCATION, Process.myUid(), ctx.packageName) == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    fun openDeveloperOptions(ctx: Context) {
        runCatching { ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { LogBus.log("carlocation: couldn't open developer options: ${it.message}") }
    }

    /** Ready to use the car's GPS this session: switched on and allowed. */
    fun wanted(ctx: Context) = enabled(ctx) && isMockApp(ctx)

    /** NMEA text from the car. Any thread. */
    fun onNmea(ctx: Context, text: String) {
        val app = ctx.applicationContext
        main.post {
            val fix = nmea.feed(text) ?: return@post
            push(app, fix)
        }
    }

    fun stop() { main.post { release("session ended") } }

    private fun push(app: Context, f: Nmea.Fix) {
        val m = lm ?: app.getSystemService(LocationManager::class.java).also { lm = it }
        try {
            if (!providerOn) {
                runCatching { m.removeTestProvider(PROVIDER) }
                m.addTestProvider(PROVIDER, ProviderProperties.Builder()
                    .setHasSatelliteRequirement(true).setHasAltitudeSupport(true).setHasSpeedSupport(true)
                    .setHasBearingSupport(true).setPowerUsage(ProviderProperties.POWER_USAGE_LOW)
                    .setAccuracy(ProviderProperties.ACCURACY_FINE).build())
                m.setTestProviderEnabled(PROVIDER, true)
                providerOn = true
                LogBus.log("carlocation: using the car's GPS")
            }
            val loc = Location(PROVIDER).apply {
                latitude = f.lat; longitude = f.lon; time = f.timeMs
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
                accuracy = f.accuracyM
                f.speedMps?.let { speed = it }
                f.bearingDeg?.let { bearing = it }
                f.altitudeM?.let { altitude = it }
            }
            m.setTestProviderLocation(PROVIDER, loc)
            if (fixes++ % 60 == 0) LogBus.log("carlocation: fix %.5f,%.5f ±%.0f m".format(f.lat, f.lon, f.accuracyM))
        } catch (e: SecurityException) {
            LogBus.log("carlocation: not the mock location app, can't use the car's GPS")
            providerOn = false
            return
        } catch (e: Exception) {
            LogBus.log("carlocation: fix rejected: ${e.message}")
        }
        main.removeCallbacks(staleCheck)
        main.postDelayed(staleCheck, STALE_MS)
    }

    private val staleCheck = Runnable { release("no fix from the car for ${STALE_MS / 1000} s") }

    private fun release(why: String) {
        main.removeCallbacks(staleCheck)
        if (!providerOn) return
        providerOn = false
        runCatching { lm?.removeTestProvider(PROVIDER) }
        LogBus.log("carlocation: back to the phone's GPS ($why)")
    }
}
