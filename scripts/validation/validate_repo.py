#!/usr/bin/env python3
"""Validate repo.json, plugins.json, and compiled .cs3 packages."""

import argparse
import hashlib
import json
import sys
import zipfile
from pathlib import Path

REQUIRED_PLUGIN_FIELDS = {
    "url",
    "status",
    "version",
    "name",
    "internalName",
    "authors",
    "fileSize",
    "repositoryUrl",
    "apiVersion",
    "fileHash",
}


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return "sha256-" + h.hexdigest()


def validate_cs3(cs3_path: Path) -> list[str]:
    errors = []
    if not cs3_path.exists():
        return [f"Missing .cs3 file: {cs3_path}"]
    try:
        with zipfile.ZipFile(cs3_path, "r") as z:
            names = set(z.namelist())
            if "manifest.json" not in names:
                errors.append(f"{cs3_path.name}: missing manifest.json")
            else:
                manifest = json.loads(z.read("manifest.json").decode("utf-8"))
                for key in ("pluginClassName", "name", "version"):
                    if key not in manifest:
                        errors.append(f"{cs3_path.name}: manifest.json missing '{key}'")
            if "classes.dex" not in names:
                errors.append(f"{cs3_path.name}: missing classes.dex")
    except zipfile.BadZipFile:
        errors.append(f"{cs3_path.name}: invalid zip/cs3 archive")
    return errors


def main() -> int:
    parser = argparse.ArgumentParser(description="Validate CloudStream repo metadata and artifacts")
    parser.add_argument("--repo-json", default="repository/repo.json")
    parser.add_argument("--plugins-json", default="repository/plugins.json")
    parser.add_argument("--cs3-dir", default=None, help="Directory containing compiled .cs3 files")
    args = parser.parse_args()

    errors: list[str] = []

    repo_path = Path(args.repo_json)
    if not repo_path.exists():
        errors.append(f"Missing {repo_path}")
    else:
        repo_data = json.loads(repo_path.read_text(encoding="utf-8"))
        for key in ("name", "manifestVersion", "pluginLists"):
            if key not in repo_data:
                errors.append(f"{repo_path}: missing '{key}'")
        if not isinstance(repo_data.get("pluginLists"), list) or not repo_data["pluginLists"]:
            errors.append(f"{repo_path}: pluginLists must be a non-empty list")

    plugins_path = Path(args.plugins_json)
    if not plugins_path.exists():
        errors.append(f"Missing {plugins_path}")
    else:
        plugins = json.loads(plugins_path.read_text(encoding="utf-8"))
        if not isinstance(plugins, list) or not plugins:
            errors.append(f"{plugins_path}: must be a non-empty JSON array")
        else:
            seen_names: set[str] = set()
            for idx, plugin in enumerate(plugins):
                missing = REQUIRED_PLUGIN_FIELDS - set(plugin.keys())
                if missing:
                    errors.append(f"plugins[{idx}] missing fields: {sorted(missing)}")
                internal_name = plugin.get("internalName", "")
                if internal_name in seen_names:
                    errors.append(f"Duplicate internalName: {internal_name}")
                seen_names.add(internal_name)

                if args.cs3_dir:
                    cs3_file = Path(args.cs3_dir) / f"{internal_name}.cs3"
                    errors.extend(validate_cs3(cs3_file))
                    if cs3_file.exists():
                        actual_size = cs3_file.stat().st_size
                        actual_hash = sha256_file(cs3_file)
                        if plugin.get("fileSize") != actual_size:
                            errors.append(
                                f"{internal_name}.cs3 size mismatch: metadata={plugin.get('fileSize')} actual={actual_size}"
                            )
                        if plugin.get("fileHash") != actual_hash:
                            errors.append(
                                f"{internal_name}.cs3 hash mismatch: metadata={plugin.get('fileHash')} actual={actual_hash}"
                            )

    if errors:
        print("Validation FAILED:")
        for err in errors:
            print(f"  - {err}")
        return 1

    print("Validation PASSED.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
