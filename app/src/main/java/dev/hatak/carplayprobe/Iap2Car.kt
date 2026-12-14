package dev.hatak.carplayprobe

import dev.hatak.carplayprobe.Iap2Control.Param

/**
 * iAP2 messages for the car's native displays beyond now playing: phone battery (power), signal/carrier
 * (communications), the call (call state) and the car's call buttons, the car's GPS (location), and the
 * phone's name / language / time. Layouts as the box's device side builds them (libiap2CPP shark* functions,
 * see the 2026-10-29 extraction); the car's call buttons follow Apple's iAP2 numbering (the box never
 * implemented them). Plain Kotlin, so desk tests can run it.
 */
object Iap2Car {
    // Power
    const val START_POWER_UPDATES = 0xAE00
    const val POWER_UPDATE = 0xAE01
    const val STOP_POWER_UPDATES = 0xAE02
    // Calls and communications
    const val START_CALL_STATE_UPDATES = 0x4154
    const val CALL_STATE_UPDATE = 0x4155
    const val STOP_CALL_STATE_UPDATES = 0x4156
    const val START_COMMUNICATIONS_UPDATES = 0x4157
    const val COMMUNICATIONS_UPDATE = 0x4158
    const val STOP_COMMUNICATIONS_UPDATES = 0x4159
    const val ACCEPT_CALL = 0x415B
    const val END_CALL = 0x415C
    // Location
    const val START_LOCATION_INFORMATION = 0xFFFA
    const val LOCATION_INFORMATION = 0xFFFB
    const val STOP_LOCATION_INFORMATION = 0xFFFC
    // Device updates
    const val DEVICE_INFORMATION_UPDATE = 0x4E09
    const val DEVICE_LANGUAGE_UPDATE = 0x4E0A
    const val DEVICE_TIME_UPDATE = 0x4E0B

    val NAMES = mapOf(
        START_POWER_UPDATES to "StartPowerUpdates", POWER_UPDATE to "PowerUpdate", STOP_POWER_UPDATES to "StopPowerUpdates",
        START_CALL_STATE_UPDATES to "StartCallStateUpdates", CALL_STATE_UPDATE to "CallStateUpdate",
        STOP_CALL_STATE_UPDATES to "StopCallStateUpdates", START_COMMUNICATIONS_UPDATES to "StartCommunicationsUpdates",
        COMMUNICATIONS_UPDATE to "CommunicationsUpdate", STOP_COMMUNICATIONS_UPDATES to "StopCommunicationsUpdates",
        ACCEPT_CALL to "AcceptCall", END_CALL to "EndCall",
        START_LOCATION_INFORMATION to "StartLocationInformation", LOCATION_INFORMATION to "LocationInformation",
        STOP_LOCATION_INFORMATION to "StopLocationInformation",
        DEVICE_INFORMATION_UPDATE to "DeviceInformationUpdate", DEVICE_LANGUAGE_UPDATE to "DeviceLanguageUpdate",
        DEVICE_TIME_UPDATE to "DeviceTimeUpdate",
    )

    /** The attribute ids a Start… request lists (each as an empty parameter). */
    fun requested(msg: Iap2Control.Message): Set<Int> = msg.params.map { it.id }.toSet()

    private fun str(v: String) = v.toByteArray(Charsets.UTF_8) + byteArrayOf(0)
    private fun u8(v: Int) = byteArrayOf(v.toByte())
    private fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
    private fun bool(v: Boolean) = u8(if (v) 1 else 0)

    // ---- Power (PowerUpdate 0xAE01) ---------------------------------------------------------------
    const val PWR_MAX_CURRENT = 0           // uint16 mA drawn from the car: 0, the phone isn't powered by it
    const val PWR_WILL_CHARGE = 1           // bool
    const val PWR_CHARGER_CONNECTED = 4     // bool
    const val PWR_CHARGING_STATE = 5        // uint8: 0 not charging, 1 charging, 2 charged
    const val PWR_CHARGE_LEVEL = 6          // uint16, percent (the box sends 100)

    fun powerUpdate(req: Set<Int>, b: PhoneStatus.Battery): ByteArray {
        val ps = ArrayList<Param>()
        if (PWR_MAX_CURRENT in req) ps.add(Param(PWR_MAX_CURRENT, u16(0)))
        if (PWR_WILL_CHARGE in req) ps.add(Param(PWR_WILL_CHARGE, bool(false)))
        if (PWR_CHARGER_CONNECTED in req) ps.add(Param(PWR_CHARGER_CONNECTED, bool(b.pluggedIn)))
        if (PWR_CHARGING_STATE in req) ps.add(Param(PWR_CHARGING_STATE, u8(if (b.full) 2 else if (b.charging) 1 else 0)))
        if (PWR_CHARGE_LEVEL in req) ps.add(Param(PWR_CHARGE_LEVEL, u16(b.percent.coerceIn(0, 100))))
        return Iap2Control.build(POWER_UPDATE, ps)
    }

    // ---- Call state (CallStateUpdate 0x4155) ------------------------------------------------------
    const val CS_REMOTE_ID = 0              // string: the number
    const val CS_DISPLAY_NAME = 1           // string
    const val CS_STATUS = 2                 // uint8: 0 disconnected, 2 ringing, 4 active
    const val CS_DIRECTION = 3              // uint8: 1 incoming, 2 outgoing
    const val CS_CALL_UUID = 4              // string
    const val CS_LABEL = 7                  // string
    const val CS_SERVICE = 8                // uint8: 1 telephony
    const val CS_IS_CONFERENCED = 9         // bool

