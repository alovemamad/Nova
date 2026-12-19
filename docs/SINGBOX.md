# sing-box (`libbox`) Integration & Compile-Only Stub

**Rule:** Never remove, delete, or disable `sing-box` (`TypedLibboxBridge.kt`, `LibboxBridge.kt`, `SingBoxTunEngine`) to fix a build error in an environment without Go/NDK.

## How It Works

1. **Always-compiled typed bridge (`app/src/libbox/kotlin`)**
   - `app/build.gradle.kts` unconditionally includes `src/libbox/kotlin` in the `main` Kotlin source set.
   - `TypedLibboxBridge.kt` is therefore compiled and type-checked in every environment (CI, local Android Studio, and container previews).

2. **Real `libbox.aar` vs. Compile-Only Stub (`app/src/libbox-stub/java`)**
   - When `app/libs/libbox.aar` **exists** (CI or local build after `./scripts/build-libbox.sh`), Gradle adds `implementation(files(libboxAar))` and does **not** include `src/libbox-stub/java`.
   - When `app/libs/libbox.aar` is **absent**, Gradle adds `src/libbox-stub/java` (minimal Java stubs mirroring `SagerNet/sing-box` `v1.14.10` `libbox` APIs) so the project still compiles cleanly. The real AAR and the stub sources are mutually exclusive so classes never collide.

3. **Runtime Safety (`StubMarker`)**
   - `app/src/libbox-stub/java/io/nekohasekai/libbox/StubMarker.java` exists **only** in the stub sources (never in `libbox.aar`).
   - `SingBoxTunEngine.isAvailable()` checks that `io.nekohasekai.libbox.Libbox` loads **and** `io.nekohasekai.libbox.StubMarker` fails to load. If `StubMarker` is present, `isAvailable()` returns `false` with reason `"libbox is only the compile stub (libbox.aar not bundled)"` and Nova cleanly falls back to `hev-socks5-tunnel`.

4. **CI Build (`build-libbox`)**
   - `.github/workflows/android-ci.yml` runs the `build-libbox` job using `scripts/build-libbox.sh` (Go `1.26`, Android NDK `28.0.13004108`, `gomobile@v0.1.13`, build tags including `with_clash_api,badlinkname,tfogo_checklinkname0`) to produce `app/libs/libbox.aar` before building release/debug APKs.
