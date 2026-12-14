package dev.hatak.carplayprobe

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

// ---- Building blocks shared by the setup cards ------------------------------------------------------

/** Card title row: icon in a tinted circle, title + one-line subtitle, optional trailing control. */
@Composable
private fun CardHeader(icon: Int, title: String, subtitle: String? = null, trailing: (@Composable () -> Unit)? = null) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(40.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
            contentAlignment = Alignment.Center) {
            Icon(painterResource(icon), contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(22.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            subtitle?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        trailing?.invoke()
    }
}

/** Small state pill: green (ok), amber (needs attention) or neutral (null). */
@Composable
private fun StatusChip(text: String, ok: Boolean?) {
    val c = when (ok) { true -> StatusGreen; false -> StatusAmber; null -> MaterialTheme.colorScheme.outline }
    Surface(color = c.copy(alpha = 0.15f), shape = RoundedCornerShape(50)) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (ok != null) Icon(painterResource(if (ok) R.drawable.ic_status_check else R.drawable.ic_status_warning),
                contentDescription = null, tint = c, modifier = Modifier.size(14.dp))
            Text(text, style = MaterialTheme.typography.labelMedium, color = c, fontWeight = FontWeight.SemiBold)
        }
    }
}

/** A numbered step: the number in a filled circle, then the text. */
@Composable
private fun NumberedStep(n: Int, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
        Box(Modifier.size(26.dp).background(MaterialTheme.colorScheme.primary, CircleShape), contentAlignment = Alignment.Center) {
            Text("$n", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onPrimary,
                fontWeight = FontWeight.Bold)
        }
        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 3.dp))
    }
}

/** Section label inside a card ("ONLY ONCE", ...). */
@Composable
private fun SectionLabel(text: String) {
    Text(text.uppercase(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 4.dp))
}

/** One requirement: icon, label, its state as a chip, and a button to fix it when it isn't met. */
@Composable
private fun CheckRow(icon: Int, label: String, ok: Boolean, okText: String, notOkText: String,
                     action: String? = null, onAction: () -> Unit = {}) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(painterResource(icon), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            StatusChip(if (ok) okText else notOkText, ok)
        }
        if (!ok && action != null) FilledTonalButton(onClick = onAction) { Text(action) }
    }
}

