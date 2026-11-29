# Toolchain portability checks

Run `node tools/self-test.mjs` for the normal runtime regression suite. It includes
`test-toolchain-install.mjs`, which uses a local HTTP server and real archives to
exercise configuration isolation, proxies, cache invalidation, checksums, failed
reinstallation, version activation, cancellation of child processes, SDK license
normalization, and Gradle wrappers without executable permission. These installer
fixtures do not require public download servers or existing managed toolchains.

Run `node tools/test-toolchain-live.mjs` for the opt-in public download matrix.
The matching ABI's root filesystem and installer payload must be present in
`downloads/offline/`. The script creates a fresh HOME, empty package caches, and a
PATH built from the shipped Ubuntu commands and installer payload. It does not
inherit the developer's Java, Python, SDK, proxy, or package-manager configuration.
Results and the environment used are saved under `.agent-notes/toolchain-live-*`.
This is a process environment test on the current Linux host, not a separate VM.

A smaller run can select tools, for example:

```sh
node tools/test-toolchain-live.mjs node
node tools/test-toolchain-live.mjs java android-sdk gradle
```

The live matrix covers Go, Node/npm, Zig, Temurin JDK, Python/uv, Rust/rustup,
pnpm, Bun, Android SDK, Gradle, Kotlin, Maven, .NET, Dart, and WASI SDK. Health
checks must resolve to the new installation. Python additionally imports SSL,
LZMA, and SQLite; Node runs npm and verifies the generated shell profile; .NET
creates a console project to check ICU availability.

The November 29, 2026 ARM64 audit passed all 15 download installations after
repair. A separate Android application built successfully with AGP 9.5.3,
Gradle 9.9.3, API 36, Build-Tools 36.0.0, and the managed ARM64 aapt2. The C/C++
suite resolved and downloaded 76 packages (145 MB) using the shipped Ubuntu
package status and sources; the audit did not install system packages. Android's
111 unit tests and the runtime regressions passed.

The installer payload now carries unzip, xz, ICU, and libatomic on both ABIs.
Node loads only the dedicated libatomic directory; .NET uses the bundled ICU
through its own launcher. Rebuild payloads with `bash tools/build-installer-tools.sh
arm64 amd64`, and update the payload size/hash in `runtime/components.json` before
building an APK. Never write through a development symlink to an installed payload.

Google's current Linux Android CLI, platform-tools, NDK, and SDK CMake packages
contain x86_64 executables. ARM64 uses the Java SDK Manager revision 19 and pinned,
verified ARM64 build tools. Unsupported native components are excluded from the
ARM64 picker. A Gradle-downloaded x86_64 platform-tools directory is not added to
ARM64 PATH. Marking an API as preferred does not change a project's `compileSdk`.

The x86_64 installer payload was rebuilt and its archive and ELF architecture
checked; no x86_64 execution or full x86_64 APK build was performed on the ARM64
device. Download availability still depends on the user's network and the public
release servers. Failed downloads and missing upstream releases must remain
visible errors rather than simulated successful installations.
