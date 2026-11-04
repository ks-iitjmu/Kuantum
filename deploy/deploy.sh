#!/usr/bin/env bash
# Builds and deploys the server over SSH, straight from your PC.
# (If your network blocks SSH, use Azure Cloud Shell instead: see deploy/README.md.)
#
#   deploy/deploy.sh <user>@<domain> [firebase-service-account.json]
set -euo pipefail
TARGET="${1:?usage: deploy/deploy.sh <user>@<domain> [firebase-service-account.json]}"
DOMAIN="${TARGET#*@}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"

"$ROOT/deploy/bundle.sh" "${2:-}"
echo "==> Uploading and installing on $TARGET"
ssh "$TARGET" 'tar xzf - -C ~' < "$ROOT/target/kuantum-deploy.tar.gz"
ssh "$TARGET" "sudo ~/kuantum-deploy/install.sh $DOMAIN && rm -rf ~/kuantum-deploy"
rm -f "$ROOT/target/kuantum-deploy.tar.gz"

echo "==> Checking https://$DOMAIN/health"
for _ in $(seq 1 30); do
    if [ "$(curl -fsS "https://$DOMAIN/health" 2>/dev/null)" = "ok" ]; then
        echo "Deployed: https://$DOMAIN is up with HTTPS."
        exit 0
    fi
    sleep 2
done
echo "The service is running but https://$DOMAIN isn't answering yet; check ports 80/443." >&2
exit 1