/** A hint line with an info icon. */
@Composable
private fun TipRow(text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
        Icon(painterResource(R.drawable.ic_card_info), contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp).padding(top = 2.dp))
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Tinted banner: a positive (green) or attention (amber) message with its icon. */
@Composable
private fun Banner(text: String, ok: Boolean, title: String? = null) {
    val c = if (ok) StatusGreen else StatusAmber
    Surface(color = c.copy(alpha = 0.12f), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(if (ok) R.drawable.ic_status_check else R.drawable.ic_status_warning),
                contentDescription = null, tint = c, modifier = Modifier.size(24.dp))
            Column {
                title?.let { Text(it, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold) }
                Text(text, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

/** Full-width button with a leading icon; [primary] = filled (the main action), else tonal. */
@Composable
private fun ActionButton(text: String, icon: Int, primary: Boolean = true, enabled: Boolean = true, onClick: () -> Unit) {
    val content: @Composable RowScope.() -> Unit = {
        Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(20.dp))
        Text(text, modifier = Modifier.padding(start = 8.dp))
    }
    val m = Modifier.fillMaxWidth().height(52.dp)
    if (primary) Button(onClick = onClick, enabled = enabled, modifier = m, content = content)
    else FilledTonalButton(onClick = onClick, enabled = enabled, modifier = m, content = content)
}

// ---- Cards ---------------------------------------------------------------------------------------

/**
 * Android Auto head-unit certificate. CarPlay and Android Auto are both free; Android Auto only needs this
 * certificate to talk to Android Auto's head-unit server. Paste the token (CPBAA1-…) you were given and it
 * installs. The certificate is not shipped in the app; the token carries it (see [AaCert]).
 */
@Composable
internal fun AaCertCard(enabled: Boolean) {
    val ctx = LocalContext.current
    var installed by remember { mutableStateOf(AaCert.installed()) }
    var input by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    var showApply by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CardHeader(R.drawable.ic_card_key, "Android Auto certificate", "Needed for Android Auto") {
                StatusChip(if (installed) "Installed" else "Not installed", installed)
            }
            if (installed) {
                Banner("The Android Auto certificate is installed on this phone.", ok = true, title = "Ready")
                note?.let { TipRow(it) }
                if (!showApply && enabled)
                    ActionButton("Apply a different token", R.drawable.ic_card_key, primary = false) { showApply = true }
            } else {
                Text("Paste the Android Auto token (CPBAA1-…) you were given, then tap Activate. " +
                    "Mirroring works without it.", style = MaterialTheme.typography.bodyMedium)
            }
            if (enabled && (!installed || showApply)) {
                if (!installed) {
                    ActionButton("Get a token — Ko-fi", R.drawable.ic_card_open, primary = false) {
                        runCatching {
                            ctx.startActivity(Intent(Intent.ACTION_VIEW,
                                android.net.Uri.parse("https://ko-fi.com/s/3467010fdf")))
                        }
                    }
                    TipRow("Opens Ko-fi, where you can get a token to enable Android Auto. " +
                        "Paste it below once you have it.")
                }
                OutlinedTextField(
                    value = input, singleLine = true,
                    onValueChange = { input = it; error = null },
                    label = { Text("Android Auto token") },
                    placeholder = { Text("CPBAA1-…") },
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    isError = error != null,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                ActionButton("Activate", R.drawable.ic_status_check) {
                    when (AaCert.add(ctx, input)) {
                        AaCert.AddOutcome.INSTALLED -> {
                            installed = true; input = ""; showApply = false; error = null
                            note = "Android Auto certificate installed."
                        }
                        AaCert.AddOutcome.BAD_TOKEN ->
                            error = "That doesn't look like a valid Android Auto token. Check you pasted all of it."
                    }
                }
            }
            if (!enabled && !installed) TipRow("Stop the service to paste a token.")
        }
    }
}

/**
 * "Logs" card. A switch turns session logging on/off (persisted); when on, "Send logs by email" emails the
 * session file(s) to support (carplaybridge@proton.me), so a remote tester can hand us a diagnosable log in
 * one tap — no special build needed. Debug builds log unconditionally (switch shown on and locked).
 * Attachments ride the existing FileProvider (authority "<applicationId>.logs", see AndroidManifest); the
 * body carries the phone/version diagnostics.
 */
@Composable
internal fun LogsCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var note by remember { mutableStateOf<String?>(null) }
    val forcedOn = BuildConfig.DEBUG
    var logsOn by remember { mutableStateOf(LogBus.enabled) }

    fun sendLogs() {
        scope.launch {
            val dir = ctx.getExternalFilesDir("logs")
            // Newest two session logs (covers the case where the tester reopened the app after reproducing),
            // plus the HID capture matching the newest session (lets the fake car replay the exact drive).
            val sessions = dir?.listFiles { f -> f.name.startsWith("session-") }
                ?.sortedByDescending { it.lastModified() }?.take(2).orEmpty()
            val hid = sessions.firstOrNull()?.let { s ->
                java.io.File(s.parentFile, "hid-" + s.name.removePrefix("session-").removeSuffix(".log") + ".txt")
            }
            val files = (sessions + listOfNotNull(hid)).filter { it.exists() && it.length() > 0 }

            val subject = "CarPlay Bridge logs — ${android.os.Build.MODEL}"
            val body = buildString {
                append("Logs from CarPlay Bridge.\n\n")
                append("What happened (what you tried, what the car showed):\n\n\n")
                append("— diagnostics —\n")
                append("App: ${BuildConfig.VERSION_NAME} (${BuildConfig.GIT_COMMIT})\n")
                append("Phone: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}\n")
            }

            val uris = ArrayList<android.os.Parcelable>(files.map {
                androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.logs", it)
            })
            val intent = when {
                uris.size > 1 -> Intent(Intent.ACTION_SEND_MULTIPLE)
                    .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                uris.size == 1 -> Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
                else -> Intent(Intent.ACTION_SEND)  // no file yet: send the in-memory snapshot as the body
            }
            intent.setType(if (uris.isEmpty()) "text/plain" else "application/octet-stream")
                .putExtra(Intent.EXTRA_EMAIL, arrayOf("carplaybridge@proton.me"))
                .putExtra(Intent.EXTRA_SUBJECT, subject)
                .putExtra(Intent.EXTRA_TEXT, if (uris.isEmpty()) body + "\n— log —\n" + LogBus.snapshot() else body)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            runCatching { ctx.startActivity(Intent.createChooser(intent, "Send logs")) }
                .onFailure { note = "No email app found. The logs are on the phone under Android/data/${ctx.packageName}/files/logs." }
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CardHeader(R.drawable.ic_card_info, "Logs", "Diagnostics for support")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text("Save diagnostic logs", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Switch(checked = logsOn, enabled = !forcedOn, onCheckedChange = {
                    LogBus.setEnabled(ctx, it); logsOn = LogBus.enabled
                })
            }
            if (forcedOn) TipRow("Always on in this build.")
            else TipRow("Off by default. Turn it on, reproduce the problem, then send the log below. Logs stay " +
                "on your phone until you send them, and never leave it on their own.")
            if (logsOn) {
                ActionButton("Send logs by email", R.drawable.ic_card_open) { sendLogs() }
                TipRow("Emails this session's log to support (carplaybridge@proton.me) so we can see exactly " +
                    "where it fails.")
            }
            note?.let { TipRow(it) }
        }
    }
}

