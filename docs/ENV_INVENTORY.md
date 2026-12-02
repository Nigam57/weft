# Environment inventory

Taken on 2026-12-02 before anything was installed or downloaded. Method: `Get-Command` on PATH,
registry uninstall keys (HKLM, WOW6432Node, HKCU), and direct checks of the usual install
locations on C: and D: (`%LOCALAPPDATA%\Android\Sdk`, `%USERPROFILE%\.gradle`, `%USERPROFILE%\.jdks`,
Android Studio's bundled JBR, `D:\dev`).

Machine: Windows 11 Home 10.0.26300, 12 logical cores, 15.8 GB RAM. Free space at inventory time:
C: 88 GB, D: 360 GB. `LongPathsEnabled = 1`.

## Found and reused

| Tool | Version | Path | Used for |
|---|---|---|---|
| JDK (Microsoft OpenJDK) | 17.0.18 | `C:\Program Files\Microsoft\jdk-17.0.18.8-hotspot` | `JAVA_HOME` for every build |
| JDK (Android Studio JBR) | 21.0.8 | `C:\Program Files\Android\Android Studio\jbr` | fallback only |
| JDK (Gradle-provisioned Temurin) | 17.0.14 | `C:\Users\Nigam\.gradle\jdks\eclipse_adoptium-17-amd64-windows.2` | not used |
| JDK (Gradle-provisioned JBR) | 21.0.10 | `C:\Users\Nigam\.gradle\jdks\jetbrains_s_r_o_-21-amd64-windows.2` | not used |
| Android SDK | n/a | `C:\Users\Nigam\AppData\Local\Android\Sdk` | `ANDROID_HOME` / `ANDROID_SDK_ROOT`, left in place |
| Android platforms | 31, 33, 34, 35, 36, 37 | `…\Sdk\platforms` | compile SDK |
| Android build-tools | 34.0.0, 35.0.0, 35.0.1, 36.0.0, 36.1.0 | `…\Sdk\build-tools` | APK build |
| Android platform-tools (adb) | present | `…\Sdk\platform-tools` | install and run the demo |
| Android emulator | present, WHPX usable | `…\Sdk\emulator` | demo on emulator |
| System images | android-36 `google_apis` x86_64, android-36 and 36.1 `google_apis_playstore` x86_64 | `…\Sdk\system-images` | emulator |
| AVDs | `Medium_Phone_API_36.1`, `Oneplus_Nord_Ce5` (C:), `DocApp_Research_API36` (data on `D:\android-avd`) | `C:\Users\Nigam\.android\avd` | emulator, via `ANDROID_AVD_HOME` |
| Android NDK / CMake | 23.1, 27.0, 28.2 / 3.22.1 | `…\Sdk\ndk`, `…\Sdk\cmake` | not needed |
| Gradle distribution | 9.8.1 (also 8.11.1, 9.4.1) | `C:\Users\Nigam\.gradle\wrapper\dists` | copied to `D:\dev\gradle-home\wrapper\dists`, so the wrapper does not download |
| Gradle dependency cache | 1.4 GB (Kotlin 2.4.x, AGP 9.x, KSP 2.3.x, Room 2.8.4, Ktor 3.5.2, kotlinx 1.11.0, …) | `C:\Users\Nigam\.gradle\caches\modules-2` | copied to `D:\dev\gradle-ro-cache` and used as Gradle's read-only dependency cache |
| Git | 2.53.0 | `C:\Program Files\Git` | version control |
| GitHub CLI | 2.89.0 | `C:\Program Files\GitHub CLI` | available for the final push (left to the owner) |
| Node.js / npm | 22.19.0 | `C:\Program Files\nodejs` | Kotlin/JS and Wasm toolchain if web ships |
| Docker Desktop | 4.63.0 (CLI 29.2.1), daemon not running at inventory time | `C:\Program Files\Docker\Docker` | optional, for the server image |
| Python | 3.13.5 | `C:\Users\Nigam\AppData\Local\Programs\Python\Python313` | not needed |
| Google Chrome / Edge | 158 | `C:\Program Files\Google\Chrome\Application` | browser tests and the web demo |
| Android Studio | 2025.2 | `C:\Program Files\Android\Android Studio` | not required by the build |
| `tar`, `winget` | present | system | not needed so far |

## Not found

| Tool | Needed? | Action |
|---|---|---|
| Standalone `gradle` on PATH | no | the wrapper uses the reused 9.8.1 distribution |
| `kotlinc` | no | Gradle resolves the Kotlin compiler |
| Android `cmdline-tools` (`sdkmanager`, `avdmanager`) | no | every SDK package the build needs is already installed |
| `choco`, `scoop` | no | nothing to install |

## Newly created (all on D:)

| Path | Purpose |
|---|---|
| `D:\Weft` | the project |
| `D:\dev\gradle-home` | `GRADLE_USER_HOME` |
| `D:\dev\gradle-ro-cache` | read-only dependency cache seeded from the existing C: cache |
| `D:\dev\android-user` | `ANDROID_USER_HOME` (debug keystore and other new Android user state) |
| `D:\dev\tmp` | `TEMP` / `TMP` / `java.io.tmpdir` |
| `D:\dev\konan`, `D:\dev\npm-cache`, `D:\dev\yarn-cache` | Konan, npm and yarn caches |
| `D:\dev\kotlin` | the Kotlin plugin's JS/Wasm tooling (`kotlin.user.home`) |
| `D:\dev\m2` | local Maven repository used to test publishing |
| `D:\dev\weft-demo` | databases of the demo's server and Desktop clients |

## What was downloaded

Nothing was installed: no JDK, SDK package, emulator image, Gradle distribution, Node or other tool.

| What | Where | Size |
|---|---|---|
| Maven artifacts that were not already in the local cache (Kotlin 2.4.21 web targets, KSP 2.3.14, Room 3.0.3, Ktor 3.6.2, Compose Multiplatform 1.12.2 and 1.13.0, kotlinx 1.13, Kotest 6.2.7, the publishing plugin and their dependencies) | `D:\dev\gradle-home` | about 2.9 GB including build caches |
| npm packages for the Kotlin/JS and Wasm tests and the web bundle (Mocha, webpack and their dependencies) | `D:\dev\npm-cache`, `D:\dev\kotlin` | about 150 MB |

## What changed on C:

- The existing AVD `Medium_Phone_API_36.1` was booted once to run the demo, which updates its own
  disk images under `C:\Users\Nigam\.android\avd`. The demo app `dev.weft.demo` is installed on it.
- Two empty marker files from the Kotlin compiler daemon in `%LOCALAPPDATA%\kotlin\daemon`.
- For about an hour the Kotlin plugin kept 87 MB of JS/Wasm tooling in `C:\Users\Nigam\.kotlin`,
  a folder it created. A final audit found it; it was moved to `D:\dev\kotlin`, and
  `scripts/env.ps1` now redirects it.

The Android SDK itself was not modified by this project: platform 37, which the build compiles
against, was already installed.

## Moved by the owner on 2026-12-02

Later the same day the owner had the Android SDK moved from `C:\Users\Nigam\AppData\Local\Android\Sdk`
to `D:\Android\Sdk`, and the emulator images to `D:\Android\avd` (their `.ini` files stay in
`C:\Users\Nigam\.android\avd`). `scripts/env.ps1` looks in `D:\Android\Sdk` first and still falls
back to the old path. Verified afterwards: all tests, and a full rebuild of the Android demo.
