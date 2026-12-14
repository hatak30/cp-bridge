package dev.hatak.carplayprobe

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.ServiceState
import android.telephony.SignalStrength
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import java.util.concurrent.Executor

/**
 * The phone's own status for the car's native displays, over iAP2: battery (power updates), signal and
 * carrier (communications updates) and the cellular call (call state updates), plus the car's call buttons
 * (answer / end). The call itself stays on the phone; the car only shows it and controls it.
 *
 * Battery needs nothing. Signal, carrier and the call need the phone-status permission; the caller's number
 * and name need call-log and contacts; answering and ending need the answer-calls permission. Whatever isn't
 * granted is simply left out.
 */
object PhoneStatus {
    data class Battery(val percent: Int, val charging: Boolean, val full: Boolean, val pluggedIn: Boolean)
    /** [bars] -1 = unknown (no phone-status permission): signal and registration are then left out. */
    data class Comms(val bars: Int, val carrier: String?, val inService: Boolean, val airplane: Boolean, val activeCalls: Int)
    /** [state]: [STATE_IDLE], [STATE_RINGING], [STATE_ACTIVE]. */
    data class Call(val state: Int, val number: String?, val name: String?, val incoming: Boolean)

    const val STATE_IDLE = 0
    const val STATE_RINGING = 1
    const val STATE_ACTIVE = 2

    /** Permissions for calls and signal on the car (asked from the card). */
    val CALL_PERMISSIONS = arrayOf(
        Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_CALL_LOG,
        Manifest.permission.READ_CONTACTS, Manifest.permission.ANSWER_PHONE_CALLS,
    )

    fun has(ctx: Context, perm: String) = ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
    fun callsAllowed(ctx: Context) = CALL_PERMISSIONS.all { has(ctx, it) }

    private val main = Handler(Looper.getMainLooper())
    private val mainExec = Executor { main.post(it) }

    // ---- Battery ------------------------------------------------------------------------------------
    private var batteryReceiver: BroadcastReceiver? = null

