# Android device acceptance tests

The instrumented chat tests run the production Compose screen, engine adapters, and approval response serializers on an Android device. Protocol fixtures supply Codex, Claude Code, and Antigravity events. A recording transport captures approval responses; these tests do not call model providers or execute Agent commands.

The tests check the initially collapsed progress entry, manual expansion and collapse across updates, approval and active execution step placement above the composer, editable drafts, the on-screen keyboard, long approval content, approval queues, allow and deny responses, step advancement, and animated active steps. Completed or stopped execution steps become a collapsible output in their conversation turn and leave the composer area. The tests check that these outputs remain static and that the next turn does not inherit the previous dock. Unit tests cover local snapshot persistence and history restoration. The Codex cases check the mode menu, inherited plan mode, native plan review controls, and mode changes during a turn. Ordinary assistant messages remain text, including messages that describe a plan.

Image acceptance tests use physical taps on the production chat screen for each Agent. They check absolute and relative file paths, file URIs, encoded filenames, Base64 images, remote images served on localhost, user attachments, compact Markdown image links, double-tap zoom, closing and back navigation, and retry after a missing file becomes available. These cases use generated image files and do not require an external image service.

Activity acceptance tests check that commands, file reads, searches, edits and image tools are directly accessible in execution order, with independent expandable details and visible command failures. They also check that an output update preserves the expanded row and that a trace containing 250 commands only composes visible rows while allowing access to the last command.

Activity status tests check changing reasoning summaries, current tool labels, text animation, approval pauses, and static completed or interrupted turns for all three Agents. The scroll control is checked for animated dots during a running turn, an arrow after completion, and working navigation in both states. Animation checks compare rendered frames with a controlled Compose clock.

Reasoning effort tests use the Codex model catalog through a recording transport to check custom-provider capabilities, selection and persistence of `max` and `ultra`, preserved drafts, and the effort sent in a turn request. Model picker cases cover a long catalog, the visible current model, expandable advanced parameters, and a failed catalog refresh that preserves previously loaded capabilities.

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
  -e class com.galiais.agent.acceptance.ChatAcceptanceTest,com.galiais.agent.acceptance.ChatImageAcceptanceTest,com.galiais.agent.acceptance.ActivityRowsAcceptanceTest,com.galiais.agent.acceptance.ActivityStatusAcceptanceTest,com.galiais.agent.acceptance.ReasoningEffortAcceptanceTest \
  -e reportUrl http://127.0.0.1:40461 \
  com.galiais.agent.acceptance.test/com.galiais.agent.acceptance.DeviceAcceptanceRunner
```

When the receiver runs inside the phone's Linux environment, port forwarding is unnecessary. The receiver listens only on `127.0.0.1`. Without `reportUrl`, results and screenshots remain in the test application's external files directory under `device-acceptance`.

Inspect the instrumentation summary and failure files; an installed or launched test package alone is not a passing result. After testing, uninstall `com.galiais.agent.acceptance.test` and `com.galiais.agent.acceptance`.