    fun callStateUpdate(req: Set<Int>, c: PhoneStatus.Call, uuid: String): ByteArray {
        val status = when (c.state) { PhoneStatus.STATE_RINGING -> 2; PhoneStatus.STATE_ACTIVE -> 4; else -> 0 }
        val ps = ArrayList<Param>()
        fun add(id: Int, v: ByteArray) { if (id in req) ps.add(Param(id, v)) }
        add(CS_REMOTE_ID, str(c.number ?: ""))
        add(CS_DISPLAY_NAME, str(c.name ?: c.number ?: ""))
        add(CS_STATUS, u8(status))
        add(CS_DIRECTION, u8(if (c.state == PhoneStatus.STATE_IDLE) 0 else if (c.incoming) 1 else 2))
        add(CS_CALL_UUID, str(uuid))
        add(CS_LABEL, str("mobile"))
        add(CS_SERVICE, u8(1))
        add(CS_IS_CONFERENCED, bool(false))
        return Iap2Control.build(CALL_STATE_UPDATE, ps)
    }

    // ---- Communications (CommunicationsUpdate 0x4158) ---------------------------------------------
    const val CM_SIGNAL = 0                 // uint8 bars (the box sends 4)
    const val CM_REGISTRATION = 1           // uint8: 1 not registered, 4 registered (home)
    const val CM_AIRPLANE = 2
    const val CM_CARRIER = 4                // string
    const val CM_CELLULAR = 5
    const val CM_TELEPHONY = 6
    const val CM_FACETIME_AUDIO = 7
    const val CM_FACETIME_VIDEO = 8
    const val CM_MUTE = 9
    const val CM_CALL_COUNT = 10
    const val CM_VOICEMAIL = 11
    const val CM_INITIATE_AVAILABLE = 12
    const val CM_END_ACCEPT_AVAILABLE = 13
    const val CM_SWAP_AVAILABLE = 15
    const val CM_MERGE_AVAILABLE = 16
    const val CM_HOLD_AVAILABLE = 17

    /** [canAnswer]: the car's answer / end buttons work (we hold the permission). */
    fun communicationsUpdate(req: Set<Int>, c: PhoneStatus.Comms, canAnswer: Boolean): ByteArray {
        val ps = ArrayList<Param>()
        fun add(id: Int, v: ByteArray) { if (id in req) ps.add(Param(id, v)) }
        if (c.bars >= 0) {
            add(CM_SIGNAL, u8(c.bars.coerceIn(0, 4)))
            add(CM_REGISTRATION, u8(if (c.inService) 4 else 1))
        }
        add(CM_AIRPLANE, bool(c.airplane))
        c.carrier?.let { add(CM_CARRIER, str(it)) }
        add(CM_CELLULAR, bool(true))
        add(CM_TELEPHONY, bool(true))
        add(CM_FACETIME_AUDIO, bool(false))
        add(CM_FACETIME_VIDEO, bool(false))
        add(CM_MUTE, bool(false))
        add(CM_CALL_COUNT, u8(c.activeCalls))
        add(CM_VOICEMAIL, u8(0))
        add(CM_INITIATE_AVAILABLE, bool(false))
        add(CM_END_ACCEPT_AVAILABLE, bool(canAnswer))
        add(CM_SWAP_AVAILABLE, bool(false))
        add(CM_MERGE_AVAILABLE, bool(false))
        add(CM_HOLD_AVAILABLE, bool(false))
        return Iap2Control.build(COMMUNICATIONS_UPDATE, ps)
    }

    // ---- Location ---------------------------------------------------------------------------------
    const val LOC_GPGGA = 1
    const val LOC_GPRMC = 2

    /** Ask the car for position sentences: RMC (position, speed, course) + GGA (altitude, accuracy). */
    fun startLocation(): ByteArray =
        Iap2Control.build(START_LOCATION_INFORMATION, listOf(Param(LOC_GPGGA, ByteArray(0)), Param(LOC_GPRMC, ByteArray(0))))

    /** The NMEA text in a LocationInformation (param 0), or null. */
    fun nmea(msg: Iap2Control.Message): String? =
        msg.params.firstOrNull { it.id == 0 }?.let { String(it.data, Charsets.UTF_8).trimEnd('\u0000') }

    // ---- Device updates ---------------------------------------------------------------------------
    fun deviceName(name: String) = Iap2Control.build(DEVICE_INFORMATION_UPDATE, listOf(Param(0, str(name))))
    fun deviceLanguage(lang: String) = Iap2Control.build(DEVICE_LANGUAGE_UPDATE, listOf(Param(0, str(lang))))

    /** uint64 seconds since 1970, int16 UTC offset in minutes, uint8 DST offset in minutes (as the box). */
    fun deviceTime(epochSec: Long, offsetMin: Int, dstMin: Int) = Iap2Control.build(DEVICE_TIME_UPDATE, listOf(
        Param(0, ByteArray(8) { ((epochSec shr (56 - 8 * it)) and 0xff).toByte() }),
        Param(1, u16(offsetMin)),
        Param(2, u8(dstMin)),
    ))
}