/**
 * Prominent banner (A) shown at the TOP of the main screen the moment a check finds a newer release, so
 * the user sees it on open without scrolling to the Updates card. Renders nothing when up to date.
 */
@Composable
internal fun UpdateTopBanner() {
    val ctx = LocalContext.current
    if (!UpdateState.updateAvailable) return
    val r = UpdateState.latest ?: return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Banner("CarPlay Bridge ${r.versionName} is ready to install.", ok = false, title = "Update available")
            if (UpdateState.downloading) {
                LinearProgressIndicator(progress = { UpdateState.progress }, modifier = Modifier.fillMaxWidth())
                TipRow("Downloading… ${(UpdateState.progress * 100).toInt()}%")
            } else {
                ActionButton("Update to ${r.versionName}", R.drawable.ic_card_open) { UpdateState.downloadAndInstall(ctx) }
            }
            UpdateState.note?.let { TipRow(it) }
        }
    }
}

/**
 * In-app updater (the Updates card): checks the public GitHub release and installs a newer APK. Checks once
 * when shown, then on demand. State is shared with the top banner via [UpdateState]. The OS enforces the
 * signing key, so this only updates release-signed installs (a debug build on a test phone can't be updated
 * this way — the installer will refuse it).
 */
@Composable
internal fun UpdateCard() {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { if (!UpdateState.checked) UpdateState.check(ctx) }

    val r = UpdateState.latest
    val updateAvailable = UpdateState.updateAvailable
    val checking = UpdateState.checking
    val checked = UpdateState.checked

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CardHeader(R.drawable.ic_card_info, "Updates",
                "Installed ${BuildConfig.VERSION_NAME}",
                trailing = { StatusChip(
                    when {
                        checking -> "Checking…"
                        updateAvailable -> "Update"
                        checked && r != null -> "Latest"
                        else -> "—"
                    },
                    if (updateAvailable) false else if (checked && r != null) true else null) })

            if (updateAvailable && r != null) {
                Banner("Version ${r.versionName} is available.", ok = false, title = "Update available")
                if (r.notes.isNotBlank())
                    TipRow(r.notes.lineSequence().take(6).joinToString("\n").take(400))
                if (UpdateState.downloading) {
                    LinearProgressIndicator(progress = { UpdateState.progress }, modifier = Modifier.fillMaxWidth())
                    TipRow("Downloading… ${(UpdateState.progress * 100).toInt()}%")
                } else {
                    ActionButton("Download & install ${r.versionName}", R.drawable.ic_card_open) { UpdateState.downloadAndInstall(ctx) }
                    TipRow("Downloads the signed APK from GitHub and opens the installer. Android keeps your " +
                        "data and settings as long as the signing key matches.")
                }
            } else if (checked && r != null) {
                TipRow("You're on the latest version.")
                ActionButton("Check again", R.drawable.ic_card_open, primary = false, enabled = !checking) { UpdateState.check(ctx) }
            } else {
                ActionButton(if (checking) "Checking…" else "Check for updates",
                    R.drawable.ic_card_open, primary = false, enabled = !checking) { UpdateState.check(ctx) }
            }
            if (UpdateState.failed) TipRow("Couldn't reach GitHub. Check your connection and try again.")
            UpdateState.note?.let { TipRow(it) }
        }
    }
}

