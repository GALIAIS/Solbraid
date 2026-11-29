# Android device acceptance tests

The instrumented chat tests run the production Compose screen, engine adapters, and approval response serializers on an Android device. Protocol fixtures supply Codex, Claude Code, and Antigravity events. A recording transport captures approval responses; these tests do not call model providers or execute Agent commands.

The tests check approval placement above the composer, editable drafts, the on-screen keyboard, long approval content, approval queues, allow and deny responses, plan advancement, animated active steps, static completed and paused steps, and explicit plan clearing. The Codex cases also check the mode menu, inherited plan mode, native plan review controls, and mode changes during a turn. Ordinary assistant messages remain text, including messages that describe a plan.

## Build and install

Use an isolated application ID to keep the installed application and its data intact:

```sh
bash gradlew :app:assembleDebug :app:assembleDebugAndroidTest \
  -PsolbraidDeviceAcceptance=true -PsolbraidAbis=arm64-v8a
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
```

Use `x86_64` instead for a matching device or emulator. Other build requirements are described in [building.md](building.md).

## Run

Keep the device unlocked and let the tests control its foreground application. To collect screenshots and a JSON result on the build machine, start the receiver in a separate terminal:

```sh
node tools/device-acceptance-receiver.mjs
adb reverse tcp:40461 tcp:40461
adb shell am instrument -w \
  -e class com.galiais.agent.acceptance.ChatAcceptanceTest \
  -e reportUrl http://127.0.0.1:40461 \
  com.galiais.agent.acceptance.test/com.galiais.agent.acceptance.DeviceAcceptanceRunner
```

When the receiver runs inside the phone's Linux environment, port forwarding is unnecessary. The receiver listens only on `127.0.0.1`. Without `reportUrl`, results and screenshots remain in the test application's external files directory under `device-acceptance`.

Inspect the instrumentation summary and failure files; an installed or launched test package alone is not a passing result. After testing, uninstall `com.galiais.agent.acceptance.test` and `com.galiais.agent.acceptance`.
