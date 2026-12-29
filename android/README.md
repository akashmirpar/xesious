# xesious live for Android

A small app that keeps a `/live` call going with the phone locked or another app in
front, listens for "Hey Lucy" on the phone itself, hears what you say on the phone too
(only the words go to the server), and pauses your music while you ask and while the
answer plays.

Only for 64-bit ARM phones (arm64), Android 11 or later.

## How it is put together

The app owns the hardware; the `/live` page keeps the conversation.

| Part | Where |
|---|---|
| Microphone, wake word, other apps' music, staying alive when locked, notification | This app (Kotlin) |
| The server connection, the screen, topics, playing the answer | The `/live` page, loaded from the server in a WebView |

The page notices it is inside the app (`window.XesiousNative`) and hands the mic and the
wake word to it. In a browser nothing changes. Those page changes are in
`live/index.html` on the same branch and reach the phone with a normal server deploy.

| File | Job |
|---|---|
| `CallService.kt` | Foreground service: holds the page, the mic, the wake word, the music state; the notification and its buttons |
| `MainActivity.kt` | Shows the page; the setup screen (link, settings, battery); permissions; shared and tapped links |
| `AudioEngine.kt` | Reads the mic: 16 kHz mono 16-bit, 100 ms pieces, the same as the page makes in a browser |
| `WakeWord.kt` | Vosk listening only for the wake phrases, with the page's rule (sure of "hey" to 0.9) |
| `MusicControl.kt` | Pauses other apps' music (temporary audio focus) and lets it play again; optional pause/play keys |
| `PhoneAsr.kt` | Hears the call on the phone, with tinyasr (`../live/tinyasr/src/phone.rs`), on a thread of its own |
| `AsrFiles.kt` | Copies its model out of the APK, once for each version |
| `Bridge.kt` | The channel to the page, given to the call's own address only |
| `ModelStore.kt` | Fetches the wake-word model once from the server's `/kws/` and unpacks it |
| `Prefs.kt` | The link and the settings |

## Hearing on the phone

Settings → **Hears with** → "This phone" (the default when the app was built with it),
"The server (tinyasr)", or "Soniox". It is picked as a call starts, for the whole call.

