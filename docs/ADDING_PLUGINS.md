# Adding Future Plugins

## 1. Place the Plugin Module

Place the plugin directory under `extensions/<source-group>/<PluginName>/`:
- `extensions/csx/<PluginName>/` for CSX-derived plugins
- `extensions/phisher/<PluginName>/` for Phisher-derived plugins

Ensure the plugin directory contains:
- `build.gradle.kts`
- `src/main/AndroidManifest.xml`
- `src/main/kotlin/...`
- `icon.png` (optional)

`settings.gradle.kts` automatically discovers any directory matching `extensions/<group>/<PluginName>/build.gradle.kts` unless `<PluginName>` is listed in `disabled`.

## 2. Build Individually

On Windows (PowerShell):
```powershell
.\scripts\build\build_plugin.ps1 -Plugin ":extensions:csx:Bollyflix"
```

On Linux/macOS:
```bash
./scripts/build/build_plugin.sh ":extensions:csx:Bollyflix"
```

## 3. Generate & Validate Metadata

Build all enabled plugins and regenerate `build/plugins.json`:
```powershell
.\gradlew.bat make makePluginsJson --no-daemon
```

Validate `repo.json`, `plugins.json`, and `.cs3` packages:
```bash
python scripts/validation/validate_repo.py \
  --repo-json repository/repo.json \
  --plugins-json build/plugins.json \
  --cs3-dir build/cs3-dist
```

## 4. Attribution

Always preserve upstream `authors` in the plugin's `build.gradle.kts`, retain license headers, and credit the upstream repository in `README.md`.
