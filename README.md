# Call Recorder

Android app for a rooted device (targeting Android 10–12) that records call audio in the
background as a foreground service. Lets you toggle the service on/off, set the output
folder, and choose between one mixed file or two separate files (mic vs. caller).

## How call audio is captured

The app opens two `AudioRecord` streams directly from the telephony audio paths:

- `MediaRecorder.AudioSource.VOICE_UPLINK` — your mic, as sent into the call
- `MediaRecorder.AudioSource.VOICE_DOWNLINK` — the other party's audio coming out of the speaker/earpiece

In **split mode** each stream is encoded independently to its own AAC `.m4a` file
(`call_<timestamp>_mic.m4a`, `call_<timestamp>_caller.m4a`). In **single mixed mode** the two
PCM streams are summed sample-by-sample (with clipping) and encoded to one
`call_<timestamp>_mixed.m4a`. Encoding uses `MediaCodec` (AAC-LC) muxed via `MediaMuxer`.

Call boundaries are detected via `TelephonyManager` call-state callbacks (`TelephonyCallback`
on Android 12+, `PhoneStateListener` below that): recording starts on `OFFHOOK` and stops on
`IDLE`.

## Why root is required, and its limits

`VOICE_UPLINK` / `VOICE_DOWNLINK` are gated behind the signature-level permission
`android.permission.CAPTURE_AUDIO_OUTPUT`, which a normal third-party app can never hold.
The app requests it in its manifest and, from the main screen's "Check root & grant
permission" button, attempts a single-shot, non-interactive root command — the same
invocation style used by libsu and most working root helpers:

```
ProcessBuilder("su", "-c", "pm grant <package> android.permission.CAPTURE_AUDIO_OUTPUT")
```

This is tried against several candidate `su` binary locations (`su`, `/system/bin/su`,
`/system/xbin/su`, `/sbin/su`, `/su/bin/su`) in case plain `su` isn't on this app process's
`PATH`, with stdout+stderr captured together and a timeout so a hung shell doesn't block the
UI thread forever. An earlier version of this app opened an interactive `su` shell and piped
commands into its stdin — on at least one tested device that style of invocation never
actually reached the Magisk/SuperSU prompt at all, which looked like the app silently doing
nothing. The `su -c "<command>"` single-shot form is more universally supported and is what
this app now uses everywhere it shells out to root.

**Even when the root shell launches successfully, `pm grant` is still expected to fail on
essentially every stock device, root or not.** `pm grant` can only assign "runtime"
(dangerous-protection-level) permissions — `CAPTURE_AUDIO_OUTPUT` is signature-protection-level,
and `PackageManagerService` rejects grant attempts for non-runtime permissions unconditionally,
regardless of caller UID. Root gets you a shell with UID 0, but the rejection happens inside
the same framework Java code every caller goes through, so being root doesn't change the
outcome. The app surfaces `pm grant`'s exit code and raw combined stdout+stderr (usually
something like "...is not a changeable permission type") in the status text, and separately
reports if the root shell itself never launched (`launchError`) versus launched but the
command was rejected (`exitCode`/`rawOutput`) — those are different problems with different
fixes.

There is no purely software, app-side workaround for this — it's enforced by the platform.
The only ways to actually get `CAPTURE_AUDIO_OUTPUT` honored are:

1. **Privileged install (most reliable):**
   - Build the release APK (`./gradlew assembleRelease`).
   - `adb push app-release.apk /system/priv-app/CallRecorder/CallRecorder.apk`
   - Add an entry for `com.danielalonge.callrecorder` granting
     `android.permission.CAPTURE_AUDIO_OUTPUT` to
     `/system/etc/permissions/privapp-permissions-platform.xml` (path varies by ROM/vendor).
   - `chmod 644` the APK, `chcon` it to match other priv-app files if SELinux is enforcing,
     and reboot.
   - This is exactly what most existing root call-recorder apps do under the hood — there's
     no public, app-side-only API for this on Android 10+.

2. **Magisk module:** package the same priv-app placement + permission whitelist as a Magisk
   module so it survives OTA/data wipes more cleanly than a manual `/system` edit.

Even with the permission granted, **whether `VOICE_UPLINK`/`VOICE_DOWNLINK` actually produce
audio is chipset/audio-HAL dependent.** Some Qualcomm and MediaTek audio policy
configurations route these sources to silence or simply refuse to open them, regardless of
permissions. If `AudioRecord.getMinBufferSize()`/`init()` fails for these sources on your
device, this approach hits a hardware/HAL wall and would need a lower-level tap (e.g.
`tinycap` against the device's PCM mixer paths, or a vendor-specific audio loopback) — that
is necessarily specific to your exact SoC and out of scope for a generic app-layer
implementation.

## Building

Standard Android Studio project:

1. Open the `CallRecorder/` folder in Android Studio (Giraffe+ recommended).
2. Let Gradle sync (uses AGP 8.2.2, Kotlin 1.9.22 — adjust in `build.gradle.kts` /
   `settings.gradle.kts` if your Android Studio bundles a different default).
3. `Build > Make Project`, then run on/install to your rooted device, or
   `./gradlew assembleDebug` from the command line for a debug APK at
   `app/build/outputs/apk/debug/app-debug.apk`.

## Using the app

1. Launch it, flip "Recording service active" on. You'll be asked for microphone, phone-state
   (and, on Android 13+, notification) permissions.
2. Set the recording folder (defaults to `/sdcard/CallRecordings`) via the text field or the
   "Browse…" folder picker.
3. Choose "Single mixed file" or "Separate files".
4. Use "Check root & grant permission" to confirm `CAPTURE_AUDIO_OUTPUT` status before making
   a test call — if it's not granted, recordings will fail to start (check `adb logcat` for
   `AudioCaptureEngine`/`CallRecordingService` tags for the specific error surfaced in
   `AudioCaptureEngine.lastError`).
5. Make a call. Recording starts automatically on pickup and finalizes the file(s) when the
   call ends. The service also restarts itself after a reboot if it was left enabled.

## Known limitations

- No in-app playback/list of past recordings yet — files just land in the configured folder.
- The directory picker is a simple filesystem browser (no SAF), which matches a rooted
  device's full filesystem access but won't sandbox nicely on devices with scoped storage
  restrictions reinstated.
- `PhoneStateListener` is deprecated as of API 31 but still functional; the app uses the
  `TelephonyCallback` API on 31+ and falls back to `PhoneStateListener` below that.
- Multi-SIM / multi-call (call waiting, conference) state transitions are simplified to a
  single OFFHOOK/IDLE/RINGING model; a held second call won't be tracked as a separate file.
