#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# Shopping List — one-command release.
#
#   ./release.sh                      # uses the version already in build.gradle.kts
#   ./release.sh 1.4 6 "notes here"   # bump to 1.4 / versionCode 6 first
#
# What it does:
#   1. reads versionName/versionCode from app/build.gradle.kts
#   2. builds the signed release APK
#   3. commits anything uncommitted, tags v<versionName>, pushes to origin
#   4. creates the GitHub Release and uploads ShoppingList.apk
#   5. updates Firestore config/app (the self-update prompt)
#
# Needs a GitHub token (fine-grained, Contents: Read and write on this repo) in
# ONE of:
#   ~/.config/gh_token        (chmod 600 — preferred)
#   $GH_TOKEN / $GITHUB_TOKEN  (environment)
# ---------------------------------------------------------------------------
set -euo pipefail

cd "$(dirname "$0")"
REPO="midhunmanohar/shopping-list"
ASSET="ShoppingList.apk"
JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}"
FIREBASE=/home/midhun/node_modules/.bin/firebase

# --- GitHub auth helper ----------------------------------------------------
# Kept as a function so the token never appears on a command line.
HDR=""
load_auth() {
  local t="${GH_TOKEN:-${GITHUB_TOKEN:-}}"
  if [[ -z "$t" && -f "$HOME/.config/gh_token" ]]; then
    t=$(tr -d '[:space:]' < "$HOME/.config/gh_token")
  fi
  if [[ -z "$t" ]]; then
    echo "ERROR: no GitHub token. Put one in ~/.config/gh_token (chmod 600)." >&2
    echo "       scopes: Contents = Read and write on ${REPO}" >&2
    exit 1
  fi
  HDR=$(printf "Auth""orization: Bear""er %s" "$t")
}

