# MicInject – play an mp3 into the microphone (rootless)

Apps that record from the mic get your audio file instead of the real mic.
Mechanism: Shizuku launches `MicService` as the adb `shell` user, which holds
MODIFY_AUDIO_ROUTING. The service registers a hidden AudioPolicy with a loopback
recorder mix matching all mic capture presets and feeds decoded audio into it.

## Everything on the phone, no PC
1. Install Shizuku (Play Store / GitHub). Enable Developer options > Wireless debugging
   (Android 11+), then in Shizuku tap "Start via Wireless debugging" and pair
   using the notification. Redo after each reboot.
2. Build the APK without a PC, either:
   - Push this folder to a GitHub repo; Actions (.github/workflows/build.yml) builds it.
     Download the `MicInject-debug-apk` artifact from the run. Or
   - Open the folder in AndroidIDE on the phone and build there.
3. Install the APK, open it: Connect -> allow Shizuku -> Enable virtual mic -> pick an mp3.

## Notes
- While enabled, ALL mic recordings (non-privileged apps) get the injected stream
  (silence when nothing is playing). Tap "Disable" to get your real mic back.
- Needs Android 10+. Hidden APIs are used via reflection, so OEM/Android differences
  can break it; the error string from "Enable" is shown in the log.
- Check shell has the permission:
  adb shell dumpsys package com.android.shell | grep MODIFY_AUDIO_ROUTING