/**
 * The phone's Bluetooth address, which the car uses to recognise the phone. Shown as found, or typed by
 * the user ("Enter the address myself"). Phones that hide the address from apps (Honor) can't detect
 * anything, so there the field is editable from the start. The typed address is saved for next time.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BtAddressCard(enabled: Boolean) {
    val ctx = LocalContext.current
    val detected = remember { ProbeService.detectedBtMac(ctx) }
    val hidden = detected == null
    var useManual by remember { mutableStateOf(hidden || ProbeService.useManualBtMac(ctx)) }
    // Nothing typed yet on a phone that hides it: offer the address we already know for this model.
    val known = remember { if (hidden) ProbeService.overrideBtMac() else null }
    var input by remember { mutableStateOf(if (useManual) ProbeService.manualBtMac(ctx) ?: known ?: "" else detected ?: "") }
    var saved by remember { mutableStateOf(ProbeService.manualBtMac(ctx)) }
    var error by remember { mutableStateOf<String?>(null) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            CardHeader(R.drawable.ic_status_bluetooth, "Phone's Bluetooth address", "How the car recognises your phone") {
                when {
                    hidden && saved == null -> StatusChip(if (known != null) "Please check" else "Needed", false)
                    useManual -> StatusChip("Typed", true)
                    else -> StatusChip("Found", true)
                }
            }
            if (hidden && saved == null) Banner(
                if (known != null) "Your phone doesn't let apps read it. The address known for this phone model is " +
                    "filled in: check it matches your phone and tap Save."
                else "Your phone doesn't let apps read it, but the car needs it. Type it once below; it's saved for next time.",
                ok = false)

            if (!useManual) {
                // Found automatically: show it big and read-only.
                Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()) {
                    Text(detected ?: "", style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
                }
            } else {
                OutlinedTextField(
                    value = input, singleLine = true, enabled = enabled,
                    onValueChange = { input = it; error = null },
                    label = { Text("Bluetooth address") },
                    placeholder = { Text("e.g. 94:32:C1:5E:DD:07") },
                    textStyle = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
                    isError = error != null,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                val isSaved = saved != null && saved == ProbeService.normalizeMac(input)
                ActionButton(if (isSaved) "Saved" else "Save", R.drawable.ic_status_check, primary = !isSaved, enabled = enabled) {
                    if (ProbeService.saveManualBtMac(ctx, input)) {
                        saved = ProbeService.manualBtMac(ctx); input = saved ?: input
                    } else error = "That doesn't look like a Bluetooth address: it has 12 letters/digits " +
                        "(0-9, A-F), usually written in pairs like 94:32:C1:5E:DD:07."
                }
                Text("Where to find it (Bluetooth on):", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf("Settings", "About phone", "Status", "Bluetooth address").forEachIndexed { i, s ->
                        if (i > 0) Text("›", style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.align(Alignment.CenterVertically))
                        Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(8.dp)) {
                            Text(s, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                        }
                    }
                }
            }
            // Phones that hide their address have nothing to override: no checkbox, just the field.
            if (!hidden) Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = useManual, enabled = enabled, onCheckedChange = { on ->
                    useManual = on; ProbeService.setUseManualBtMac(ctx, on); error = null
                    input = if (on) saved ?: detected ?: "" else detected ?: ""
                })
                Text("Enter the address myself (only if the car doesn't recognise the phone)",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/**
 * Pairing with a car (first time, or after deleting it). Start makes the phone visible only while no
 * CarPlay car is paired (CarPairing); the button makes it visible again for another car.
 */
@Composable
internal fun PairCarCard(running: Boolean, registeredEarly: Boolean, onPair: () -> Unit) {
    val ctx = LocalContext.current
    var paired by remember { mutableStateOf(CarPairing.pairedCar(ctx) != null) }
    LaunchedEffect(running) { paired = CarPairing.pairedCar(ctx) != null }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CardHeader(R.drawable.ic_status_car, "Pairing with the car", "First time, or after deleting it in the car") {
                StatusChip(if (paired) "Paired" else "Not paired", paired)
            }
            if (running && registeredEarly) Banner("CarPlay is at the front of your phone's Bluetooth list, where the car looks.",
                ok = true, title = "Ready to pair")
            NumberedStep(1, "Press Start and tap Allow on both pop-ups (Bluetooth off, then back on and visible). " +
                "If the phone still lists the car as paired, use the button below instead.")
            NumberedStep(2, "In the car: add a new device and choose CarPlay.")
            NumberedStep(3, "On the phone: pick the car in the Bluetooth list, pair, and confirm the same code on both screens.")
            ActionButton("Make the phone visible to the car", R.drawable.ic_status_bluetooth, primary = false, onClick = onPair)
            TipRow("Only needed when pairing. Once paired, the car reconnects by itself and Start keeps the phone " +
                "hidden (Bluetooth activity slows the car's Wi-Fi).")
        }
    }
}

/**
 * "Auto-start in the car": when on, the app starts a session by itself when the paired car connects over
 * Bluetooth (one-time CompanionDeviceManager association; see [CarCompanion]/[AutoStart]). Off by default.
 * It's a best-effort, no-toggle attempt — the manual Start button always stays as the fallback.
 */
