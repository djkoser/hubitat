#!/usr/bin/env bash
# Release a new package version for Hubitat Package Manager.
#
#   scripts/release.sh 1.45.0
#
# Commit your code changes first. This script then:
#   1. checks the tree is clean, you're on main, and the tag doesn't exist yet
#   2. runs the tests
#   3. sets version + dateReleased in packageManifest.json and points every app/driver
#      "location" at refs/tags/v<version>/... instead of the branch
#   4. commits "chore(release): v<version>", tags it v<version> (annotated), pushes both
#
# Why tag URLs: raw.githubusercontent.com caches each URL for up to 5 minutes and can't be
# purged. A branch URL can serve old code right after a push, so HPM could install a stale
# copy. A tag URL is new for every release, so nothing stale is cached under it. The manifest
# itself stays on the branch (repository.json points there); a stale manifest only means HPM
# reports no update yet.
set -euo pipefail

version="${1:-}"
if [[ ! "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
	echo "usage: scripts/release.sh MAJOR.MINOR.PATCH" >&2
	exit 1
fi
tag="v${version}"
cd "$(git rev-parse --show-toplevel)"

[[ "$(git rev-parse --abbrev-ref HEAD)" == "main" ]] || { echo "not on main" >&2; exit 1; }
[[ -z "$(git status --porcelain)" ]] || { echo "commit or stash your changes first" >&2; exit 1; }
git rev-parse -q --verify "refs/tags/${tag}" >/dev/null && { echo "tag ${tag} already exists" >&2; exit 1; }

./gradlew test -q

python3 - "$version" "$tag" <<'EOF'
import json, re, sys, datetime
version, tag = sys.argv[1], sys.argv[2]
path = "packageManifest.json"
m = json.load(open(path))
m["version"] = version
m["dateReleased"] = datetime.date.today().isoformat()
pattern = re.compile(r"^(https://raw\.githubusercontent\.com/djkoser/hubitat/)refs/(heads|tags)/[^/]+/")
for item in m.get("apps", []) + m.get("drivers", []):
    new, n = pattern.subn(r"\1refs/tags/%s/" % tag, item["location"])
    if not n:
        sys.exit("unexpected location: " + item["location"])
    item["location"] = new
with open(path, "w") as f:
    json.dump(m, f, indent=2, ensure_ascii=False)
    f.write("\n")
EOF

git add packageManifest.json
git commit -q -m "chore(release): ${tag}"
git tag -a "${tag}" -m "${tag}"
git push -q origin main "${tag}"
echo "released ${tag}: $(git rev-parse --short HEAD)"
