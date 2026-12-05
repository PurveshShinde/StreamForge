# Upstream Repository Inspection Report

## 1. CSX (`SaurabhKaperwan/CSX`)

- **URL**: `https://github.com/SaurabhKaperwan/CSX`
- **License**: GNU GPLv3+ (declared in `README.md`)
- **Build System**: Gradle 9.3.1 (Kotlin DSL), AGP `9.1.0`, Kotlin `2.3.20`, `com.github.recloudstream:gradle:81b1d424d2`, `cloudstream3:pre-release`.
- **Note on JVM Target**: Upstream `build.gradle.kts` sets `JavaVersion.VERSION_1_8` / `JvmTarget.JVM_1_8`, which fails against newer `cloudstream3:pre-release` inline bytecode built for JVM 11. This repository updates the target to `JavaVersion.VERSION_11` / `JvmTarget.JVM_11` (matching `ItaliaInStreaming`).
- **Selected Plugins**:
  - **Bollyflix** (`extensions/csx/Bollyflix`, v33, `com.megix.Bollyflix`): No extra secrets required; uses shared root dependencies (`NiceHttp`, `jsoup`, `jackson-module-kotlin`, `okhttp`, `kotlinx-coroutines-android`, `rhino`, `kotlinx-serialization-json`).
  - **CineStream** (`extensions/csx/CineStream`, v487, `com.megix.CineStream`): Requires 6 `BuildConfig` fields (`SIMKL_API`, `TMDB_KEY`, `CASTLE_KEY`, `MOVIEBLAST_TOKEN`, `MOVIEBLAST_API`, `MOVIEBLAST_KEY`) loaded from `local.properties` or environment variables, plus dynamic endpoint config fetched at runtime from `SaurabhKaperwan/Utils`.
- **Metadata & CI**: Uses `./gradlew make makePluginsJson` in `.github/workflows/build.yml`, publishing `.cs3` files and `plugins.json` to the `builds` branch.

## 2. Phisher Extensions (`phisher98/cloudstream-extensions-phisher`)

- **URL**: `https://github.com/phisher98/cloudstream-extensions-phisher`
- **License**: GNU GPLv3+ (declared in `README.md`)
- **Repository Structure**:
  - `master` branch contains **only** `README.md`, `docs/` (`README-StremioAddon.md`, `README-StremioX.md`, `ULTIMA_SYNC_SETUP.md`, `WATCH_PARTY_GUIDE.md`), and `.github/FUNDING.yml`. Git history on `master` is squashed to `Initial commit for master branch` with **no Kotlin source code**.
  - `builds` branch contains only compiled `.cs3` packages (`AniVortex.cs3`, `KisskhProvider.cs3`, `MovieBoxProvider.cs3`, `Movies4u.cs3`, `StreamPlay.cs3`, `WatchParty.cs3`, etc.), `plugins.json`, and `repo.json`.
- **Gap**: Because no public Kotlin source modules exist in `phisher98/cloudstream-extensions-phisher` (or any other public `phisher98` repository), `AniVortex`, `KisskhProvider`, `MovieBoxProvider`, `Movies4u`, and `StreamPlay` cannot be imported from source without either a public source fork or a decision to mirror/reference upstream `.cs3` binaries.

## 3. ItaliaInStreaming (`DieGon7771/ItaliaInStreaming`)

- **URL**: `https://github.com/DieGon7771/ItaliaInStreaming`
- **License**: GNU GPLv3+ (declared in `README.md`)
- **Build System**: Gradle (Kotlin DSL), AGP `9.1.1`, Kotlin `2.4.0`, `com.github.recloudstream.gradle:gradle:81b1d424d`, Java/JVM 11.
- **WatchParty Reference**: Contains `WatchParty/` with `ui/` components (`FabButton.kt`, `WatchPartyOverlay.kt`, `WatchPartySlider.kt`, `WatchPartyDialogStyle.kt`, `WatchPartyConsent.kt`, `WatchPartyToast.kt`, `WatchPartyComposeSwitch.kt`), `core/`, `cloudstream/`, and `nuvio/`.
- **Status**: Inspected for reference only; **not imported** (postponed until the final stage).