@Composable
internal fun AutoStartCard(enabled: Boolean, onEnable: () -> Unit, onDisable: () -> Unit) {
    val ctx = LocalContext.current
    var on by remember { mutableStateOf(AutoStart.enabled(ctx)) }
    // Association completes via a system dialog (off-Compose), so reflect the stored state as it changes.
    LaunchedEffect(Unit) { while (true) { val e = AutoStart.enabled(ctx); if (e != on) on = e; kotlinx.coroutines.delay(1000) } }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            CardHeader(R.drawable.ic_status_car, "Auto-start in the car", "Start by itself when your car connects") {
                Switch(checked = on, enabled = enabled && CarCompanion.supported(),
                    onCheckedChange = { want -> if (want) onEnable() else { onDisable(); on = false } })
            }
            when {
                !CarCompanion.supported() -> TipRow("Needs Android 13 or newer.")
                on -> TipRow("When your car connects over Bluetooth, the app starts a session on its own. If " +
                    "nothing appears on the car screen, just press Start — it still works the manual way.")
                else -> TipRow("One-time setup: pair and connect to your car once, then turn this on and confirm " +
                    "the car in the system dialog. The manual Start button always stays as a fallback.")
            }
        }
    }
}

/**
 * Android Auto only accepts a "car" with a Google-signed head-unit certificate. The user imports theirs here:
 * ONE PEM file with the certificate and its private key. It is stored on this phone only (the key encrypted
 * with the phone's keystore) and is not part of the app.
 */
@Composable
internal fun HeadUnitCertCard(enabled: Boolean) {
    val ctx = LocalContext.current
    // Only whether one is installed: the card shows nothing about whose certificate it is. Cheap file check
    // (no keystore decrypt) so it can be polled — the certificate may also be installed by a license token.
    fun current() = dev.hatak.carplayprobe.aa.HeadUnitStore.installed(ctx)
    var installed by remember { mutableStateOf(current()) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    // Reflect a certificate installed elsewhere (e.g. from a token on the Android Auto certificate card).
    LaunchedEffect(Unit) { while (true) { val c = current(); if (c != installed) installed = c; kotlinx.coroutines.delay(1000) } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            message = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val text = ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                        .also { require(it.size <= 256 * 1024) { "the file is too large for a PEM file" } }
                        .toString(Charsets.UTF_8)
                    val id = dev.hatak.carplayprobe.aa.HeadUnitStore.install(ctx, listOf(text))
                    LogBus.log("aa: head-unit certificate imported: ${id.describe()}")
                    null
                } catch (e: Exception) {
                    LogBus.log("aa: head-unit certificate import failed: ${e.message}")
                    "Not imported: ${e.message ?: e.toString()}"
                }
            }
            installed = current()
        }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            CardHeader(R.drawable.ic_card_key, "Head-unit certificate", "Lets Android Auto accept this app as a car") {
                StatusChip(if (installed) "Installed" else "Not installed", installed)
            }
            if (installed) Text("A head-unit certificate is installed.", style = MaterialTheme.typography.bodyMedium)
            else Text("Android Auto only works with a car that has a Google-signed head-unit certificate. Import your " +
                "head-unit file: one PEM file with the certificate and its private key.", style = MaterialTheme.typography.bodyMedium)
            message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton(if (installed) "Replace…" else "Import…", R.drawable.ic_card_open, enabled = enabled) {
                    message = null; picker.launch(arrayOf("*/*"))
                }
                if (installed) ActionButton("Remove", R.drawable.ic_status_warning, primary = false, enabled = enabled) {
                    dev.hatak.carplayprobe.aa.HeadUnitStore.remove(ctx); installed = false; message = null
                    LogBus.log("aa: head-unit certificate removed")
                }
            }
            TipRow("Stored on this phone only; the private key is encrypted with the phone's keystore.")
        }
    }
}

/**
 * Android Auto mode: up to 60 frames per second while the picture moves (scrolling, touch, animations) instead
 * of 30. Off by default: it costs the phone more work, and a car may not show the difference.
 */
@Composable
internal fun SmoothMotionCard(enabled: Boolean) {
    val ctx = LocalContext.current
    var on by remember { mutableStateOf(AndroidAutoHU.fps(ctx) >= 60) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            CardHeader(R.drawable.ic_card_speed, "Smooth motion", "Up to 60 frames per second while the screen moves") {
                Switch(checked = on, enabled = enabled, onCheckedChange = { on = it; AndroidAutoHU.setFps(ctx, if (it) 60 else 30) })
            }
            TipRow("Off: 30 frames per second, like most cars. On: more work for the phone, and your car may show " +
                "no difference." + if (!enabled) " Changes apply at the next Start." else "")
        }
    }
}

