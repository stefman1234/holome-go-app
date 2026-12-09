# HoloMe GO (Android)

A full-screen kiosk app for standard Android tablets and phones that opens
[omar.byond.asia/holomego](https://omar.byond.asia/holomego/hotel): eight demo venues, each with its
own digital-human guide (hotel, events, mall, restaurant, museum, theme park, transport, BYOND).

- Package `asia.byond.holomego`, Android 8 or later, portrait.
- Opens the menu of every demo (`https://omar.byond.asia/holomego`), where a tap opens any of them.
  **End**, or 30 seconds with nobody using it, goes back to the menu.
- **Hold the top-left corner for 3 seconds** for the menu: choose the menu (the default) or one of the eight demos, change the
  server address, save and reload, check for (or install) an update, or exit.
- Back does nothing. A page that fails to load retries every 10 seconds, and a crashed web engine
  restarts.
- Inside the page, tap the HoloMe GO wordmark five times and enter the PIN for the staff screen.

## Download

[omar.byond.asia/holomegoapk](https://omar.byond.asia/holomegoapk) always gives the latest
`HoloMeGO.apk` from this repository's releases. On a new tablet, allow installs from the browser
you downloaded it with when Android asks.

## Updates

Every push to `main` runs [.github/workflows/release.yml](.github/workflows/release.yml), which
builds a signed APK and publishes it as the latest release with a `version.json` (version, download
link, SHA-256).

The app reads
`https://github.com/stefman1234/holome-go-app/releases/latest/download/version.json` a minute
after it starts and then every ten minutes. When there is a newer build it downloads it in the
background and checks its SHA-256. Once nobody is using the kiosk (the start screen or the menu of
every demo untouched for a minute, or no touch at all for five minutes), it asks:

> **Update available** — HoloMe GO 1.x is downloaded and checked. Install it now?
> **Install now** · **Later**

- **Install now** installs it; the app closes and reopens by itself in a few seconds. The first time,
  Android may ask to allow installs from this app: switch it on, then go back. On Android 8–11
  Android also shows its own **Update** prompt.
- **Set up once per tablet:** from Android 10, an app may only reopen itself after an update if it
  may *Display over other apps*. Hold the top-left corner, tap **Allow reopening after updates**, and
  switch HoloMe GO on. (Or over USB:
  `adb shell appops set asia.byond.holomego SYSTEM_ALERT_WINDOW allow`.) The corner menu shows
  whether it's on. Without it the update still installs, but someone has to open the app again.
- **Later** asks again in two hours. The corner menu's **Install update** installs it any time.
- **Staff settings** on the kiosk page (five taps on the HOLOME GO pill, PIN) show the app's version
  with **Check and install**: it checks now and, if there is a new version, installs it straight
  away, without waiting for a quiet spell. Only the page from the app's own server can ask for it.
- If nobody answers within two minutes, the question closes and comes back in half an hour.

Versions are `1.<workflow run number>`; the version code is the run number plus one.

## Diagnostics

The app sends its log (its own steps, every page load and error, the page's console, Android's log for
the app, crashes) to `/holomegoapk/diag` on its server every few seconds, and a screenshot of its window
20 seconds after it starts and whenever asked. omar.byond.asia/holomegoapk/diag shows them, behind a
password. Each device has a short diagnostics ID, shown in the corner menu and on the status text.

When the page can't load, the app says why on screen instead of staying black. A wrong device clock
(secure sites then refuse to open) is said as such; tapping the text opens Android's date and time
settings.

A microphone check (`MicProbe.java`) runs a few seconds after each start and logs as `[mic]`: Android's
audio inputs, USB devices, sound cards, audio properties, the robot maker's apps and services, and a
short test recording from each audio source and input device (levels only). On the Amy robots the
microphone array is read by the maker's speech service (`AiuiMixedService`), not by Android; if that
service is running, `RobotMic.java` stays connected to it (`MicTapService.java` receives the audio) and
logs what arrives: every 10 seconds while audio comes in, once a minute while nothing does. It never
starts the maker's service, and no audio is kept or uploaded.

## The robot's microphone for tap-to-talk

On the robot Android refuses every recording, so the WebView's microphone fails. The app offers the
maker's audio to the page as `window.HoloMeGORobotMic` (`available()`, `start()`, `stop()`,
`status()`, and from 1.8 `preferred()`), and passes it ten times a second while the page listens.
The audio comes from the maker's speech service when it is sending, and otherwise from the app's own
recording of the mic array (`ArrayRecorder.java`): all 8 channels, the ones carrying sound averaged
into one, the level evened out. A one-channel recording of the array (what the WebView makes) is
silent. omar's `public/holomego/robot-mic.js` uses the bridge straight away when `preferred()` says
this is the robot, and elsewhere only when the page's real microphone fails, so tablets and phones
keep their own microphone.

While the maker's speech service runs, Android can't open the array and the service only passes on audio
after its wake word. From 1.10 the app then asks the service to save what it hears (the broadcast
`com.csjbot.aiui.action`, `start` true/false), reads the raw 8-channel file in `/sdcard/vtn/cae/alsaRawAudio/`
as it grows and mixes it the same way (`SavedAudioTap.java`). The page keeps its microphone open between questions,
so after a minute the saving moves to a new file at the next quiet moment (1.5 s with nobody talking; after ten
minutes regardless), the old file is read to its end and deleted, and nobody's question is cut. This needs Android's **All files
access** for HoloMe GO: the app asks after each start until it's on, and when someone taps the microphone
without it; the corner menu and the kiosk's staff screens have a button too. They also have **Force-stop the
robot's speech service**, which opens that app's Android page; with it stopped, the app records the array
itself. A restart of the robot starts the service again.

## Building

```bash
./build.sh
```

Without Gradle: aapt2 → javac → d8 → zipalign → apksigner, with JDK 17+ (Homebrew's
`openjdk@21` is picked up automatically), Android build-tools 37.0.0 and platform android-34. It
writes `dist/HoloMeGO.apk`.

The signing key must stay the same for every build, or Android refuses the update. It is not in
this repository: CI reads it from the `KEYSTORE_B64` (base64 of the keystore) and
`KEYSTORE_PASSWORD` secrets. A local build without `KEYSTORE`/`KS_PASS` uses a throwaway
`debug.keystore` beside `build.sh`, which can't update a tablet that has the released app.
