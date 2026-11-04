#!/usr/bin/env bash
# Deploys Kuantum from Azure Cloud Shell, for networks that block SSH from your PC.
#
#   tar xzf kuantum-deploy.tar.gz && ./kuantum-deploy/cloudshell-deploy.sh
#
# Cloud Shell gets its own SSH key (authorised through the Azure VM agent), and SSH is opened
# for this Cloud Shell's IP only while the deploy runs.
set -euo pipefail
RG="${KUANTUM_RG:-kuantum-kunal_group}"
VM="${KUANTUM_VM:-kuantum-kunal}"
VM_USER="${KUANTUM_USER:-azureuser}"
HERE="$(cd "$(dirname "$0")" && pwd)"

DOMAIN=$(az vm show -d -g "$RG" -n "$VM" --query fqdns -o tsv)
[ -n "$DOMAIN" ] || { echo "VM $VM has no DNS name label (Overview → DNS name)." >&2; exit 1; }
TARGET="$VM_USER@$DOMAIN"
echo "==> Deploying to $TARGET"

echo "==> Authorising this Cloud Shell's SSH key on the VM"
[ -f ~/.ssh/id_ed25519 ] || ssh-keygen -t ed25519 -N "" -f ~/.ssh/id_ed25519 -q -C "cloudshell-kuantum"
PUB=$(cat ~/.ssh/id_ed25519.pub)
az vm run-command invoke -g "$RG" -n "$VM" --command-id RunShellScript -o none --scripts \
    "f=/home/$VM_USER/.ssh/authorized_keys; grep -qxF '$PUB' \$f || echo '$PUB' >> \$f"

echo "==> Opening SSH for this Cloud Shell only"
NIC=$(az vm show -g "$RG" -n "$VM" --query 'networkProfile.networkInterfaces[0].id' -o tsv)
NSG=$(az network nic show --ids "$NIC" --query 'networkSecurityGroup.id' -o tsv)
[ -n "$NSG" ] || { echo "No network security group on the VM's NIC." >&2; exit 1; }
NSG_RG=$(echo "$NSG" | cut -d/ -f5)
NSG_NAME="${NSG##*/}"
MY_IP=$(curl -fsS https://api.ipify.org)
az network nsg rule create -g "$NSG_RG" --nsg-name "$NSG_NAME" -n CloudShellDeploy --priority 4000 \
    --source-address-prefixes "$MY_IP/32" --destination-port-ranges 22 --protocol Tcp --access Allow -o none
cleanup() {
    echo "==> Closing the temporary SSH rule"
    az network nsg rule delete -g "$NSG_RG" --nsg-name "$NSG_NAME" -n CloudShellDeploy -o none || true
    rm -f "$HERE/firebase.json"
}
trap cleanup EXIT

SSH=(ssh -o StrictHostKeyChecking=accept-new -o ConnectTimeout=15)
for _ in $(seq 1 12); do "${SSH[@]}" "$TARGET" true 2>/dev/null && break; sleep 5; done

echo "==> Uploading and installing"
tar czf - -C "$HERE" . | "${SSH[@]}" "$TARGET" 'rm -rf ~/kuantum-deploy && mkdir -p ~/kuantum-deploy && tar xzf - -C ~/kuantum-deploy'
"${SSH[@]}" "$TARGET" "sudo ~/kuantum-deploy/install.sh $DOMAIN && rm -rf ~/kuantum-deploy"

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