@Composable
internal fun MirrorCard(captureReady: Boolean, touchEnabled: Boolean, onEnableTouch: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CardHeader(R.drawable.ic_card_phone, "Mirror mode", "Your phone's screen on the car display")
            CheckRow(R.drawable.ic_card_cast, "Screen capture", captureReady, "On", "Asked when you press Start")
            CheckRow(R.drawable.ic_card_touch, "Car touch", touchEnabled, "On", "Off", action = "Enable", onAction = onEnableTouch)
            if (!touchEnabled) TipRow("Needed so car-screen taps reach your phone. Enable opens Android settings: switch " +
                "on \"CarPlay Bridge car touch\" (Samsung: under Installed apps) and come back.")
        }
    }
}

private const val AA_PACKAGE = "com.google.android.projection.gearhead"

/** Android Auto's own settings (its ⋮ menu has "Start head unit server"). */
private fun openAndroidAutoSettings(ctx: android.content.Context) {
    runCatching {
        ctx.startActivity(Intent().setClassName(AA_PACKAGE,
            "com.google.android.projection.gearhead.companion.settings.DefaultSettingsActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.onFailure { LogBus.log("aa: couldn't open Android Auto settings: $it") }
}

/**
 * Where the phone decides whether Android Auto may keep running in the background. The head unit server
 * asks Android to restart it if it's killed, but Honor/Huawei power management blocks that unless the
 * app is allowed in "App launch". Elsewhere: Android Auto's app info (Battery is in there).
 */
private fun openKeepAndroidAutoRunning(ctx: android.content.Context) {
    val tries = listOf(
        Intent("hihonor.intent.action.HSM_STARTUPAPP_MANAGER"),
        Intent("huawei.intent.action.HSM_STARTUPAPP_MANAGER"),
        Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$AA_PACKAGE")),
    )
    for (i in tries) {
        if (runCatching { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
    }
    LogBus.log("aa: couldn't open the background settings")
}

private val isHonorOrHuawei = android.os.Build.MANUFACTURER.lowercase().let { it.contains("honor") || it.contains("huawei") }

/** How to stop the phone closing Android Auto, worded for the phone in hand. */
private val keepRunningHint = if (isHonorOrHuawei)
    "If the helper keeps stopping, your phone is closing Android Auto. Tap \"Keep Android Auto running\", " +
        "find Android Auto, switch it to manage manually and turn on all three options."
else
    "If the helper keeps stopping, your phone is closing Android Auto. Tap \"Keep Android Auto running\", " +
        "then Battery, and choose Unrestricted."

/** Android Auto's head unit server is running; shortcuts for when the phone keeps stopping it. */
@Composable
internal fun AndroidAutoReadyCard() {
    val ctx = LocalContext.current
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Banner("Its head unit server is running.", ok = true, title = "Android Auto is ready")
            ActionButton("Android Auto settings", R.drawable.ic_card_open, primary = false) { openAndroidAutoSettings(ctx) }
            ActionButton("Keep Android Auto running", R.drawable.ic_status_power, primary = false) { openKeepAndroidAutoRunning(ctx) }
            TipRow(keepRunningHint)
        }
    }
}

/**
 * Plain-language setup for Android Auto mode. Android Auto only talks to "cars", so we switch on
 * its hidden helper ("head unit server") that lets this app act as the car. Nothing here needs root.
 */
@Composable
internal fun AndroidAutoGuide() {
    val ctx = LocalContext.current
    val openSettings = { openAndroidAutoSettings(ctx) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CardHeader(R.drawable.ic_status_car, "Get Android Auto ready", "So this app can act as the car") {
                StatusChip("Not ready", false)
            }
            Text("Android Auto normally only talks to a car. A hidden helper in its settings lets this app act as " +
                "the car, so Android Auto appears on your car's screen.", style = MaterialTheme.typography.bodyMedium)
            ActionButton("Open Android Auto settings", R.drawable.ic_card_open, onClick = openSettings)

            SectionLabel("Only once, the very first time")
            NumberedStep(1, "In Android Auto settings, scroll to the bottom and find \"Version\".")
            NumberedStep(2, "Tap \"Version\" 10 times quickly, until it says \"Developer mode enabled\". " +
                "If it asks \"Allow development settings?\", tap OK.")

            SectionLabel("After every phone restart")
            NumberedStep(3, "In Android Auto settings, tap the three dots ⋮ in the top-right corner.")
            NumberedStep(4, "Tap \"Start head unit server\". A short message \"Starting head unit server…\" appears.")
            NumberedStep(5, "Come back here and press Start, then start CarPlay in your car as usual.")

            SectionLabel("Good to know")
            TipRow("The very first time, your phone shows \"Welcome to Android Auto\". Read it and tap Continue.")
            TipRow("If the car screen says \"Waiting for Android Auto…\", the helper is off: repeat steps 3 and 4.")
            TipRow("The helper stays on until the phone restarts or Android Auto is updated.")
            TipRow(keepRunningHint)
            ActionButton("Keep Android Auto running", R.drawable.ic_status_power, primary = false) { openKeepAndroidAutoRunning(ctx) }
        }
    }
}

/**
 * Track info on the car: the song, artist and play state of whatever plays on the phone, shown by the car
 * itself (iDrive media widget, instrument cluster). Needs notification access, granted once.
 */
@Composable
internal fun NowPlayingCard(access: Boolean) {
    val ctx = LocalContext.current
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CardHeader(R.drawable.ic_status_music, "Track info on the car", "Song and artist on the car's own displays") {
                StatusChip(if (access) "On" else "Off", access)
            }
            if (!access) {
                Text("Let this app see what's playing on your phone, so the car can show it. The app only reads " +
                    "the song details, never your notifications.", style = MaterialTheme.typography.bodyMedium)
                ActionButton("Allow", R.drawable.ic_card_open) { NowPlaying.openAccessSettings(ctx) }
                TipRow("Turn on \"Track info on the car\" for CarPlay Bridge. If Android says it's a restricted " +
                    "setting: open this app's App info, tap ⋮, choose \"Allow restricted settings\", then try again.")
            } else {
                TipRow("Works with any music app. Applies from the next connection to the car.")
            }
        }
    }
}

