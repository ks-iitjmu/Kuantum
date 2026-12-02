#!/usr/bin/env bash
# Prepare the website for a new release.
#
#   website/scripts/prepare-release.sh dist/kuantum-0.1.0-alpha.3
#
# Copies the APK from a release folder into website/downloads/ (removing older APKs),
# computes its size and SHA-256, and rewrites website/release.json. Release notes are taken
# from the "What's new" bullets of RELEASE_NOTES.md in the same folder, if there is one;
# otherwise the existing notes are kept.
set -euo pipefail

usage() { echo "usage: $0 <path to dist/kuantum-X folder>" >&2; exit 2; }
[[ $# -eq 1 ]] || usage

SRC_DIR="${1%/}"
SITE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DL_DIR="$SITE_DIR/downloads"
RELEASE_JSON="$SITE_DIR/release.json"

[[ -d "$SRC_DIR" ]] || { echo "error: '$SRC_DIR' is not a directory" >&2; exit 1; }

shopt -s nullglob
apks=("$SRC_DIR"/Kuantum-*.apk)
shopt -u nullglob
if [[ ${#apks[@]} -ne 1 ]]; then
    echo "error: expected exactly one Kuantum-<version>.apk in '$SRC_DIR', found ${#apks[@]}" >&2
    exit 1
fi
APK="${apks[0]}"
[[ -f "$APK" && -s "$APK" ]] || { echo "error: '$APK' is missing or empty" >&2; exit 1; }

APK_NAME="$(basename "$APK")"
VERSION="${APK_NAME#Kuantum-}"
VERSION="${VERSION%.apk}"
if ! [[ "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+([.-][0-9A-Za-z.-]+)?$ ]]; then
    echo "error: could not read a version from '$APK_NAME'" >&2
    exit 1
fi

# If the release folder has a SHA256SUMS file, make sure the APK matches it.
SHA256="$(sha256sum "$APK" | awk '{print $1}')"
if [[ -f "$SRC_DIR/SHA256SUMS" ]]; then
    expected="$(awk -v f="$APK_NAME" '$2 == f || $2 == "*"f {print $1}' "$SRC_DIR/SHA256SUMS")"
    if [[ -n "$expected" && "$expected" != "$SHA256" ]]; then
        echo "error: $APK_NAME does not match SHA256SUMS ($expected)" >&2
        exit 1
    fi
fi

mkdir -p "$DL_DIR"
find "$DL_DIR" -maxdepth 1 -type f -name '*.apk' ! -name "$APK_NAME" -print -delete | sed 's/^/removed old: /'
cp -f "$APK" "$DL_DIR/$APK_NAME"

# Verify the copy.
COPY_SHA="$(sha256sum "$DL_DIR/$APK_NAME" | awk '{print $1}')"
[[ "$COPY_SHA" == "$SHA256" ]] || { echo "error: copied APK checksum mismatch" >&2; exit 1; }
SIZE="$(stat -c %s "$DL_DIR/$APK_NAME")"

NOTES_FILE="$SRC_DIR/RELEASE_NOTES.md"
[[ -f "$NOTES_FILE" ]] || NOTES_FILE=""

python3 - "$RELEASE_JSON" "$VERSION" "$APK_NAME" "$SIZE" "$SHA256" "$NOTES_FILE" "$APK" <<'PY'
import datetime, json, os, re, sys

out, version, apk_name, size, sha256, notes_file, apk_path = sys.argv[1:8]

try:
    with open(out, encoding="utf-8") as f:
        old = json.load(f)
except (OSError, ValueError):
    old = {}

def version_code(v):
    # 0.1.0-alpha.2 -> 1000002-ish; only used as a monotonically increasing hint.
    m = re.match(r"(\d+)\.(\d+)\.(\d+)(?:-(alpha|beta|rc)\.(\d+))?", v)
    if not m:
        return old.get("versionCode", 1)
    major, minor, patch, tag, n = m.groups()
    stage = {"alpha": 1, "beta": 2, "rc": 3, None: 9}[tag]
    return ((int(major) * 100 + int(minor)) * 100 + int(patch)) * 1000 + stage * 100 + int(n or 0)

def clean(text):
    text = re.sub(r"\*\*(.+?)\*\*", r"\1", text)      # bold
    text = re.sub(r"(?<!\w)[*_](.+?)[*_](?!\w)", r"\1", text)  # italics
    text = re.sub(r"`([^`]+)`", r"\1", text)           # code
    text = re.sub(r"\[([^\]]+)\]\([^)]+\)", r"\1", text)  # links
    text = re.sub(r"\s+", " ", text).strip()
    # "Bold lead," followed by text -> keep both, but tidy the doubled punctuation.
    text = re.sub(r"([,.:])\s*\1", r"\1", text)
    return text

def notes_from(path):
    with open(path, encoding="utf-8") as f:
        lines = f.read().splitlines()
    notes, in_new, skip, cur = [], False, False, None
    for line in lines:
        if line.startswith("## "):
            in_new = line[3:].strip().lower().startswith("what's new") or line[3:].strip().lower().startswith("what’s new")
            continue
        if not in_new:
            continue
        if line.startswith("### "):
            skip = "under the hood" in line.lower()
            continue
        if skip:
            continue
        m = re.match(r"^[-*]\s+(.*)", line)
        if m:
            if cur: notes.append(cur)
            cur = m.group(1)
        elif cur is not None and line.startswith("  ") and line.strip():
            cur += " " + line.strip()
        else:
            if cur: notes.append(cur)
            cur = None
    if cur: notes.append(cur)
    return [clean(n) for n in notes if clean(n)]

notes = []
if notes_file:
    try:
        notes = notes_from(notes_file)
    except OSError:
        notes = []
if not notes:
    notes = old.get("notes", [])

data = {
    "version": version,
    "versionCode": version_code(version),
    # Release date = when the APK was built (its modification time in the dist folder).
    "date": datetime.date.fromtimestamp(os.path.getmtime(apk_path)).isoformat(),
    "file": "/downloads/" + apk_name,
    "size": int(size),
    "sha256": sha256,
    "minAndroid": old.get("minAndroid", "8.0"),
    "notes": notes,
}
with open(out, "w", encoding="utf-8") as f:
    json.dump(data, f, indent=2, ensure_ascii=False)
    f.write("\n")
print(f"notes:    {len(notes)} bullet(s){' (kept existing)' if not notes_file else ''}")
PY

# Keep the no-JS fallback values in index.html in sync with release.json.
python3 - "$SITE_DIR/index.html" "$RELEASE_JSON" <<'PY'
import json, re, sys
page, rel = sys.argv[1:3]
with open(rel, encoding="utf-8") as f:
    r = json.load(f)
try:
    with open(page, encoding="utf-8") as f:
        html = f.read()
except OSError:
    sys.exit(0)
mb = f"{r['size'] / 1_000_000:.1f} MB"
subs = {
    "data-rel-version": r["version"],
    "data-rel-size": mb,
    "data-rel-sha": r["sha256"],
}
for attr, value in subs.items():
    html = re.sub(rf'(<[^>]*\b{attr}\b[^>]*>)[^<]*(<)', lambda m: m.group(1) + value + m.group(2), html)
html = re.sub(r'(<a[^>]*\bdata-rel-href\b[^>]*\bhref=")[^"]*(")', lambda m: m.group(1) + r["file"] + m.group(2), html)
html = re.sub(r'(<a[^>]*\bhref=")[^"]*("[^>]*\bdata-rel-href\b)', lambda m: m.group(1) + r["file"] + m.group(2), html)
import datetime, html as h
try:
    d = datetime.date.fromisoformat(r["date"])
    nice = f"{d.day} {d.strftime('%B %Y')}"
    html = re.sub(r'<time[^>]*\bdata-rel-date\b[^>]*>[^<]*</time>',
                  lambda m: f'<time data-rel-date datetime="{d.isoformat()}">{nice}</time>', html)
except (KeyError, ValueError):
    pass
if r.get("notes"):
    items = "".join(f"\n        <li>{h.escape(n, quote=False)}</li>" for n in r["notes"])
    html = re.sub(r'(<ul[^>]*\bdata-rel-notes\b[^>]*>).*?(\s*</ul>)', lambda m: m.group(1) + items + m.group(2), html, flags=re.S)
with open(page, "w", encoding="utf-8") as f:
    f.write(html)
PY

echo
echo "Kuantum $VERSION ready for the website"
echo "  apk:      downloads/$APK_NAME"
echo "  size:     $SIZE bytes ($(awk -v s="$SIZE" 'BEGIN{printf "%.1f MB", s/1000000}'))"
echo "  sha256:   $SHA256"
echo "  wrote:    release.json (and refreshed the fallback values in index.html)"
echo
echo "Preview:   python3 -m http.server -d \"$SITE_DIR\" 8000"
echo "Deploy:    cd \"$SITE_DIR\" && npx vercel --prod"
