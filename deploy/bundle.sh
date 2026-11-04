#!/usr/bin/env bash
# Builds the server and packs everything the VM needs into target/kuantum-deploy.tar.gz.
#
#   deploy/bundle.sh [firebase-service-account.json]
#
# Used directly for Azure Cloud Shell deploys (upload the archive there), and by deploy.sh.
set -euo pipefail
FCM_KEY="${1:-}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BIN="$ROOT/target/release/kuantum-server"
STAGE="$ROOT/target/kuantum-deploy"
OUT="$ROOT/target/kuantum-deploy.tar.gz"

echo "==> Building the server"
(cd "$ROOT" && cargo build --release -p kuantum-server --bin kuantum-server)

# The VM runs Ubuntu 24.04 (glibc 2.39); refuse a binary that needs a newer glibc.
NEEDED=$(objdump -T "$BIN" | grep -oE 'GLIBC_[0-9]+\.[0-9]+' | sort -t. -k2 -n -u | tail -1)
if [ "$(printf '%s\nGLIBC_2.39\n' "$NEEDED" | sort -t. -k2 -n | tail -1)" != "GLIBC_2.39" ]; then
    echo "Binary needs $NEEDED but Ubuntu 24.04 has GLIBC_2.39" >&2
    exit 1
fi

rm -rf "$STAGE"
mkdir -p "$STAGE"
cp "$BIN" "$ROOT"/deploy/{install.sh,setup-server.sh,cloudshell-deploy.sh,kuantum.service,kuantum.env,Caddyfile} "$STAGE/"
[ -n "$FCM_KEY" ] && install -m 600 "$FCM_KEY" "$STAGE/firebase.json"
umask 077 # the archive may contain the Firebase key
tar czf "$OUT" -C "$ROOT/target" kuantum-deploy
rm -rf "$STAGE"
echo "==> $OUT ($(du -h "$OUT" | cut -f1))"
[ -n "$FCM_KEY" ] && echo "    Contains your Firebase key: delete it after uploading (rm $OUT)."
true
