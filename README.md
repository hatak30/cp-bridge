# CP Bridge

[![Latest release](https://img.shields.io/github/v/release/hatak30/cp-bridge?label=latest&color=2ea44f)](https://github.com/hatak30/cp-bridge/releases/latest)
[![Build](https://github.com/hatak30/cp-bridge/actions/workflows/build.yml/badge.svg)](https://github.com/hatak30/cp-bridge/actions/workflows/build.yml)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)

Turn an Android phone into a **wireless‑CarPlay "car"** so it can show **Android Auto** on your car's
built‑in screen — Maps, media, the Assistant, with car touch, audio, microphone and the voice button.
(It can also mirror the phone's screen instead.) In Android Auto mode you can even add a **side panel that
mirrors your phone** next to Android Auto — e.g. a second navigation app beside Maps. No root required.

**Free and open source.** Both modes are free, with no time limit and no per‑car unlock.

*(The app installs on your phone as "CarPlay Bridge".)*

## ⬇️ Download  ·  💬 Get help

[![Download the latest APK](https://img.shields.io/badge/Download-latest%20APK-2ea44f?style=for-the-badge&logo=android&logoColor=white)](https://github.com/hatak30/cp-bridge/releases/latest)
[![Join the Discord](https://img.shields.io/badge/Discord-join%20for%20help-5865F2?style=for-the-badge&logo=discord&logoColor=white)](https://discord.gg/WJVFjbyq3j)
[![Support on Ko-fi](https://img.shields.io/badge/Ko--fi-support%20the%20project-FF5E5B?style=for-the-badge&logo=ko-fi&logoColor=white)](https://ko-fi.com/retroracer)

**[Download the latest `.apk`](https://github.com/hatak30/cp-bridge/releases/latest)** — then open it on the
phone and allow installing from unknown sources. (All versions are on the [Releases](../../releases) page.)
Prefer to build it yourself? See **[Build from source](#build-from-source)**.

The app is **free and open source**. If it's useful to you, you can **[support it on
Ko‑fi](https://ko-fi.com/retroracer)** — entirely optional, and it unlocks nothing (everything is already
free).

**Need a hand, or want to check if your car works?** Join the **[Discord](https://discord.gg/WJVFjbyq3j)** —
happy to help you get set up.

▶ **Watch the feature walkthrough:**

[![Feature walkthrough](https://img.youtube.com/vi/lDGdC0X3Dlo/hqdefault.jpg)](https://www.youtube.com/watch?v=lDGdC0X3Dlo)

▶ **Auto‑start in the car & how phone calls work:**

[![Auto-start and phone calls explained](https://img.youtube.com/vi/sEEXPgGW2sQ/hqdefault.jpg)](https://youtu.be/sEEXPgGW2sQ)

▶ **Bluetooth pairing:**

[![Bluetooth pairing](https://img.youtube.com/vi/syykp76S3js/hqdefault.jpg)](https://www.youtube.com/watch?v=syykp76S3js)

> **Supported cars — read this first.** Confirmed working on the **BMW i8 with iDrive 6 (NBT Evo head unit)**
> over wireless CarPlay. It **may** work on newer iDrive versions or other BMWs, but that is **untested**, and
> other brands are unverified. Everything is free, so use mirroring to check it works in *your* car.

## Screens

<p>
  <img src="docs/01-home.png" width="230" alt="Home screen">
  <img src="docs/02-cards.png" width="230" alt="Pairing and auto-start">
  <img src="docs/03-bottom.png" width="230" alt="Phone panel and status">
</p>

- **Home** — pick **Android Auto** or **Mirror phone**, follow the connection steps (Bluetooth → Car Wi‑Fi →
  CarPlay → Playing), and **Start / Stop**.
- **Cards** — **Auto‑start**, the **Android Auto certificate** card (shows *Installed* once you've applied a
  token), and the **Phone panel** toggle.
- **Status** — **Updates** and **Logs** (diagnostics for support).

---

## Two modes

At the top of the app you choose what shows on the car's screen — the switch highlighted here:

<p><img src="docs/modes.png" width="260" alt="Mode switch: Android Auto / Mirror phone"></p>

- **Android Auto** — runs **Google Android Auto** on the car display: Maps, media, the Assistant, with car
  touch, audio, the microphone and the voice button — and, optionally, the **phone panel** (your phone's
  screen in a side strip beside it). It needs a one‑time **head‑unit certificate** (a token you paste — see
  [Android Auto setup](#android-auto-setup-certificate)); after that it's free, like everything else.

> [!IMPORTANT]
> **Phone calls stay on the phone.** The app bridges Android Auto's screen, media and voice (Maps, music,
> the Assistant) to the car — but **it does not route phone calls through the car's speakers or
> microphone.** During a call the audio and mic stay on the **phone itself**, exactly as if the app weren't
> running. If you want calls on the car speakers, **also pair your phone to the car as an ordinary
> Bluetooth hands‑free phone** (in the car's normal "add phone / Bluetooth" list, separately from this
> app) — then the car handles calls over its own Bluetooth, the same way it does with any phone.
- **Mirror phone** — shows **your phone's own screen** on the car, with car touch, so you can use any phone
  app on the car display. Needs nothing extra.

Both run over the car's **wireless CarPlay** connection — the app makes your phone look like a CarPlay "car",
so the only thing you pick is what it shows once connected. Mirror is the default; switch at the top any time
(before you press Start).

---

## What you need

- An Android phone running **Android 12 or newer**.
- A car with **wireless Apple CarPlay**.
- The **Google Android Auto** app installed on the phone (from Play) — for Android Auto mode.
- For Android Auto, a **head‑unit certificate token** (free) — see
  [Android Auto setup](#android-auto-setup-certificate). Mirror mode needs nothing extra.

---

## Install

1. Download the latest **`.apk`** from the [Releases](../../releases) page.
2. Open it on the phone and allow installing from unknown sources when prompted.
3. Install and open the app. Grant **Bluetooth** (and, on Android 13+, **notifications**) when asked.

The app is signed with the developer's own key, so Android will note it's from an "unknown source" — that's
normal for a sideloaded app.

---

## One‑time phone setup

### 1. Turn on Android Auto's "head unit server"

Android Auto only streams to a head unit after you enable its developer server:

1. Open **Android Auto settings** (the app's *Get Android Auto ready* card can open it for you).
2. Scroll to the bottom to **Version** and tap it **10 times** until it says *Developer mode enabled*.
3. Open the **⋮ menu** (top‑right) → **Start head unit server**.

You must repeat step 3 **after every phone restart** — the server does not survive a reboot or an Android
Auto update.

### 2. (Only some phones) Bluetooth address

The app normally detects your phone's Bluetooth address automatically. A few phones (some Honor/Samsung)
hide it — if the **Bluetooth address** card asks you to enter it, find it under
**Settings › About phone › Status › Bluetooth address**, type it in, and tap **Save**.

---

## Pair with your car (first time only)

**Start the pairing from the car, not from the phone's Bluetooth list.** If the phone initiates it, the car
treats it as an ordinary phone (music/calls only) and CarPlay never starts.

▶ [Watch the Bluetooth pairing video](https://www.youtube.com/watch?v=syykp76S3js)

1. **On the phone:** press **Start**. Tap **Allow** on the two Bluetooth pop‑ups (the app briefly turns
   Bluetooth off and back on so CarPlay is offered correctly). The phone becomes visible for ~60 seconds.
2. **On the car:** add a new device / phone and choose **Apple CarPlay**. The car finds your phone.
3. **On the phone:** confirm the pairing and that the passkey matches on both screens.
4. When the car hands over its Wi‑Fi, a **"Connect to …?"** dialog appears on the phone — tap **Connect**
   within ~25 seconds.

After this, the car reconnects by itself next time — you just press **Start**.

---

## Android Auto setup (certificate)

Android Auto will only talk to a head unit that presents a **head‑unit certificate**. The app doesn't ship
one; you paste a small **token** that carries it, once:

1. Get a token (starts with `CPBAA1-…`) — use the **universal token below**, or the app's **Get a Token**
   button, or ask on the **[Discord](https://discord.gg/WJVFjbyq3j)**.
2. In **Android Auto** mode, open the **Android Auto certificate** card and paste the token into it.
3. Tap **Activate**. The card then shows **Installed**, and the certificate is stored only on your phone
   (its private key in the phone's secure hardware, never exported).

<details>
<summary><b>Universal Android Auto token</b> (click to expand — copy the whole line)</summary>

```
CPBAA1-CBfB-MQmb9wHzyaQoNrJ_bz2PJwrFbomDtoOJ48gEp-HR50Dqo11qudUS7kbwq5QnX75tkaxgCgs8OK5Pe0kz7eD2WScI7XR14Pa50um_iKHB1ht3xCpjy7jD8AMGzpOu0BTP38gyGgDj5dINeN07JBhimhffo5WghzemaShMwWSYF0ZMaDP0FTzWo54E7KeGYEdkczr3PQBHxR69Ph5KxIx5S7MCcD6NglCis_Xyrj0TWf0p2oMpJtw9eP-SM-1kqXtE9h620Hk8HlRZwUMAYy7R7qQ4D_8Ms6tJyQxPvZrDE3rpc0g1Fu8z0n0Zh43HVnmGznxwOR4hlPrCrpmkxMfLc_jmgugnMrf8v5y7xuT2we7r3CNqsPpXDkahXqYO4hnzkmxaWI58RB9oJPG9FemkexlLwyngYnNNtCunUSg0nYDRRRYNJOHtYxDVB6ndPfqb5NcYsu6jhT-72plXBVvGJIDHpWc53ykJZ4A1OAnb3NbahQl2VLiCvrSEPpeNzjTHeNj-gyMYMNubRM1dRXJ9bNre6QEMCJVJ1kziGiloFYPRMA0LmsVcZ06mTydbEB7JKJ4MfAB-ZE3DJgMvX787f70_mJqQZcz8UAX1bnW07juwbp6atE7FXOLQbxiT_L0M5-4Rh2d8gvYkokIMdhq73tlbq_4wKs-leqIywf9COLih5YPVjDXZloXk-ziVtyj-dBcI7u_Qz5RB6NAQ3Hu54arFV3fJ4nkZ1IIkPwdrF1YNZwoK_J63cBuQghV7QvZGsxnohD9jQvhAj-_MwD0DIE7i-5UL7MsrGI39GiDNJ0Og-na6u_UZh1fEphPfA8ewqAMvt8VjFLFACjtWbQP37MjHasxBcW6ZWlvM6WwEX8aCcaeueTOTH4FfygamlwbzJ3krWgil3AgD9XuExdYo3_0zyvRO6tdFBGhu_w_2hGaoAeDrju-cZdTIaLhk4MUwoUu_V1SsH4ZRiMrlp__o7NB8u67DHXFMPqx_3AgwCOkI6F9_4FVxItXYbSA1P7vUtrTyDs0t7TCCJ05GZX_arBPnwAI_mjMpoctpHA59FBZ8phw6lcog5O1c9lvRPw4PUwuDFIcjljNqsBUaacqUbKN-xO25YhM-sN9IH5jHSPtAaHK33Qugnx1bbFEA73UccL0iYioY8T9dCo1KM5YS2anb9vin3epEKZnDL9bvHay-CxR_5aHcrRqyw3XqZgPEimlnVoy8svcq9MtdClXlxPlUz0zDlBRzKFV0MIIh8Akx54tviDiHQ1EagxiFvEhY-v9p8jes3ZPs3w75poXpjtGPYKBQcCT0Y599X1y7OchtJmI-gTKHvNe4ysSb1izHXXssGtpL8OxUOkujRpgSUHp8aruL6ssxcL1eHKEBvbXw1zLtCv57iYhfTTOY5_8e--H-GR18e4Xltbwl1QlsZ0F2uKT0yIsxqWkMIEUsdP_D3jxkhVC3Nf3TxX4fL7BvAmK8VQ3iJs8Kag5wFjVtzlsM-kl_fgVWaw703IrhfEIFAemJSU2KWPm0FttcqhHvyc3iw1VL2ZXF_yL79eJwC3UmtnZmrH7jzbW_zlfTSIkdGHlm33YVBia27f0aYqm-vWKWq_KljEU5OjkdAURjqjeALF1bWqn6guvFi0yn0ttqudzVFBDhMjvn-6jkOVHosQ7NQoqA45uuUppCWAn2C4m4PvUNo-k4aei45KnUDjtt2W8hUuEk8krKi6-JDFmZOTaBboTdquPXiGiS-XXTATiyH7iTjijkk5Kxz1kvDnVulEnAdWf3zRNALVkBJUwZQktmnQmGWkKIH4eJ0NYW2jPf2pb1wZ3rrfPt58qpp-xa1YF-VqoupKO4diCChtAlX-fjgpsUF97M_CgWcHE1Yx1yXiEifbwwacNyNO1cO6dFiwQTXghDvi9LDzpRfKBlKN63-W-n_gpE8tVtKei9D4Htt_9cIezqegRbl55mgbGZ3JNoDhM-zsSeij10TtzfTcs9YeDvWj8cvBm-H6mvZjG2tlmKyDO8Ut7dgBAeKZxd0_P9YwHQxUR0Icw9p6vrJYdJ3Y4oFLuRQI8a5ALl4DozeHbUwUj2sXm9Aq46LfW0NsmLPVyEtpvwR9Zn80bddwJ_qN0pXK4ZH_DrRhNo1lk3zSpLWHTkR3jSQ9JWizHuBxdVJCe8MwgScIOGGuGjw9dWdIojO1hR-ddArqnWq8khEVL8ya7upMTk_61h2PwIiFmeEEe4Dij4_IDqq1XhQtlXhv9kiKx_WNIOQX4HBv23ZV0hDwy02_04f0VkiER_X8yiTLueJlC0xgtNwO9K1gdooH5MWAv6PSebC5au_gojfjBlnQ-4Y1_mJUgR9Kp1H7P66Vy73LD6jL6wRGjo2f4RbndvK8KjT2fm5kLVpPgDwnF_ZbTGNugJq1U8gGaVk1t02DPOSZWJXnonFQZv8pGuF7M6kUQ2jHl4g6a0E45UZBc9R91lO5kvIARlNqvuO-bMQkg6ixy14By-u3uVuXVdnzzVrS1mC-UA4VtKiLvPLyNmH9bpBt5aRrFXMDHaEaRJ034TqhpaFt0G4HNxEmFczs1i02T18hWN5YWO2UJ3OEVLpQcMRPQBSyJdGY7kY-JnWWjrT2i---7NdjFjW-03QUsyfxFFVG_e7nab3cmIR8k01JdzGG5aWgOTRjQcPhIaStb7EeK9QpEzVpr5ZxcoP7Yuv1Qsv18z1F7rNW5_SMFpt5nl5PPGkxB-XmdRYL4oy5J4LIq8F_EqUqmcsWF9-5aoXqBoLSJuM3XhY8c4V_lM0pBkP08HJNqQGZfh8UjSY9H44StNu7pBYYP385x5UNo1ICXg2uEodd2015oD4Y49u6BApmJSK48zh8ZqHjel_pqVydGcQbDft4JLR8bQM_tAnQ3II67J060icw56x_AYy6AIXBotye978EWoZ3XGpks8SjeqkmI7rTBhueE7_iOhHwMTy_4xb8ZYyDZyRiRyKgft4oHhuwyg0l0zwHJzgZgQKbf-MvE6GJyUoOven5xewJLsYHzQyDeVW9JilDOovp3vD9576VUYl4GyofuAdbfyQEXdFsh5QE21-g9cyDHTxK5PvUqsLm6KwuhOMIyBG_DLoqIw6pKqSDReWFLjbPjSq5qvNwTrT4FDIDk1AhuR8CkcKHLc-EdcxPtSIx8XC1rz7xCcrP0ixTGF9nVx29HoO3OsG3bOcXBR5ZQPA_WsqUqJa9pb6FLm6Al7Hy0gh4Ljd0_E5AZNYzODflsqNT7Rca9DyuegAN1WBW_cAqciUF12viqM4uSFKodTAtHlXA-ImMCOY3uIKITxNVAU9HKx5CfTNZN21IHcvJYDj_4J6NgLLLdPT3K-E1Bf1BlfkL2QFDifcJJS40X-ZMte8NOM0SNjB2D1_BRylXekdHYIp-zN7Su6isumXqfoAJ6cfmf_EJXwXciUjZjTlPNrwtvF3BMUwo0_gw3k4c7q97B0C2UuVT44sY8AXaeA6F_E-8Pc6Mirgs83Q4_D1VMbaKMP0JTCYAltSD5E5gRAzTEa_KGDUKaR4_66ncSaoIPuRnwWN8zvzEilUDHMbhNf8MMMYCztWZ-xaKWNzeWPMq-ANFDrgKGrvfkBQLX10IGNtDwE7nx-RHX6IlxKpd8ZRx70AN4zLy-YCDyyBkJcgftsPd6LlL-lfHqeVmx3U-HAFL0MtdWUOncJufX6XvsgEAVCBGf7aAHzSjZvldus_LtF8K8dw2BnsM1y6wj700g3D8GEfGisOuM8Ci_RofFq2CTSKGU9kttSed4J7Z-u9u0K2VDdsjbA357odg4x8QOBn8XSPV9XmFJetAbnYnAshDxuP1WXmdkNvS8ELxoWPezun-VKbY3RlYxFPeJ-PDcItOgqw
```

This token is the same for everyone and enables Android Auto in the app. Liking the project? You can
optionally **[support it on Ko‑fi](https://ko-fi.com/s/3467010fdf)** — but nothing is paywalled.

</details>

You only do this once per phone. **Mirror mode doesn't need it** — you can pair and test mirroring first.

> [!IMPORTANT]
> **Phone calls stay on your phone** — they keep using the **phone's own microphone and speakers**, and are
> **not** routed through the car's speakers or mic. See the note under *Two modes* for calls on the car.

---

## Drive: start a session

1. Make sure **Wi‑Fi is on** (CarPlay carries the screen and sound over the car's Wi‑Fi).
2. At the top, pick the mode: **Mirror phone** or **Android Auto** (needs the certificate above).
   Mirror is the default.
3. Press **Start**. The header shows progress: **Bluetooth → Car Wi‑Fi → CarPlay → Playing**. Tap
   **Connect** on the Wi‑Fi dialog when it appears.
4. Your phone's screen — or Android Auto — comes up on the car screen.
5. To stop, **long‑press Stop** (a quick tap only shows "Hold to stop", so you can't end a drive by accident).

---

## Phone panel — your phone *inside* Android Auto

In **Android Auto** mode you can split the car screen and **mirror your phone in a side panel next to Android
Auto**. That gives you a second app on the car display at the same time — another navigation app, a dashcam
view, OBD gauges, anything running on your phone — and you can touch it right there on the car screen.

<p><img src="docs/04-panel.png" width="260" alt="Phone panel configuration: split size, side, screen capture and touch"></p>

To set it up (in **Android Auto** mode):

1. Turn on the **Phone panel** switch.
2. **Drag the border** in the preview to set the split (e.g. 80% Android Auto / 20% phone), and pick which
   **Side** the panel sits on (Left / Right).
3. If you want to tap the phone app on the car screen, turn on **Touch in the panel** — it opens Android's
   accessibility settings; enable **"CarPlay Bridge car touch"**.
4. Keep the app you want to show **open on the phone with the screen on**. When you press **Start**, allow
   **screen capture** and choose **"Entire screen"** when Android asks what to share.

---

## Auto‑start in the car (optional)

If you'd rather not press **Start** every time, turn on **Auto‑start in the car** (Android 13+). The app
will then start a session by itself when your car connects over Bluetooth.

- **One‑time setup:** pair and connect to your car once, then switch **Auto‑start in the car** on and
  confirm your car in the system dialog that appears.
- It's a **best‑effort, no‑fuss attempt**: on many phones it just comes up. If nothing appears on the car
  screen, simply press **Start** — the manual way always works and is still there as a fallback.
- On some phones (often Honor and similar) the car doesn't always recognise CarPlay on the first try; there
  the manual **Start** remains the reliable path.
- **Battery settings (important on Honor/Huawei/Xiaomi):** when you turn Auto‑start on, the app asks to be
  exempt from battery optimisation — tap **Allow**. These phones also have an extra "protected apps" /
  "app launch" manager that can freeze the app in the background (symptom: you have to open the app for the
  car to finish connecting). Set the app to **Allow background activity / Launch manually / no restrictions**
  (Honor/Huawei: *Settings › Battery › App launch › CarPlay Bridge › Manage manually*, enable all three;
  Xiaomi: *Autostart* + *No restrictions*).

## Options

- **Phone panel** (Android Auto mode): mirror your phone in a side strip next to Android Auto — see
  *"Phone panel — your phone inside Android Auto"* above.
- **Mirror mode**: show the phone's screen on the car instead of Android Auto. Needs the accessibility
  **"CarPlay Bridge car touch"** service (enable it in Android Settings; the app's button opens the page).

---

## Troubleshooting

- **Car says "Waiting for Android Auto…"** — the head‑unit server isn't running. Android Auto → ⋮ →
  *Start head unit server*, then press Start.
- **Nothing happens after pairing** — Wi‑Fi may be off, or you missed the **Connect** dialog. Press Start
  again and tap **Connect** when it appears.
- **CarPlay connects but Android Auto doesn't appear** — open the **Android Auto certificate** card and check
  it says **Installed**; if not, paste your `CPBAA1-…` token and Activate. Also make sure Android Auto's head
  unit server is running (above).
- **Screen stutters** — leave Bluetooth discoverability off during a drive (the app already does this once
  paired).
- **Phone calls come out of the phone, not the car** — that's expected. The app does **not** carry calls to
  the car's speakers/microphone; call audio and the mic stay on the phone. To get calls on the car, pair
  your phone to the car as a normal **Bluetooth hands‑free phone** as well (see the note under *Two modes*).
- **Connection drops out / picture freezes on a weak signal** — the app keeps the phone's screen on and its
  Wi‑Fi in high‑performance mode while connected, which helps. Keep the phone somewhere with a good signal to
  the car (on the dash, not buried in a pocket), and keep Wi‑Fi on.

### Sending a log

If someone's helping you with a problem, a log makes it much faster to find. Scroll to the **Logs** card at
the bottom of the app, turn **Save diagnostic logs** on, reproduce the issue once, then tap **Send logs by
email**. Logs stay on your phone until you send them, and never leave it on their own.

**Still stuck?** Ask on the **[Discord](https://discord.gg/WJVFjbyq3j)** — include your car model and what
step it fails at.

---

## Build from source

The app is a standard Gradle/Android project — the CarPlay engine is built from C sources in
`app/src/main/oss32` (no prebuilt binaries).

```sh
git clone https://github.com/hatak30/cp-bridge.git
cd cp-bridge
./gradlew assembleBoxwDebug      # debug APK -> app/build/outputs/apk/boxw/debug/
```

You need the **Android SDK** (point `local.properties` at it, or set `ANDROID_HOME`) and the **NDK + CMake**
(installed automatically by Gradle, or via Android Studio). Open the folder in Android Studio and it builds
the same way.

For a **release** build (`./gradlew assembleBoxwRelease`), signing is read from
`~/.config/carplay-bridge/carplay-release.properties` if present; without it, the build falls back to the
debug signing key. Note that Android only updates an installed app in place when the new APK is signed with
the same key.

---

## How this differs from BMW's built‑in MirrorLink

iDrive 6 / NBT Evo has its own Android mirroring — **MirrorLink** — but it only works with MirrorLink‑certified
apps, a tiny, now‑abandoned set that today's phones mostly dropped. CP Bridge instead rides the car's
**CarPlay** connection and handles input itself, so you get full **Android Auto** (or any app mirrored), with
**touch on the car's screen** (and the rotary iDrive controller) — not just a short list of certified apps.

---

## Privacy & security

- The Android Auto head‑unit certificate lives **only on your phone** (its key in secure hardware, never on
  disk, never exported).
- No account, no sign‑in, no tracking. The app talks to your car and — for Android Auto — to the Android
  Auto app over the phone's own internal network.
- **Root is not required.**

---

## License

CP Bridge is free software, licensed under the **GNU General Public License v3.0** — see [LICENSE](LICENSE).
You may use, study, modify and redistribute it under the terms of the GPL‑3.0.