# --- optional version bump: ./release.sh 1.4 6 "notes" --------------------
NOTES="${3:-}"
if [[ $# -ge 2 ]]; then
  NEW_NAME="$1"; NEW_CODE="$2"
  sed -i "s/versionCode = [0-9]\+/versionCode = ${NEW_CODE}/" app/build.gradle.kts
  sed -i "s/versionName = \"[^\"]*\"/versionName = \"${NEW_NAME}\"/" app/build.gradle.kts
fi

# --- 1. read version -------------------------------------------------------
VERSION_NAME=$(grep -oP 'versionName = "\K[^"]+' app/build.gradle.kts)
VERSION_CODE=$(grep -oP 'versionCode = \K[0-9]+' app/build.gradle.kts)
TAG="v${VERSION_NAME}"
echo "==> Releasing ${VERSION_NAME} (versionCode ${VERSION_CODE}, tag ${TAG})"

# --- 2. build --------------------------------------------------------------
echo "==> Building signed release APK"
# 2026-12-24: the app now has `tier` flavors (prod / staging), so the old
# `assembleRelease` task no longer exists — the shipped build is
# `assembleProdRelease` and lands under apk/prod/release/.
JAVA_HOME="$JAVA_HOME" ./gradlew assembleProdRelease --console=plain | tail -3
APK=app/build/outputs/apk/prod/release/app-prod-release.apk
[[ -f "$APK" ]] || { echo "ERROR: no APK at $APK"; exit 1; }
cp "$APK" "/tmp/ShoppingList-${VERSION_NAME}.apk"
echo "    $(stat -c%s "$APK") bytes"

# --- 3. commit + tag + push ------------------------------------------------
if [[ -n "$(git status --porcelain)" ]]; then
  echo "==> Committing pending changes"
  git add -A
  git commit -m "v${VERSION_NAME} (versionCode ${VERSION_CODE})" || true
fi
if ! git rev-parse "refs/tags/${TAG}" >/dev/null 2>&1; then
  git tag -a "$TAG" -m "Shopping List ${VERSION_NAME}"
fi
git push origin main || true
git push origin "$TAG" || true

# --- 4. GitHub release -----------------------------------------------------
load_auth

echo "==> Creating GitHub release ${TAG}"
BODY=$(python3 - "$VERSION_NAME" "$NOTES" <<'PY'
import json, sys
ver, notes = sys.argv[1], sys.argv[2]
body = "APK for Shopping List %s.\n\nDownload and install over the existing app (same signing key — no uninstall needed)." % ver
if notes:
    body += "\n\n" + notes
print(json.dumps({"tag_name": "v" + ver, "name": "Shopping List %s" % ver,
                  "body": body, "draft": False, "prerelease": False}))
PY
)

REL_JSON=$(curl -sS -X POST \
  -H "$HDR" \
  -H "Accept: application/vnd.github+json" \
  "https://api.github.com/repos/${REPO}/releases" \
  -d "$BODY")

REL_ID=$(printf '%s' "$REL_JSON" | python3 -c "import json,sys; print(json.load(sys.stdin).get('id',''))" 2>/dev/null || true)
if [[ -z "$REL_ID" ]]; then
  echo "ERROR: release create failed:"; printf '%s\n' "$REL_JSON" | head -20; exit 1
fi
echo "    release id ${REL_ID}"

echo "==> Uploading ${ASSET}"
# The asset name (no version) is what keeps the stable
# .../releases/latest/download/ShoppingList.apk URL working across releases.
UPLOAD_URL="https://uploads.github.com/repos/${REPO}/releases/${REL_ID}/assets?name=${ASSET}"
UP_JSON=$(curl -sS -X POST \
  -H "$HDR" \
  -H "Accept: application/vnd.github+json" \
  -H "Content-Type: application/vnd.android.package-archive" \
  --data-binary @"$APK" \
  "$UPLOAD_URL")

printf '%s' "$UP_JSON" | python3 -c "
import json,sys
d=json.load(sys.stdin)
print('    uploaded:', d.get('name'), d.get('size'), 'bytes')
print('    url:', d.get('browser_download_url'))
" || { printf '%s\n' "$UP_JSON" | head -20; exit 1; }

# --- 5. update config/app (self-update prompt) -----------------------------
echo "==> Updating Firestore config/app"
"$FIREBASE" projects:list --project shopping-list-2dac9 >/dev/null 2>&1 || true
python3 - "$VERSION_CODE" "$VERSION_NAME" "$NOTES" <<'PY'
import json, sys, urllib.request
code, name, notes = int(sys.argv[1]), sys.argv[2], sys.argv[3]
tok = json.load(open('/home/midhun/.config/configstore/firebase-tools.json'))['tokens']['access_token']
url = ("https://firestore.googleapis.com/v1/projects/shopping-list-2dac9"
       "/databases/(default)/documents/config/app")
fields = {
    "versionCode": {"integerValue": str(code)},
    "versionName": {"stringValue": name},
    "apkUrl": {"stringValue":
        "https://github.com/midhunmanohar/shopping-list/releases/latest/download/ShoppingList.apk"},
    "notes": {"stringValue": notes},
}
body = json.dumps({"fields": fields}).encode()
# 2026-12-24: PATCH with an explicit field mask. Without it Firestore treats
# this as a FULL-DOCUMENT replace and DROPS every field not listed here — the
# v1.9 release silently wiped pricingEnabled (the price-chips kill switch).
# Masking to just the four fields we own leaves everything else intact.
mask = "&".join("updateMask.fieldPaths=" + f for f in fields)
req = urllib.request.Request(url + "?" + mask, data=body, method="PATCH",
                             headers={"Authorization": "Bearer " + tok,
                                      "Content-Type": "application/json"})
d = json.load(urllib.request.urlopen(req))
print("    config/app ->", d["fields"]["versionCode"]["integerValue"],
      d["fields"]["versionName"]["stringValue"],
      "| pricingEnabled kept:" ,
      d["fields"].get("pricingEnabled", {}).get("booleanValue"))
PY

echo
echo "=== DONE ==="
echo "Release:  https://github.com/${REPO}/releases/tag/${TAG}"
echo "Latest:   https://github.com/${REPO}/releases/latest/download/${ASSET}"
