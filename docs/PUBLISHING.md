# Publishing

Nothing has been published. The build is configured for Maven Central through the
[vanniktech maven-publish plugin](https://vanniktech.github.io/gradle-maven-publish-plugin/central/).

## What gets published

Group `io.github.nigam57` (change `GROUP` in `gradle.properties` if your namespace differs).

| Artifact | Contents |
|---|---|
| `weft-core` | HLC, CRDT types, op model, codec, protocol |
| `weft-engine` | sync engine, in-memory store, scheduling |
| `weft-room` | Room store and annotations |
| `weft-ksp` | KSP processor |
| `weft-transport-ktor` | Ktor client transport |
| `weft-compose` | Compose UI helpers |
| `weft-testing` | fake server, network simulator, harness |
| `weft-server` | reference server |

## One-time setup

1. Create an account at <https://central.sonatype.com> and verify the namespace
   `io.github.<your GitHub user>` (it asks you to create a temporary public repository).
2. Generate a user token there (Account, then "Generate User Token").
3. Create a GPG key and publish its public half:
   ```
   gpg --full-generate-key
   gpg --keyserver keyserver.ubuntu.com --send-keys <KEY_ID>
   gpg --export-secret-keys --armor <KEY_ID>
   ```
4. Add four repository secrets on GitHub (Settings, Secrets and variables, Actions):

   | Secret | Value |
   |---|---|
   | `MAVEN_CENTRAL_USERNAME` | the token's user name |
   | `MAVEN_CENTRAL_PASSWORD` | the token's password |
   | `SIGNING_KEY` | the armored private key from step 3 |
   | `SIGNING_KEY_PASSWORD` | its passphrase |

5. Check the `POM_*` values in `gradle.properties` (repository URL, developer name).

## Releasing

1. Update `CHANGELOG.md` and set `VERSION_NAME` in `gradle.properties` (no `-SNAPSHOT`).
2. Commit, tag and push: `git tag v0.1.0 && git push --tags`.
3. The `Release` workflow tests, signs and publishes. Artifacts appear on Maven Central within
   about half an hour.

To try the publication locally without credentials:

```
.\scripts\gw.ps1 publishToMavenLocal "-Dmaven.repo.local=D:\dev\m2"
```

## JitPack instead

JitPack builds from a Git tag with no account: add `maven("https://jitpack.io")` and depend on
`com.github.<user>.weft:weft-core:<tag>`. Its build image needs the Android SDK and Node, so a
`jitpack.yml` would have to install them. Maven Central is the supported route.
