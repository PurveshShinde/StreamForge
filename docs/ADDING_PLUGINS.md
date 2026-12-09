# Building & Extending StreamForge

## Local Build

On Windows (PowerShell):
```powershell
.\gradlew.bat :WatchParty:make makePluginsJson --no-daemon
```

On Linux/macOS:
```bash
./gradlew :WatchParty:make makePluginsJson --no-daemon
```

## Validating Repository Metadata

```bash
python scripts/validation/validate_repo.py \
  --repo-json repository/repo.json \
  --plugins-json build/plugins.json \
  --cs3-dir build/cs3-dist
```
