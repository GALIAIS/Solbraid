# Android device acceptance tests

Build both APKs with `-PsolbraidDeviceAcceptance=true` for the full suite. Only the `.acceptance` target registers the test activity and frame runner. The `.design` build provides the gallery and icon catalog for manual review. Default optimized builds exclude both catalogs and the test host.

The instrumented chat tests run the production Compose screen, engine adapters, and approval response serializers on an Android device. Protocol fixtures supply Codex, Claude Code, and Antigravity events. A recording transport captures approval responses; these tests do not call model providers or execute Agent commands.

The tests check the initially collapsed progress entry, manual expansion and collapse across updates, approval and active execution step placement above the composer, editable drafts, the on-screen keyboard, long approval content, approval queues, allow and deny responses, step advancement, and animated active steps. Completed or stopped execution steps become a collapsible output in their conversation turn and leave the composer area. The tests check that these outputs remain static and that the next turn does not inherit the previous dock. Unit tests cover local snapshot persistence and history restoration. The Codex cases check the mode menu, inherited plan mode, native plan review controls, and mode changes during a turn. Ordinary assistant messages remain text, including messages that describe a plan.

Image acceptance tests use physical taps on the production chat screen for each Agent. They check absolute and relative file paths, file URIs, encoded filenames, Base64 images, remote images served on localhost, user attachments, compact Markdown image links, double-tap zoom, closing and back navigation, and retry after a missing file becomes available. These cases use generated image files and do not require an external image service.

Activity acceptance tests check that commands, file reads, searches, edits and image tools are directly accessible in execution order, with independent expandable details and visible command failures. They also check that an output update preserves the expanded row and that a trace containing 250 commands only composes visible rows while allowing access to the last command.

Activity status tests check changing reasoning summaries, current tool labels, text animation, approval pauses, and static completed or interrupted turns for all three Agents. The scroll control is checked for animated dots during a running turn, an arrow after completion, and working navigation in both states. Animation checks compare rendered frames with a controlled Compose clock.

Reasoning effort tests use the Codex model catalog through a recording transport to check custom-provider capabilities, selection and persistence of `max` and `ultra`, preserved drafts, and the effort sent in a turn request. Model picker cases cover a long catalog, the visible current model, expandable advanced parameters, and a failed catalog refresh that preserves previously loaded capabilities.

## Component library and workspace

`AtomicComponentsAcceptanceTest` checks button callbacks, disabled and busy states, settings row semantics, text entry, clearing, card hit areas, page layout and catalog navigation. It compares pixels at zero and full progress and checks that a running clock leaves static content unchanged. Its dependency screenshot is saved as `dependencies.png`.

`DesignSystemAcceptanceTest` renders every catalog entry at 320 dp in light mode and in dark mode with a 1.3 font scale and reduced motion. It opens the preview from Theme settings, switches its local color mode, dismisses it, and checks the selected tab, control position and saved settings. It also exercises the gallery, renders each registered plugin node with local data, and checks representative form, gesture, overlay, keyboard and accessibility actions. The two TSV files record visible bounds for each case. They measure rendering coverage. Interaction coverage is recorded by separate assertions.

`WorkspaceLayoutAcceptanceTest` opens the file browser, an empty terminal and an editor on a temporary file. These tests require no login or live terminal session.

## Tabs and predictive back

`MotionAcceptanceTest` drives the production tab controls, route host, file browser and component gallery. It checks retained pages and short-lived forms at the start, midpoint and end of a tab change. It also checks list position, touch isolation, adjacent and distant indicator movement, clipped labels and both layout directions. Back events come from the activity dispatcher. The test measures the revealed page at several progress values, reverses and cancels, checks completed navigation and sends a fast flick within a single frame. It also checks reduced motion and file history.

Run these checks after installing the isolated packages described below.

```sh
adb shell am instrument -w \
  -e class com.galiais.agent.acceptance.MotionAcceptanceTest \
  com.galiais.agent.acceptance.test/com.galiais.agent.acceptance.DeviceAcceptanceRunner
```

For an additional end-to-end check, use an unlocked Android 14 or later device with gesture navigation and predictive animations enabled. Keep the isolated activity in the foreground. This command injects touchscreen events from each physical edge through Android. It checks the displayed side before release and verifies the resulting destination. Report this run separately from the dispatcher tests.

```sh
adb shell am instrument -w -e systemEdgeInput true \
  -e class 'com.galiais.agent.acceptance.MotionAcceptanceTest#releasingAnEdgeSwipeFinishesTowardTheSameSide' \
  com.galiais.agent.acceptance.test/com.galiais.agent.acceptance.DeviceAcceptanceRunner
```

The gallery captures `from-left.png`, `from-right.png` and `gallery-to-theme.png` in the test application's `device-acceptance` directory.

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

Run the component and workspace checks separately on the same test install.

```sh
adb shell am instrument -w \
  -e class com.galiais.agent.acceptance.AtomicComponentsAcceptanceTest,com.galiais.agent.acceptance.DesignSystemAcceptanceTest,com.galiais.agent.acceptance.WorkspaceLayoutAcceptanceTest \
  com.galiais.agent.acceptance.test/com.galiais.agent.acceptance.DeviceAcceptanceRunner
```

### Design system 3.0

Run the following classes on the isolated installation. Keep the screen on and unlocked. The frame test needs a quiet device without a simultaneous build. Each invocation should print a JUnit success summary.

```sh
for suite in DesignV3AcceptanceTest AdaptiveAppearanceAcceptanceTest GalleryFramesAcceptanceTest
do
  adb shell am instrument -w -e class "com.galiais.agent.acceptance.$suite" \
    com.galiais.agent.acceptance.test/com.galiais.agent.acceptance.DeviceAcceptanceRunner
done
adb pull /sdcard/Android/data/com.galiais.agent.acceptance/files/device-acceptance ./current
```