    fun startBattery(ctx: Context, onChange: (Battery) -> Unit) {
        val app = ctx.applicationContext
        main.post {
            stopBatteryNow(app)
            var last: Battery? = null
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                    val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    val b = Battery(
                        percent = if (level < 0) 0 else level * 100 / scale,
                        charging = status == BatteryManager.BATTERY_STATUS_CHARGING,
                        full = status == BatteryManager.BATTERY_STATUS_FULL,
                        pluggedIn = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0,
                    )
                    if (b != last) { last = b; onChange(b) }
                }
            }
            batteryReceiver = r
            app.registerReceiver(r, IntentFilter(Intent.ACTION_BATTERY_CHANGED))   // sticky: fires at once
        }
    }

    fun stopBattery(ctx: Context) { val app = ctx.applicationContext; main.post { stopBatteryNow(app) } }

    private fun stopBatteryNow(app: Context) {
        batteryReceiver?.let { runCatching { app.unregisterReceiver(it) } }
        batteryReceiver = null
    }

    // ---- Signal, carrier and the call -------------------------------------------------------------
    private var tmCallback: TelephonyCallback? = null
    private var tm: TelephonyManager? = null
    private var callReceiver: BroadcastReceiver? = null
    private var comms = Comms(0, null, false, false, 0)
    private var call = Call(STATE_IDLE, null, null, false)
    private var onComms: ((Comms) -> Unit)? = null
    private var onCall: ((Call) -> Unit)? = null
    private var appCtx: Context? = null

    /** Follow signal, carrier and the call; each callback fires at once with the current state, then on change. */
    @SuppressLint("MissingPermission")   // checked: nothing registers without READ_PHONE_STATE
    fun startTelephony(ctx: Context, onComms: (Comms) -> Unit, onCall: (Call) -> Unit) {
        val app = ctx.applicationContext
        main.post {
            stopTelephonyNow()
            appCtx = app
            this.onComms = onComms; this.onCall = onCall
            val t = app.getSystemService(TelephonyManager::class.java)
            tm = t
            comms = Comms(-1, t.networkOperatorName?.takeIf { it.isNotBlank() }, false, airplane(app), 0)
            if (!has(app, Manifest.permission.READ_PHONE_STATE)) {
                LogBus.log("phone: no phone-status permission, the car gets the carrier name only")
                onComms(comms); onCall(call)
                return@post
            }
            val cb = object : TelephonyCallback(), TelephonyCallback.SignalStrengthsListener,
                TelephonyCallback.ServiceStateListener, TelephonyCallback.CallStateListener {
                override fun onSignalStrengthsChanged(s: SignalStrength) = updateComms(comms.copy(bars = s.level))
                override fun onServiceStateChanged(s: ServiceState) = updateComms(comms.copy(
                    inService = s.state == ServiceState.STATE_IN_SERVICE, airplane = airplane(app),
                    carrier = s.operatorAlphaLong?.takeIf { it.isNotBlank() } ?: t.networkOperatorName?.takeIf { it.isNotBlank() }))
                override fun onCallStateChanged(state: Int) = onCallState(state, null)
            }
            runCatching { t.registerTelephonyCallback(mainExec, cb); tmCallback = cb }
                .onFailure { LogBus.log("phone: telephony callback failed: ${it.message}") }
            // The caller's number comes only with the PHONE_STATE broadcast (and only with call-log access).
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    @Suppress("DEPRECATION") val n = i.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
                    if (n != null) onCallState(when (i.getStringExtra(TelephonyManager.EXTRA_STATE)) {
                        TelephonyManager.EXTRA_STATE_RINGING -> TelephonyManager.CALL_STATE_RINGING
                        TelephonyManager.EXTRA_STATE_OFFHOOK -> TelephonyManager.CALL_STATE_OFFHOOK
                        else -> TelephonyManager.CALL_STATE_IDLE
                    }, n)
                }
            }
            callReceiver = r
            app.registerReceiver(r, IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED))
            onComms(comms); onCall(call)
        }
    }

    fun stopTelephony() { main.post { stopTelephonyNow() } }

    private fun stopTelephonyNow() {
        tmCallback?.let { cb -> runCatching { tm?.unregisterTelephonyCallback(cb) } }
        callReceiver?.let { r -> runCatching { appCtx?.unregisterReceiver(r) } }
        tmCallback = null; callReceiver = null; tm = null
        onComms = null; onCall = null
        call = Call(STATE_IDLE, null, null, false)
    }

    private fun updateComms(c: Comms) {
        val next = c.copy(activeCalls = if (call.state == STATE_IDLE) 0 else 1)
        if (next != comms) { comms = next; onComms?.invoke(next) }
    }

    private fun onCallState(androidState: Int, number: String?) {
        val prev = call
        val state = when (androidState) {
            TelephonyManager.CALL_STATE_RINGING -> STATE_RINGING
            TelephonyManager.CALL_STATE_OFFHOOK -> STATE_ACTIVE
            else -> STATE_IDLE
        }
        val num = when {
            state == STATE_IDLE -> null
            number != null -> number
            else -> prev.number
        }
        val incoming = when {
            state == STATE_RINGING -> true
            state == STATE_ACTIVE && prev.state == STATE_IDLE -> false   // went straight off-hook: outgoing
            state == STATE_ACTIVE -> prev.incoming
            else -> false
        }
        val next = Call(state, num, if (num != null && num == prev.number) prev.name else num?.let { contactName(it) }, incoming)
        if (next != prev) {
            call = next
            LogBus.log("phone: call ${listOf("idle", "ringing", "active")[state]}" + if (incoming) " (incoming)" else "")
            onCall?.invoke(next)
            updateComms(comms)
        }
    }

    private fun contactName(number: String): String? {
        val c = appCtx ?: return null
        if (!has(c, Manifest.permission.READ_CONTACTS)) return null
        return runCatching {
            c.contentResolver.query(
                Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null,
            )?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
    }

    private fun airplane(c: Context) = Settings.Global.getInt(c.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0

    // ---- The car's call buttons -------------------------------------------------------------------
    @SuppressLint("MissingPermission")
    fun answer(ctx: Context) {
        if (!has(ctx, Manifest.permission.ANSWER_PHONE_CALLS)) { LogBus.log("phone: car asked to answer, no permission"); return }
        runCatching { ctx.getSystemService(TelecomManager::class.java).acceptRingingCall() }
            .onSuccess { LogBus.log("phone: answered from the car") }
            .onFailure { LogBus.log("phone: answer failed: ${it.message}") }
    }

    @SuppressLint("MissingPermission")
    fun hangUp(ctx: Context) {
        if (!has(ctx, Manifest.permission.ANSWER_PHONE_CALLS)) { LogBus.log("phone: car asked to end the call, no permission"); return }
        @Suppress("DEPRECATION")
        runCatching { ctx.getSystemService(TelecomManager::class.java).endCall() }
            .onSuccess { LogBus.log("phone: ended from the car: $it") }
            .onFailure { LogBus.log("phone: end call failed: ${it.message}") }
    }
}
