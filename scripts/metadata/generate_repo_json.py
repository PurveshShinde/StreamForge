#!/usr/bin/env python3
"""Generate repository/repo.json for a target GitHub repository."""

import argparse
import json
import os
from pathlib import Path


def main() -> None:
    parser = argparse.ArgumentParser(description="Generate CloudStream repo.json")
    parser.add_argument(
        "--repo",
        default=os.environ.get("GITHUB_REPOSITORY", "OWNER/personal-cloudstream-repo"),
        help="GitHub repository in owner/name format",
    )
    parser.add_argument(
        "--branch",
        default="builds",
        help="Branch where plugins.json and .cs3 files are published",
    )
    parser.add_argument(
        "--name",
        default="Personal CloudStream Repository",
        help="Repository display name",
    )
    parser.add_argument(
        "--description",
        default="Curated personal CloudStream extensions repository",
        help="Repository description",
    )
    parser.add_argument(
        "--output",
        default="repository/repo.json",
        help="Output path for repo.json",
    )
    args = parser.parse_args()

    repo_slug = args.repo.strip("/")
    if repo_slug.startswith("https://github.com/"):
        repo_slug = repo_slug.removeprefix("https://github.com/")

    payload = {
        "name": args.name,
        "description": args.description,
        "manifestVersion": 1,
        "pluginLists": [
            f"https://raw.githubusercontent.com/{repo_slug}/{args.branch}/plugins.json"
        ],
    }

    out_path = Path(args.output)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")
    print(f"Wrote {out_path} for {repo_slug} ({args.branch})")


if __name__ == "__main__":
    main()
