#!/usr/bin/env bash
# Prepares an Ubuntu 24.04 VM for Kuantum. Safe to re-run.
#
#   sudo ./setup-server.sh <domain>      e.g. kuantum-kunal.centralindia.cloudapp.azure.com
#
# Installs Caddy (HTTPS), creates the `kuantum` system user and its directories, installs the
# systemd unit, enables the firewall and a nightly database backup.
set -euo pipefail
DOMAIN="${1:?usage: sudo ./setup-server.sh <domain>}"
cd "$(dirname "$0")"

export DEBIAN_FRONTEND=noninteractive
if ! command -v caddy >/dev/null; then
    apt-get update -q
    apt-get install -yq debian-keyring debian-archive-keyring apt-transport-https curl gnupg ufw sqlite3
    # Official Caddy repository (https://caddyserver.com/docs/install#debian-ubuntu-raspbian)
    curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/gpg.key' | gpg --dearmor --yes -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg
    curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt' > /etc/apt/sources.list.d/caddy-stable.list
    apt-get update -q
    apt-get install -yq caddy
fi

id kuantum >/dev/null 2>&1 || useradd --system --home-dir /var/lib/kuantum --shell /usr/sbin/nologin kuantum
install -d -o kuantum -g kuantum -m 750 /var/lib/kuantum /var/lib/kuantum/attachments /var/lib/kuantum/backups
install -d -o root -g kuantum -m 750 /etc/kuantum
install -d -o root -g root -m 755 /opt/kuantum

# Keep an existing env file (it may have been edited on the server).
[ -f /etc/kuantum/kuantum.env ] || install -o root -g kuantum -m 640 kuantum.env /etc/kuantum/kuantum.env
# Older env files predate rate limiting: behind Caddy every client would otherwise share 127.0.0.1.
grep -q '^KUANTUM_TRUST_PROXY=' /etc/kuantum/kuantum.env || echo 'KUANTUM_TRUST_PROXY=1' >> /etc/kuantum/kuantum.env
install -o root -g root -m 644 kuantum.service /etc/systemd/system/kuantum.service
sed "s/__DOMAIN__/$DOMAIN/" Caddyfile > /etc/caddy/Caddyfile
if ! out=$(caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile 2>&1); then
    echo "$out" >&2
    exit 1
fi

# Nightly consistent SQLite backup; keeps a week.
cat > /etc/cron.daily/kuantum-backup <<'CRON'
#!/bin/sh
sqlite3 /var/lib/kuantum/kuantum.db ".backup /var/lib/kuantum/backups/kuantum-$(date +%F).db" && \
    chown kuantum:kuantum /var/lib/kuantum/backups/*.db
find /var/lib/kuantum/backups -name 'kuantum-*.db' -mtime +7 -delete
CRON
chmod 755 /etc/cron.daily/kuantum-backup

ufw allow OpenSSH >/dev/null
ufw allow 80,443/tcp >/dev/null
ufw --force enable >/dev/null

systemctl daemon-reload
systemctl enable --quiet kuantum caddy
systemctl reload-or-restart caddy
echo "Server prepared for https://$DOMAIN"
