package dev.hatak.carplayprobe

/** The car's identity as it reports it over iAP2 (for the log; our engine always uses the BMW media SETUP). */
object CarInfo {
    @Volatile var manufacturer: String = ""; private set

    fun setManufacturer(m: String) {
        if (m.isEmpty() || m == manufacturer) return
        manufacturer = m
        LogBus.log("car: manufacturer '$m'")
    }
}
