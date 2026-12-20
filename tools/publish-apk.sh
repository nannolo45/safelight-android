#!/usr/bin/env bash
# Publish a signed Safelight APK for in-app updates (Settings › App › Updates).
# Rewrites the `apk` branch of this repository with one commit: latest.json + the APK split into parts
# (GitHub refuses files over 100 MB). Old builds drop out, so the repository doesn't grow with every version.
# Usage: tools/publish-apk.sh <signed.apk> <versionName> <versionCode> <notes.md> [remote-url]
set -euo pipefail
apk=$1; ver=$2; code=$3; notes=$4
remote=${5:-$(git -C "$(dirname "$0")/.." remote get-url origin)}
sha=$(sha256sum "$apk" | cut -d' ' -f1); size=$(stat -c %s "$apk")
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
split -b 45m -d -a 3 "$apk" "$tmp/Safelight-$ver.apk."
parts=$(cd "$tmp" && ls Safelight-"$ver".apk.* | python3 -c 'import sys,json;print(json.dumps([l.strip() for l in sys.stdin]))')
python3 - "$tmp/latest.json" "$ver" "$code" "$notes" "$size" "$sha" "$parts" <<'PY'
import sys, json, datetime
out, ver, code, notes, size, sha, parts = sys.argv[1:]
json.dump({"version": ver, "versionCode": int(code), "notes": open(notes).read().strip(), "size": int(size),
           "sha256": sha, "parts": json.loads(parts),
           "published": datetime.datetime.utcnow().strftime("%Y-%m-%dT%H:%M:%SZ")}, open(out, "w"), indent=1)
PY
cd "$tmp" && git init -q -b apk && git add -A
git -c user.name="Safelight builds" -c user.email="noreply@anthropic.com" commit -q -m "Safelight $ver (versionCode $code)"
git remote add origin "$remote"
git push -f origin apk
echo "Published Safelight $ver ($size bytes, sha256 $sha)"
