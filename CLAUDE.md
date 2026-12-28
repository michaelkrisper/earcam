# CLAUDE.md

EarCam is a minimal viewer for i4season-firmware WiFi ear cameras (otoscopes). One Rust
library (edition 2024) serves Android, Linux and Windows. It has exactly one window:
the live image, kept upright, inside a circle on black. There is a mirror toggle and,
on Android, touch zoom. There are no settings and no other UI. Keep it that way.

## Commands

```
cargo test                                                     # unit tests + tests/fake_camera.rs
cargo fmt --check
cargo clippy --all-targets -- -D warnings                      # Linux
cargo clippy --target x86_64-pc-windows-gnu --all-targets -- -D warnings
cargo ndk -t arm64-v8a clippy --all-targets -- -D warnings     # needs ANDROID_NDK_HOME
cd android && ./gradlew assembleRelease                        # APK; runs cargo ndk itself
```

- `tests/fake_camera.rs` runs a fake camera over local UDP and is the only automated
  end-to-end test. Real-camera tests are done by the user.
- `ci.yml` checks format, then runs clippy, tests and builds for Linux, Windows and
  Android on every push and PR. Windows binaries come from CI.
- The Gradle configuration cache is on (`android/gradle.properties`): build logic must
  be configuration-cache safe. There is no Kotlin (`android.builtInKotlin=false`), and Java
  only for the self-update.
- Toolchain:
  - Android NDK `30.0.16248370`, pinned in `ci.yml` and
    `android/app/build.gradle.kts`. Gradle sets `ANDROID_NDK_HOME` itself; only
    `cargo ndk` by hand needs it.
  - `cargo install cargo-ndk`.
  - `android/local.properties` (gitignored) needs `sdk.dir=<SDK path>`.
  - JDK 27 in CI.
  - Policy: latest stable Rust, Gradle, AGP and JDK; upgrade the build tools rather
    than downgrade the JDK.
- CI builds with `--locked`: commit `Cargo.lock` together with `Cargo.toml`.

## Architecture (`src/`)

- `protocol.rs`, `assembler.rs`, `stream.rs`: wire format, frame reassembly, sockets,
  JPEG decode (zune-jpeg) and the triple-buffer `Exchange`. `stream::probe`
  (GetDeviceInfo) identifies a camera.
- `orientation.rs`: roll from the probe's gravity vector, easing, hold near vertical.
- `discovery.rs`: candidate networks are open networks with a known brand prefix or a
  locally administered BSSID. A GetDeviceInfo reply is always the confirmation.
- `wifi/`: `desktop.rs` holds the scan, join and probe loop, and restores the previous
  network or `$EARCAM_HOME_WIFI` on exit. It sits on `linux.rs` (nmcli, in-memory
  profile) or `windows.rs` (wlanapi, temporary profile). `android.rs` uses JNI
  `requestNetwork` with a BSSID-pattern `WifiNetworkSpecifier` and no passphrase.
- `app.rs`: the winit/glutin app shared by all platforms. `render.rs`: GLES 3.0 with a
  desktop GL 3.3 fallback. Two passes: deblocking, then rotation, zoom and circular
  mask.
- `gestures.rs`: pure state machine for pinch, pan, double-tap mirror and long-press
  reset. `logger.rs`: stderr, or logcat with tag `EarCam`. `android.rs`: JNI helpers
  (toast, finish, wake lock).
- `android/` packages `libearcam.so` (cdylib built by the `cargoNdk` Gradle task) with the
  manifest and icon. Gradle derives `versionName`/`versionCode` from the git tag. Its only
  code is the self-update: `UpdateJob` (after every start and daily, in the process
  `:update`, installs only while the app is closed) and `App` (schedules it, asks once for
  the permission to install apps). It stays out of sight: no dialogs, no settings.
- `session.rs`: connect and stream on a worker thread; `stop()` undoes the connection.
  `signals.rs` turns SIGINT/SIGTERM/SIGHUP or Windows console events into a clean quit,
  so the WiFi is always restored.

## Rules

- **Never run the desktop app yourself.** It joins the camera's WiFi, so a laptop with
  one WiFi card goes offline, and this session with it. Ask the user to run it and paste
  the log.
- Read `docs/protocol.md` before touching `protocol.rs`, `assembler.rs` or
  `orientation.rs`. It records what works on this firmware and what doesn't.
  - Streaming starts with message type `0x16` to port 10006, not `OpenVideo`.
  - The gravity vector is three 10-bit sign-magnitude fields, not three `int16`.
- Wire-format changes come with a test in `tests/fake_camera.rs` and an update of
  `docs/protocol.md`.
- The camera connection is never saved (Linux in-memory profile `earcam`, Windows
  temporary profile), so no device joins the camera later on its own. Keep it that way.
- Only one client can use the camera at a time. Stop the Android app
  (`adb shell am force-stop com.krisper.earcam`) before testing another client.
- Render only once per camera frame (about 17 fps). Don't reintroduce display-rate
  rendering; touch gestures are the only exception.
- Android:
  - Never call mutating `AndroidApp` methods such as `set_window_flags`, on any thread.
    The event loop holds the lock and deadlocks, which ends in an ANR. The screen stays
    on through a `PowerManager` wake lock via JNI instead.
  - Issue exactly one network request; requesting again cancels the system picker.
  - Sockets are bound to the camera network (`android_setsocknetwork`), so mobile data
    stays the default route.
  - `android_main` ends with `process::exit`, because winit's event loop can't be
    created twice per process.
- Image pipeline choices were A/B-tested on hardware:
  - Deblocking stays.
  - Denoise and sharpening were rejected. The JPEGs are about 0.6 bit/pixel, and
    sharper sampling turns the block grid into a mosaic.
  - No ML super-resolution: invented detail is unacceptable in an otoscope image.
  - The firmware has no image-quality, exposure or frame-rate controls. Don't add any.
- Android `targetSdk` stays at 36 until Android 17's local-network protection has been
  checked against the UDP traffic to the camera.
- Published APKs are always signed with the same key (secret `SIGNING_KEYSTORE`), or
  Android rejects the self-update. Builds of pull requests get a throwaway key.
- This repo is public: no personal data, home network names, device identifiers or
  local paths in commits, docs or logs.

## Workflow

- Every change starts with a GitHub issue. Branch `<issue>-<slug>` from `main`, open a
  PR with `Closes #<issue>`. Never push to `main` directly.
- PRs auto-merge (squash) once CI and the "Linked ticket" check pass; drafts are not merged.
- Versions exist only as git tags `vX.Y.Z`. Every merge to `main` tags the next patch.
  `build.rs` reads the version from `git describe` (`EARCAM_VERSION`); the version in
  `Cargo.toml` is only a fallback. Never bump it.
- After every tag the CI job `publish` puts the APK and `version.json` into the release
  `android`. The app reads both, so keep the names.
- Minor/major releases: Actions -> Release. `release.yml` then builds all platforms
  via `ci.yml` and uploads the binaries with `SHA256SUMS.txt` to the GitHub release.
- PR titles become the release notes. `CHANGELOG.md` ends at 0.3.0; don't extend it.
- Details: CONTRIBUTING.md.
