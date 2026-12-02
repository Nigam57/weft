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
| `D:\dev\konan`, `D:\dev\kotlin`, `D:\dev\npm-cache`, `D:\dev\yarn-cache` | Kotlin, Konan, npm and yarn caches |

Nothing was installed. Downloads are limited to Maven artifacts that were not already in the local
Gradle cache; they land in `D:\dev\gradle-home`. This file is updated if that changes.
