# Stream Forge — Movie Sync

Standalone CloudStream **Movie Sync** extension repository (`https://github.com/PurveshShinde/StreamForge`).

Watch movies and TV series together in real time with floating player controls, live chat, host moderation, and **Bring-Your-Own Firebase Realtime Database (RTDB)** synchronization (REST + Server-Sent Events, zero central relay server).

## Repository Structure

```text
.
├── .github/workflows/       # CI/CD workflows (build & PR validation)
├── docs/                    # Maintenance & extension guides
├── extensions/
│   └── MovieSync/           # Standalone Movie Sync CloudStream extension
├── repository/              # CloudStream repository metadata (repo.json, plugins.json)
├── scripts/
│   ├── build/               # Local build helpers
│   ├── metadata/            # repo.json generator
│   └── validation/          # Metadata & .cs3 package validator
├── LICENSE                  # GNU General Public License v3.0
├── build.gradle.kts         # Root Gradle build configuration
└── settings.gradle.kts      # Discovers extensions/<PluginName>
```

## Adding to CloudStream

In CloudStream (**Settings → Extensions → Add repository**), add:
```text
https://raw.githubusercontent.com/PurveshShinde/StreamForge/builds/repo.json
```

Then install **Movie Sync** (`MovieSync`) from the **Stream Forge** repository.

## Bring-Your-Own Firebase RTDB Setup

See the full step-by-step guide: **[Using Movie Sync](docs/USING_MOVIE_SYNC.md)** (Firebase setup, recommended security rules, encrypted invite links, and host controls).

Quick start:
1. Create a free Firebase project in the Firebase Console, enable **Realtime Database**, and apply the rules from [Using Movie Sync](docs/USING_MOVIE_SYNC.md#2-configure-firebase-security-rules).
2. Open **Movie Sync** in CloudStream, tap **Server**, and save your Firebase Database URL (e.g. `https://your-project-default-rtdb.firebaseio.com`).
3. Tap **Create new room** and share the copied `URL#ROOM_CODE:KEY` invite link, or paste an invite link under **Join**.

## Features

- **Real-time Playback Sync**: Play/pause, seek, playback speed, and 2-second drift correction via Firebase RTDB REST + SSE.
- **Host Moderation**: Lock rooms, set guest permissions (play/pause, seek, episode change), kick participants, or promote a new host.
- **Floating Player Controls & Live Chat**: Draggable player trigger icon, floating chat overlay with unread badge, and customizable icon/panel placement.
- **Privacy-First**: No central relay server; all room state lives in your own Firebase Realtime Database with 24-hour room TTL.

## License

Licensed under the [GNU General Public License v3.0 or later](LICENSE).
Adapted UI components retain their original GPLv3+ notices.