The appearance matrix checks ten individual text nodes per scene. It covers both brightness modes for each preset, then combines widths of 320, 360, 412, 600 and 840 dp with four font scales and both layout directions on a settings fixture. The test overrides Compose density inside its viewport. System settings stay unchanged. Simulated widths do not verify tablet hardware, rotation or split-screen behavior.

The four cropped PNG fixtures exclude system bars and use reduced motion. Compare two runs from the same device, operating system, font and display profile. The reference set in `docs/design/screenshots/pjz110-sdk36` was captured on Android 16 at 1080 × 2376 with display density 480 dpi. A different profile needs a separately reviewed baseline.

```sh
java tools/UiSnapshotCheck.java docs/design/screenshots/pjz110-sdk36 current build/ui-diff
```

The check fails on missing images, size changes or a changed pixel fraction above 0.1%. A pixel counts when at least one channel differs by more than 8. The diff highlights changed pixels in pink. Inspect the images before replacing a baseline. Re-run the comparison after any intentional update.

The frame test launches an Activity on the system clock, warms the gallery, injects six real swipes and verifies consumed scroll distance. It records the first report for each intended vsync in `catalog-frames.tsv`. Compare total duration with the reported deadline where available and record lost reports. These measurements characterize a debug build on one device. Use a release benchmark to set performance budgets.

### Reproducible catalog scrolling

Keep the device, runner, build flags, compilation mode and motion settings constant when comparing layouts. The AndroidX runner loads a second APK. Its timing can differ substantially from the standalone platform runner even with the same target APK. Use the standalone runner on both builds for performance comparisons and the AndroidX runner for UI regression tests. For the isolated ARM64 AOT variant append `-PsolbraidAot=true` to the build command above. Record whether R8 was enabled. The following optional command fully compiles **only the isolated app** for a controlled benchmark. A normal install may instead use the shipped baseline profile, a local profile, or JIT.

```sh
adb shell cmd package compile -m speed -f com.galiais.agent.acceptance
mkdir -p samples
for run in 1 2 3 4
do
  adb shell am instrument -w -e class com.galiais.agent.acceptance.GalleryFramesAcceptanceTest \
    com.galiais.agent.acceptance.test/com.galiais.agent.acceptance.DeviceAcceptanceRunner | tee "samples/junit-$run.log"
  grep -q 'OK (1 test)' "samples/junit-$run.log" || exit 1
  for kind in frames run
  do
    adb pull "/sdcard/Android/data/com.galiais.agent.acceptance/files/device-acceptance/catalog-$kind.tsv" \
      "samples/$kind-$run.tsv" || exit 1
  done
done
node tools/catalog-frames.mjs samples/frames-*.tsv
```

For a standalone measurement, build **only the isolated target** using the command below. Omit `-PsolbraidR8=true` to measure the unminified target with the same runner. Omit the `cmd package compile` step for a fresh-install series and record the actual dexopt status before and after sampling. Its instrumentation and catalog are compiled together. This keeps AndroidX Test from calling APIs that R8 removed or rewrote. Run the full UI suite separately on the non-minified isolated build. Do not use a standalone frame run as a functional test result.

```sh
bash gradlew :app:assembleDebug :app:verifyDebugRuntimePackage \
  -PsolbraidAbis=arm64-v8a -PsolbraidDeviceAcceptance=true -PsolbraidAot=true -PsolbraidR8=true
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
adb shell cmd package compile -m speed -f com.galiais.agent.acceptance
mkdir -p optimized
for run in 1 2 3 4 5
do
  adb shell am instrument -w com.galiais.agent.acceptance/com.galiais.agent.acceptance.CatalogFrameRunner | tee "optimized/runner-$run.log"
  grep -q 'status=catalog-scroll-passed' "optimized/runner-$run.log" || exit 1
  grep -q 'INSTRUMENTATION_CODE: -1' "optimized/runner-$run.log" || exit 1
  for kind in frames run
  do
    adb pull "/sdcard/Android/data/com.galiais.agent.acceptance/files/device-acceptance/catalog-$kind.tsv" \
      "optimized/$kind-$run.tsv" || exit 1
  done
done
node tools/catalog-frames.mjs optimized/frames-*.tsv
```

The default fixture uses reduced motion. Pass `-e reducedMotion false` before the runner name for a separate normal-motion series. Keep these runs in a different directory. The run file includes time from setting Compose content to its first layout callback, measured interval, cumulative scroll distance and swipe size. First layout excludes process launch and GPU presentation. Compare equivalent distances. Keep the first run after installation identifiable.

Run `node --test tools/test-catalog-frames.mjs` to check the analyzer. The report pools unique intended vsync timestamps and uses nearest-rank percentiles. Only positive system deadlines contribute to the deadline percentage. For a separate, fixed comparison choose one budget in nanoseconds before comparing builds, for example `node tools/catalog-frames.mjs --budget-ns 13666666 samples/frames-*.tsv`. The example is the most common deadline on the tested PJZ110. A refresh rate alone does not determine a frame's budget. FrameMetrics phases can overlap and may include Compose layout during an animation callback. Use a separate Perfetto recording to attribute slow frames.

When the receiver runs inside the phone's Linux environment, port forwarding is unnecessary. The receiver listens only on `127.0.0.1`. Without `reportUrl`, results and screenshots remain in the test application's external files directory under `device-acceptance`.

Inspect the instrumentation summary and failure files; an installed or launched test package alone is not a passing result. After testing, uninstall `com.galiais.agent.acceptance.test` and `com.galiais.agent.acceptance`.
