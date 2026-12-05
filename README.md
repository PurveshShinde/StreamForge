# Personal CloudStream Repository

An independent, curated CloudStream extensions repository built with Gradle and GitHub Actions.

## Repository Structure

```text
.
├── .github/workflows/       # CI/CD workflows (build & PR validation)
├── docs/                    # Upstream inspection report & maintenance guides
├── extensions/
│   ├── csx/                 # Extensions imported from SaurabhKaperwan/CSX
│   │   ├── Bollyflix/
│   │   └── CineStream/
│   └── phisher/             # Extensions from Phisher pre-squash source
│       ├── AniVortex/       # Reconstructed from GPLv3+ v17 binary
│       ├── KisskhProvider/
│       ├── MovieBoxProvider/
│       ├── Movies4U/
│       └── StreamPlay/
├── repository/              # Unified CloudStream repository metadata (repo.json, plugins.json)
├── scripts/
│   ├── build/               # Local build helpers (PowerShell & Bash)
│   ├── metadata/            # repo.json generator
│   └── validation/          # Metadata & .cs3 package validator
├── build.gradle.kts         # Root Gradle build configuration
└── settings.gradle.kts      # Auto-discovers extensions/<group>/<Plugin>
```

## Adding to CloudStream

1. Push this repository to GitHub (e.g., `https://github.com/<your-username>/<your-repo>`).
2. Enable GitHub Actions with `Read and write permissions` under **Settings → Actions → General → Workflow permissions**.
3. Run the **Build and Publish Extensions** workflow (or push to `main`). This creates and populates the `builds` branch with compiled `.cs3` packages, `plugins.json`, and `repo.json`.
4. In CloudStream: **Settings → Extensions → Add repository**, and enter:
   ```text
   https://raw.githubusercontent.com/<your-username>/<your-repo>/builds/repo.json
   ```

## Optional Secrets for CineStream, AniVortex, KisskhProvider, and StreamPlay

These plugins read optional API keys at build time via `local.properties` or environment variables/GitHub Secrets (missing keys default to empty strings so builds still succeed, though those specific providers/features will be disabled at runtime):
- **CineStream**: `SIMKL_API`, `TMDB_KEY`, `CASTLE_KEY`, `MOVIEBLAST_TOKEN`, `MOVIEBLAST_API`, `MOVIEBLAST_KEY`
- **AniVortex**: `TMDB_KEY` (optional TMDB metadata enrichment)
- **KisskhProvider**: `KissKh`, `KisskhSub`
- **StreamPlay**: `TMDB_API`, `ZSHOW_API`, `ANICHI_API`, `KissKh`, `KisskhSub`, `SUPERSTREAM_THIRD_API`, `SUPERSTREAM_FOURTH_API`, `SUPERSTREAM_FIRST_API`, `PROXYAPI`, `KAISVA`, `MOVIEBOX_SECRET_KEY_ALT`, `MOVIEBOX_SECRET_KEY_DEFAULT`, `KAIMEG`, `KAIDEC`, `KAIENC`, `VideasyDEC`, `YFXENC`, `YFXDEC`, `NuvFeb`, `ANICHI_APP`

Add these under **Settings → Secrets and variables → Actions** if you want those providers enabled in CI builds.

## Status of AniVortex & WatchParty

- **AniVortex**: Reconstructed in Kotlin (`extensions/phisher/AniVortex/`, v17) from the GPLv3+-licensed `AniVortex.cs3` binary (`phisher98/cloudstream-extensions-phisher` `builds` branch). Original author attribution (`Phisher98`) and GPLv3+ license preserved.
- **WatchParty**: Explicitly postponed until the final stage.

## License & Attribution

All upstream extensions (`CSX`, `Phisher`, `ItaliaInStreaming`) are licensed under the **GNU General Public License v3.0 or later (GPLv3+)**.
- **Bollyflix** & **CineStream**: Authored by `megix` ([SaurabhKaperwan/CSX](https://github.com/SaurabhKaperwan/CSX)).
- **AniVortex**: Reconstructed from GPLv3+ v17 binary; original author attribution to `Phisher98`.
- **KisskhProvider**: Authored by `Phisher98`, `Hexated`, `Peerless`.
- **MovieBoxProvider**: Authored by `NivinCNC`, `Phisher98`.
- **Movies4U**: Authored by `Phisher98`.
- **StreamPlay**: Authored by `Phisher98`, `Hexated`.