/**
 * Calls on the car's own displays and buttons: who's calling, answer / end from the steering wheel, signal
 * and carrier. The call's sound stays on the phone. Needs the phone's call permissions, asked here.
 */
@Composable
internal fun CarCallsCard(allowed: Boolean, onChanged: () -> Unit) {
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { onChanged() }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CardHeader(R.drawable.ic_card_phone, "Calls on the car", "Caller and call buttons on the car") {
                StatusChip(if (allowed) "On" else "Off", allowed)
            }
            if (!allowed) {
                Text("Show who's calling on the car's displays, and answer or end calls with the car's buttons. " +
                    "The call's sound stays on the phone.", style = MaterialTheme.typography.bodyMedium)
                ActionButton("Allow", R.drawable.ic_card_open) { ask.launch(PhoneStatus.CALL_PERMISSIONS) }
                TipRow("Android asks for phone, call log and contacts access: used only to show the call on the car.")
            } else {
                TipRow("Also shows the phone's signal and carrier on the car. Applies from the next connection.")
            }
        }
    }
}

/**
 * The car's GPS for the phone's apps (Google Maps keeps the position in tunnels). Opt-in; Android requires
 * this app to be chosen as the "mock location app" in developer options.
 */
@Composable
internal fun CarGpsCard(enabled: Boolean, mockApp: Boolean) {
    val ctx = LocalContext.current
    var on by remember { mutableStateOf(CarLocation.enabled(ctx)) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CardHeader(R.drawable.ic_status_car, "Use the car's GPS", "A fallback for when the phone has no GPS") {
                Switch(checked = on, enabled = enabled, onCheckedChange = { on = it; CarLocation.setEnabled(ctx, it) })
            }
            if (on && !mockApp) {
                Banner("Android needs one setting first.", ok = false)
                NumberedStep(1, "Open developer options (Settings → System → Developer options).")
                NumberedStep(2, "Tap \"Select mock location app\" and choose CarPlay Bridge.")
                ActionButton("Open developer options", R.drawable.ic_card_open) { CarLocation.openDeveloperOptions(ctx) }
            } else if (on) {
                TipRow("While connected, apps get the car's position instead of the phone's. If the car stops sending " +
                    "it, the phone's own GPS takes over. Applies from the next connection.")
                TipRow("Switch it off again once the phone's GPS works: the car's position reaches the phone about a " +
                    "second late, so the map follows you less closely.")
            } else {
                TipRow("Leave this off normally: the phone's own GPS is quicker and more precise. Switch it on only " +
                    "when the phone can't get a GPS fix (a weak GPS, a phone holder that blocks the sky). The car keeps " +
                    "its position in tunnels and garages too.")
            }
        }
    }
}

/**
 * Android Auto extension: the phone's own screen in a side panel next to Android Auto (e.g. Yanosik beside
 * Google Maps). Off by default; changes apply at the next Start.
 */
