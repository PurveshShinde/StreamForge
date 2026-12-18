# Stream Forge

CloudStream extension repository (`https://github.com/PurveshShinde/StreamForge`) featuring **Movie Sync** and curated streaming extensions.

## Extensions

| Extension | Version | Description |
|---|---|---|
| **CineStream** | `1` | One stop solution for Movies, Series, Anime, AsianDrama and Torrents |
| **MovieSync** | `4` | Watch movies and TV series together in real time with live chat and Bring-Your-Own Firebase sync |
| **NetMirror** | `2` | Stream movies and web series from NetMirror |
| **Novafork** | `2` | Stream movies and TV shows from Novafork |
| **Streamex** | `1` | Stream movies and TV shows from Streamex |

## Adding to CloudStream

In CloudStream (**Settings → Extensions → Add repository**), enter:
```text
https://raw.githubusercontent.com/PurveshShinde/StreamForge/builds/repo.json
```

> **Note on shortcodes:** Single-word or numeric shortcuts (like `megarepo`) are built into the CloudStream app's `PREBUILT_REPOSITORIES` list and cannot be defined inside `repo.json`. If you want a shorter link to share, you can point any URL shortener (e.g. `is.gd`, `cutt.ly`, or `bit.ly`) to the `repo.json` URL above—CloudStream's `RepositoryManager` follows HTTP redirects automatically.

## Repository Structure

```text
.
├── .github/workflows/       # CI/CD workflows (build & PR validation)
├── docs/                    # Maintenance & extension guides
├── extensions/
│   ├── CineStream/          # Multi-source aggregator (Movies, Series, Anime, AsianDrama)
│   ├── MovieSync/           # Real-time watch-party & encrypted chat (BYO Firebase RTDB)
│   ├── NetMirror/           # NetMirror streaming extension
│   ├── Novafork/            # Novafork streaming extension
│   └── Streamex/            # Streamex streaming extension
├── repository/              # CloudStream repository metadata (repo.json, plugins.json)
├── scripts/
│   ├── build/               # Local build helpers
│   ├── metadata/            # repo.json generator
│   └── validation/          # Metadata & .cs3 package validator
├── LICENSE                  # GNU General Public License v3.0
├── build.gradle.kts         # Root Gradle build configuration
└── settings.gradle.kts      # Auto-discovers extensions/<PluginName>
```

## Movie Sync — Bring-Your-Own Firebase RTDB Setup

Watch movies and TV series together in real time with floating player controls, live encrypted chat, host moderation, and **Bring-Your-Own Firebase Realtime Database (RTDB)** synchronization (REST + Server-Sent Events, zero central relay server).

See the full step-by-step guide: **[Using Movie Sync](docs/USING_MOVIE_SYNC.md)** (Firebase setup, recommended security rules, encrypted invite links, and host controls).

Quick start:
1. Create a free Firebase project in the Firebase Console, enable **Realtime Database**, and apply the rules from [Using Movie Sync](docs/USING_MOVIE_SYNC.md#2-configure-firebase-security-rules).
2. Open **Movie Sync** in CloudStream, tap **Server**, and save your Firebase Database URL (e.g. `https://your-project-default-rtdb.firebaseio.com`).
3. Tap **Create new room** and share the copied `URL#ROOM_CODE:KEY` invite link, or paste an invite link (or `ROOM_CODE:KEY`) under **Join**.

## License

Licensed under the [GNU General Public License v3.0 or later](LICENSE).
Adapted UI components retain their original GPLv3+ notices.

- **MovieSync UI:** Inspired by [DieGon7771/ItaliaInStreaming (WatchParty)](https://github.com/DieGon7771/ItaliaInStreaming/tree/master/WatchParty).
- **MovieSync Backend:** Based on [phisher98/cloudstream-extensions-phisher](https://github.com/phisher98/cloudstream-extensions-phisher).
