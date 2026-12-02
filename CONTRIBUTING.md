# Contributing to Weft

Thanks for looking. Bug reports, questions and pull requests are all welcome.

## Building

You need JDK 17, the Android SDK (platforms 36 and 37) and Node.js 22 or newer on the `PATH`.

```
./gradlew allTests :weft-ksp:test :weft-server:test     # every library test, all targets
./gradlew :demo:jvmTest                                  # the scripted demo scenario
./gradlew :demo:run                                      # the Desktop demo
```

On Windows, `scripts\env.ps1` sets up the environment used to develop this repository and
`scripts\gw.ps1 <tasks>` runs Gradle inside it.

## Layout

| Module | What it is |
|---|---|
| `weft-core` | pure Kotlin: clock, CRDTs, ops, codec, protocol |
| `weft-engine` | sync engine and the in-memory store |
| `weft-room`, `weft-ksp` | Room store and its annotation processor |
| `weft-transport-ktor`, `weft-server` | client transport and reference server |
| `weft-compose` | UI helpers |
| `weft-testing` | fake server, fault-injecting network, multi-replica harness |
| `demo`, `demo-android` | the task-board demo |
| `benchmarks` | regenerates `docs/BENCHMARKS.md` |
| `build-logic` | the Gradle convention plugin shared by library modules |

`docs/HOW_IT_WORKS.md` explains the design and `docs/DECISIONS.md` records why things are the way
they are.

## What a change needs

- **A test that fails without it.** For anything touching merge or sync behaviour, add a case to
  the property tests or the convergence suite. The bar is: a change to a CRDT keeps
  `LatticeLawsTest` green, and a change to sync keeps `ConvergenceSuiteTest` green.
- **Tests on every target.** Code in `commonMain` runs on JVM, Android, JS and Wasm; run
  `allTests`, not only `jvmTest`.
- **KDoc on public API.** Library modules use explicit API mode; keep new declarations
  `internal` unless they need to be public.
- **No new delivery assumptions.** Ops may arrive in any order and more than once. A change that
  only works with ordered or exactly-once delivery will be declined.
- **A line in `CHANGELOG.md`** for anything a user would notice.

Tests of the Room store use `runBlocking`, not `runTest`: Room's connection pool uses real
timeouts and a virtual clock makes them fire immediately.

## Reporting bugs

For a convergence bug, the most useful report is the seed. The property tests print it on
failure, and `SyncHarness.inMemory(seed = ...)` replays the same faults.

## Licence

By contributing you agree that your work is licensed under the Apache License 2.0.
