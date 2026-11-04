#!/usr/bin/env bash
# Runs ON THE VM as root, from an unpacked bundle: prepares the VM, installs the server binary
# (and the Firebase key if the bundle has one), and restarts the service.
#
#   sudo ./install.sh <domain>
set -euo pipefail
DOMAIN="${1:?usage: sudo ./install.sh <domain>}"
cd "$(dirname "$0")"

./setup-server.sh "$DOMAIN"

if [ -f firebase.json ]; then
    install -o root -g kuantum -m 640 firebase.json /etc/kuantum/firebase-service-account.json
    shred -u firebase.json
    echo "Firebase key installed"
fi

install -o root -g root -m 755 kuantum-server /opt/kuantum/kuantum-server.new
mv -f /opt/kuantum/kuantum-server.new /opt/kuantum/kuantum-server
systemctl restart kuantum
sleep 1
if ! systemctl is-active --quiet kuantum; then
    journalctl -u kuantum -n 20 --no-pager
    exit 1
fi
journalctl -u kuantum -n 3 --no-pager -o cat