@Composable
internal fun PhonePanelCard(enabled: Boolean, captureReady: Boolean, touchEnabled: Boolean, onEnableTouch: () -> Unit) {
    val ctx = LocalContext.current
    var on by remember { mutableStateOf(AaPanel.enabled(ctx)) }
    var fraction by remember { mutableFloatStateOf(AaPanel.fraction(ctx)) }
    var side by remember { mutableStateOf(AaPanel.side(ctx)) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            CardHeader(R.drawable.ic_side_panel, "Phone panel", "Your phone's screen next to Android Auto") {
                Switch(checked = on, enabled = enabled, onCheckedChange = { on = it; AaPanel.setEnabled(ctx, it) })
            }
            if (on) {
                PanelPreview(fraction, side, enabled, onDrag = { fraction = it }, onDragEnd = { AaPanel.setFraction(ctx, fraction) })
                SectionLabel("Side")
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    AaPanel.Side.entries.forEachIndexed { i, s ->
                        SegmentedButton(
                            selected = side == s, enabled = enabled,
                            onClick = { side = s; AaPanel.setSide(ctx, s) },
                            shape = SegmentedButtonDefaults.itemShape(index = i, count = AaPanel.Side.entries.size),
                        ) { Text(s.label) }
                    }
                }
                CheckRow(R.drawable.ic_card_cast, "Screen capture", captureReady, "On", "Asked when you press Start")
                CheckRow(R.drawable.ic_card_touch, "Touch in the panel", touchEnabled, "On", "Off",
                    action = "Enable", onAction = onEnableTouch)
                TipRow("Drag the border in the picture to set the size.")
                TipRow("Keep the app you want to see (e.g. Yanosik) open on the phone, with the screen on. Choose " +
                    "\"Entire screen\" when Android asks what to share." + if (!enabled) " Changes apply at the next Start." else "")
            }
        }
    }
}

/**
 * The car screen's split, drawn to scale (1280x480), with each side's share. Dragging (or tapping) moves
 * the border in whole percent.
 */
@Composable
private fun PanelPreview(fraction: Float, side: AaPanel.Side, enabled: Boolean, onDrag: (Float) -> Unit, onDragEnd: () -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    var widthPx by remember { mutableIntStateOf(1) }
    fun at(x: Float) {
        val f = (if (side == AaPanel.Side.LEFT) x / widthPx else 1f - x / widthPx)
            .coerceIn(AaPanel.MIN_FRACTION, AaPanel.MAX_FRACTION)
        onDrag(Math.round(f * 100) / 100f)
    }
    Row(
        Modifier.fillMaxWidth().aspectRatio(1280f / 480f)
            .background(MaterialTheme.colorScheme.inverseSurface, shape).padding(4.dp)
            .onSizeChanged { widthPx = it.width.coerceAtLeast(1) }
            .then(if (!enabled) Modifier else Modifier
                .pointerInput(side) { detectTapGestures { at(it.x); onDragEnd() } }
                .pointerInput(side) {
                    detectHorizontalDragGestures(onDragStart = { at(it.x) }, onDragEnd = onDragEnd) { change, _ ->
                        change.consume(); at(change.position.x)
                    }
                }),
    ) {
        val aa: @Composable RowScope.() -> Unit = {
            Box(Modifier.weight(1f - fraction).fillMaxSize()
                .background(MaterialTheme.colorScheme.surfaceVariant, shape), contentAlignment = Alignment.Center) {
                PreviewLabel("Android Auto", 100 - Math.round(fraction * 100), MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        val phone: @Composable RowScope.() -> Unit = {
            Box(Modifier.weight(fraction).fillMaxSize()
                .background(MaterialTheme.colorScheme.primaryContainer, shape), contentAlignment = Alignment.Center) {
                PreviewLabel("Phone", Math.round(fraction * 100), MaterialTheme.colorScheme.onPrimaryContainer)
            }
        }
        // The border: a grip the finger can find.
        val grip: @Composable RowScope.() -> Unit = {
            Box(Modifier.width(14.dp).fillMaxHeight(), contentAlignment = Alignment.Center) {
                Box(Modifier.width(4.dp).fillMaxHeight(0.4f).background(
                    if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, CircleShape))
            }
        }
        if (side == AaPanel.Side.LEFT) { phone(); grip(); aa() } else { aa(); grip(); phone() }
    }
}

@Composable
private fun PreviewLabel(name: String, percent: Int, color: androidx.compose.ui.graphics.Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text("$percent%", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = color)
        Text(name, style = MaterialTheme.typography.labelSmall, color = color, maxLines = 1)
    }
}
