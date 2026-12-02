# Decisions

Running log. One line of reasoning per decision. Newest at the bottom.

| # | Date | Decision | Reason |
|---|---|---|---|
| 1 | 2026-12-02 | Reuse the installed Microsoft OpenJDK 17.0.18 on C: instead of unpacking a new JDK under `D:\dev\jdk`. | The inventory rule says to download only what is missing; a compatible JDK exists. `scripts/env.ps1` falls back to `D:\dev\jdk` if it is ever absent. |
| 2 | 2026-12-02 | Use Gradle 9.8.1, copied from the existing wrapper cache on C: into `D:\dev\gradle-home`. | Already on the PC, so the wrapper downloads nothing. |
| 3 | 2026-12-02 | Seed `D:\dev\gradle-ro-cache` from the existing C: dependency cache and set `GRADLE_RO_DEP_CACHE`. | Reuses 1.4 GB of artifacts already on the PC while keeping every new write on D:. |
| 4 | 2026-12-02 | Keep using the existing AVDs through `ANDROID_AVD_HOME`, while `ANDROID_USER_HOME` points at `D:\dev\android-user`. | The emulator and its AVDs must be reused as-is; only new Android user state moves to D:. |
| 5 | 2026-12-02 | Do not install Android `cmdline-tools`. | Platforms 35/36, build-tools and system images are already present; nothing needs `sdkmanager`. |
