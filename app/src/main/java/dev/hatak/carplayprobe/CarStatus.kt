package dev.hatak.carplayprobe

/** Coarse, user-facing connection state for the main screen (updated by the service). */
object CarStatus {
    @Volatile var serverRunning = false
    @Volatile var phase = "Stopped"

    fun set(p: String) {
        phase = p
    }

    /** Where the connection is, for the status panel: Bluetooth -> car Wi-Fi -> CarPlay -> playing. */
    enum class Stage { STOPPED, BLUETOOTH, WIFI, CARPLAY, ACTIVE }

    /**
     * The status panel's view of [phase]: a one-line [title], a hint (shown on two lines), the current
     * [step] (0 Bluetooth, 1 Wi-Fi, 2 CarPlay, 3 playing); [problem] = something failed and the app is
     * recovering; [needsYou] = the user must act. Titles are short so the panel never changes height.
     */
    class View(val stage: Stage, val step: Int, val title: String, val hint: String,
               val problem: Boolean = false, val needsYou: Boolean = false)

    fun view(phase: String = this.phase, running: Boolean = serverRunning): View = when {
        !running || phase.startsWith("Stopped") ->
            View(Stage.STOPPED, -1, "Stopped", "Press Start, then choose CarPlay in the car.")
        phase.startsWith("Waiting for the car") ->
            View(Stage.BLUETOOTH, 0, "Waiting for the car", "Turn on CarPlay in the car, or wait: it connects over Bluetooth by itself.")
        phase.startsWith("Car connected over Bluetooth") ->
            View(Stage.BLUETOOTH, 0, "Pairing with the car", "If the car shows a code, confirm the same code on both screens.")
        phase.contains("Wi-Fi pop-up") ->
            View(Stage.WIFI, 1, "Tap CONNECT on the Wi-Fi pop-up", "The phone asks before joining the car's Wi-Fi network.", needsYou = true)
        phase.startsWith("Couldn't join") ->
            View(Stage.WIFI, 1, "Couldn't join the car's Wi-Fi", "Waiting for the car to try again in a moment.", problem = true)
        phase.startsWith("On the car's Wi-Fi") ->
            View(Stage.CARPLAY, 2, "Starting CarPlay", "On the car's Wi-Fi; setting up the car's screen and sound…")
        phase.startsWith("CarPlay active") ->
            View(Stage.ACTIVE, 3, "CarPlay active", "Streaming to the car. Use the car's screen, knob and buttons.")
        phase.startsWith("Car disconnected") ->
            View(Stage.BLUETOOTH, 0, "Car disconnected", "The app restarts and reconnects by itself.", problem = true)
        else -> View(Stage.BLUETOOTH, 0, phase, "")
    }
}
