package dev.hatak.carplayprobe

import android.content.Context
import android.provider.Settings
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * The car's native extras over the session's iAP2 link (besides now playing, see [NowPlaying]): phone
 * battery, signal and carrier, the call and the car's answer / end buttons, the car's GPS, and the phone's
 * name / language / time. One instance per CarPlay session; [send] queues an update on the link.
 */
class CarFeatures(private val ctx: Context, private val send: (ByteArray) -> Unit, private val log: (String) -> Unit) {
    @Volatile private var callReq: Set<Int>? = null
    @Volatile private var commsReq: Set<Int>? = null
    @Volatile private var call = PhoneStatus.Call(PhoneStatus.STATE_IDLE, null, null, false)
    @Volatile private var comms: PhoneStatus.Comms? = null
    @Volatile private var callUuid = UUID.randomUUID().toString().uppercase()
    private var telephonyOn = false
    private var batteryOn = false
    private var locationOn = false

    /** The link is authenticated: tell the car about the phone, and ask for its GPS if wanted. */
    fun onAuthenticated(carAccepts: Set<Int>) {
        if (Iap2Car.DEVICE_INFORMATION_UPDATE in carAccepts)
            send(Iap2Car.deviceName(Settings.Global.getString(ctx.contentResolver, Settings.Global.DEVICE_NAME) ?: android.os.Build.MODEL))
        if (Iap2Car.DEVICE_LANGUAGE_UPDATE in carAccepts) send(Iap2Car.deviceLanguage(Locale.getDefault().language))
        if (Iap2Car.DEVICE_TIME_UPDATE in carAccepts) {
            val now = System.currentTimeMillis()
            val tz = TimeZone.getDefault()
            send(Iap2Car.deviceTime(now / 1000, tz.rawOffset / 60000, if (tz.inDaylightTime(java.util.Date(now))) tz.dstSavings / 60000 else 0))
        }
        if (Iap2Car.START_LOCATION_INFORMATION in carAccepts && CarLocation.wanted(ctx)) {
            locationOn = true
            send(Iap2Car.startLocation())
            log("car: asked the car for its GPS")
        }
    }

    fun onCarMessage(msg: Iap2Control.Message) {
        when (msg.id) {
            Iap2Car.START_POWER_UPDATES -> {
                val req = Iap2Car.requested(msg)
                log("car: wants phone battery (${req.sorted()})")
                batteryOn = true
                PhoneStatus.startBattery(ctx) { b ->
                    log("car: battery ${b.percent}%" + if (b.charging) " charging" else "")
                    send(Iap2Car.powerUpdate(req, b))
                }
            }
            Iap2Car.STOP_POWER_UPDATES -> { batteryOn = false; PhoneStatus.stopBattery(ctx) }
            Iap2Car.START_CALL_STATE_UPDATES -> {
                callReq = Iap2Car.requested(msg)
                log("car: wants call state (${callReq?.sorted()})")
                startTelephony()
                sendCall()
            }
            Iap2Car.STOP_CALL_STATE_UPDATES -> callReq = null
            Iap2Car.START_COMMUNICATIONS_UPDATES -> {
                commsReq = Iap2Car.requested(msg)
                log("car: wants phone status (${commsReq?.sorted()})")
                startTelephony()
                sendComms()
            }
            Iap2Car.STOP_COMMUNICATIONS_UPDATES -> commsReq = null
            Iap2Car.ACCEPT_CALL -> { log("car: answer button"); PhoneStatus.answer(ctx) }
            Iap2Car.END_CALL -> { log("car: end-call button"); PhoneStatus.hangUp(ctx) }
            Iap2Car.LOCATION_INFORMATION -> if (locationOn) Iap2Car.nmea(msg)?.let { CarLocation.onNmea(ctx, it) }
        }
    }

    private fun startTelephony() {
        if (telephonyOn) return
        telephonyOn = true
        PhoneStatus.startTelephony(ctx,
            onComms = { c -> comms = c; sendComms() },
            onCall = { c ->
                if (call.state == PhoneStatus.STATE_IDLE && c.state != PhoneStatus.STATE_IDLE)
                    callUuid = UUID.randomUUID().toString().uppercase()   // a new call
                call = c
                sendCall()
            })
    }

    private fun sendCall() {
        val req = callReq ?: return
        send(Iap2Car.callStateUpdate(req, call, callUuid))
    }

    private fun sendComms() {
        val req = commsReq ?: return
        val c = comms ?: return
        send(Iap2Car.communicationsUpdate(req, c, PhoneStatus.has(ctx, android.Manifest.permission.ANSWER_PHONE_CALLS)))
    }

    fun stop() {
        if (batteryOn) PhoneStatus.stopBattery(ctx)
        if (telephonyOn) PhoneStatus.stopTelephony()
        if (locationOn) CarLocation.stop()
        batteryOn = false; telephonyOn = false; locationOn = false
        callReq = null; commsReq = null
    }
}