On this phone, the page gives the mic's audio to `PhoneAsr` and to nothing else, and
passes its words on to the server, which treats them as any engine's: the wake words,
the pauses and the sending are the same. The audio is not sent, and so not recorded for
debugging. English only for now (the first of the server's `LIVE_TINYASR_LANGUAGES`), and
every voice is you. If it can't start, the page says why; the audio is not sent elsewhere
instead.

How fast it is on a given phone is in the call's trace, every 30 s of speech: `app:
hearing on the phone: 30 s heard with … ms of work (…% of the time), slowest piece … ms`.

## What happens with the music

| Moment | Music |
|---|---|
| "Hey Lucy" heard by the phone | Paused |
| Your request has gone to Claude | Plays again (setting: "Let the music play while it works") |
| The answer starts to play | Paused |
| The answer has finished (1.5 s of quiet) | Plays again |
| Woken, and nothing asked | Plays again |
| Called by name in Assistant mode with the mic on | Paused, then as above |

Only music playing on this phone can be paused (its speaker, earbuds, or Bluetooth to a
car or speaker). A TV or a separate speaker can't.

## Before the first build

1. **The server** should have the branch's `live/index.html` deployed, and the wake-word
   files set up (`live/kws-setup.sh`, already done on the current server). With an older
   page the app still works, as a browser would: the page takes the mic itself, and there
   is no wake word on the phone and no music control. The notification says so.
2. **Optional: open `/live` links in the app when tapped.** Put the address your links
   use in `~/.gradle/gradle.properties` on the build machine (not in this repository,
   which is public):

   ```
   xesious.liveHost=live.example.com
   ```

   Then, after installing, Android Settings → Apps → xesious live → Open by default →
   add the link. Without this, share the link to the app or paste it.

## Building

**The hearing first** (Linux, once, and again when `live/tinyasr` changes): run
`../live/tinyasr/setup.sh`, then `./asr-setup.sh`. It needs Rust and an Android NDK, and
puts the library and the English + Farsi model into `app/asr` (~32 MB more in the APK).
Without it the app builds and works as before, and the server hears the call.
tinyasr is GPL-3.0-or-later, so an app built with it is too: whoever you give the APK to
may have its source, which is this repository and tinyasr's.

**Android Studio:** File → Open → this `android/` folder, connect the phone, press **Run**.

**Without Android Studio**, on Linux with Podman (already on Fedora), from this folder:

```
podman run --rm -v "$PWD":/project:Z -w /project ghcr.io/cirruslabs/android-sdk:35 ./gradlew assembleDebug
```

or with an Android SDK and JDK 17 installed: `./gradlew assembleDebug`. The APK is
`app/build/outputs/apk/debug/app-debug.apk`; copy it to the phone and open it.

An update installs over an earlier version only if both were signed with the same key.
A debug build is signed with the build machine's own debug key, so switching machines
means uninstalling the app first.

Versions: Android Gradle Plugin 8.7.3, Gradle 8.9, Kotlin 2.0.21, compile and target
SDK 35, minimum Android 11. Libraries: `androidx.webkit`, `androidx.core`,
`vosk-android` 0.3.47 with `jna` 5.13.0. If Vosk doesn't resolve, use the newest
`com.alphacephei:vosk-android` on Maven Central.

Likely first-build fixes: a renamed constant in a newer `androidx` version, or the
Kotlin `compilerOptions` block (older plugins want
`kotlinOptions { jvmTarget = "17" }` inside `android {}` instead).

## First run on the phone

1. Open the app. Allow the microphone and notifications.
2. **Set battery to Unrestricted** (button on the setup screen). On Samsung also check
   Settings → Battery → Background usage limits: the app must not be in "Sleeping apps"
   or "Deep sleeping apps".
3. Send `/live` in Telegram, then share the link to the app (or paste it, then Start).
   Open the link **only in the app**: a link belongs to the first device that opens it.
4. Pick Interactive or Assistant. The first time, the phone downloads the wake-word model
   (about 40 MB; use Wi-Fi). The notification shows the progress.

`./gradlew testDebugUnitTest` checks `PhoneAsr`. With `ASR_TEST_LIB` (the folder of
`libxesious_asr.so` built for the computer: `cargo build --profile phone --lib` in
`live/tinyasr`), `ASR_TEST_MODELS`, `ASR_TEST_WAV` and `ASR_TEST_WORD` set, it hears a
recording with the real one.

## What to test, in order

Each step tells something that can't be known without the phone. The app writes its own
log into the call's trace on the server (lines starting `app:`), so problems can be read
there afterwards.

1. **Wake word with music.** Phone unlocked, app open, Spotify or YouTube Music playing.
   Turn the mic off. Say "Hey Lucy". The music should pause and the mic come on. Say
   nothing: after about 10 s the mic goes off and the music plays again.
2. **A full request.** Say "Hey Lucy, what time is it?". The music pauses, plays while it
   thinks, pauses for the answer, then plays again.
3. **Locked.** Same, with the screen locked and the phone in your pocket, for 30
   minutes. Note any dropped call and the battery use in Settings → Battery.
4. **Bluetooth.** Earbuds or a car: does the music keep its quality while it waits for the
   wake word, and is it paused and resumed properly?
5. **The loudspeaker.** Without headphones, with the mic on, does the answer get heard as
   you talking? If so, try Settings → Microphone → "Echo-cancelling mic always".

## Known limits and open questions

- The page's own sound with the screen off: expected to keep playing (the app runs a
  media-playback service), but not yet seen on a phone.
- If Android ends the page's process, the app reloads the page and the call starts again
  by itself, with the mic off. If Android ends the whole app, the notification goes, and
  the app must be opened again: Android doesn't let a mic be started from the background.
- The 2 seconds before "Hey Lucy" still contain music; only the part from 0.3 s before
  "hey" is sent, by the wake-word model's timing.
- The wake word is the English phrase only ("Hey Lucy", "Hey Lucie"), as in a browser.
- Not covered: iPhone, the Play Store, signing for release.
