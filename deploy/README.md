# Deploying Kuantum on Azure (Azure for Students)

The finished setup:

- A **Standard_B1s** Ubuntu 24.04 VM in **Central India (Pune)**, about 25–40 ms from most of India.
- **Caddy** in front, which gets and renews a free Let's Encrypt HTTPS certificate.
- The Kuantum server as a sandboxed **systemd** service: it restarts on crashes and reboots,
  and backs up its database nightly.

The server is a single ~9 MB binary using ~20 MB of RAM, so B1s (1 vCPU, 1 GiB) has plenty of headroom.

## 1. Create an SSH key (once, on your PC)

```sh
ssh-keygen -t ed25519 -C "kuantum"      # press Enter to accept the defaults
cat ~/.ssh/id_ed25519.pub               # you'll paste this into Azure
```

## 2. Create the VM in the Azure portal

Go to [portal.azure.com](https://portal.azure.com), then **Create a resource → Virtual machine**.

| Tab | Setting | Value |
|---|---|---|
| Basics | Subscription | **Azure for Students** |
| | Resource group | Create new: `kuantum-rg` |
| | Virtual machine name | `kuantum-vm` |
| | Region | **(Asia Pacific) Central India** (if it's blocked for your subscription, use South India) |
| | Availability options | No infrastructure redundancy required |
| | Security type | Standard |
| | Image | **Ubuntu Server 24.04 LTS – x64 Gen2** |
| | Size | **Standard_B1s** (marked *free services eligible*) |
| | Authentication type | SSH public key |
| | Username | `kunal` |
| | SSH public key source | Use existing public key → paste `~/.ssh/id_ed25519.pub` |
| | Public inbound ports | Allow selected ports: **SSH (22), HTTP (80), HTTPS (443)** |
| Disks | OS disk type | Premium SSD (the free tier covers 64 GiB P6 disks; pick **64 GiB**) |
| Networking | Public IP | (new) — keep the default |
| | Delete public IP and NIC when VM is deleted | ✓ |
| Management | Auto-shutdown | **Off** (a chat server has to stay up) |

Then choose **Review + create → Create**. It takes about a minute.

**After it's created:**

1. **Give it a free domain name.** Go to VM → **Overview** → *DNS name: Not configured* → click it →
   set **DNS name label** to `kuantum-kunal` → **Save**.
   Your server is now `kuantum-kunal.indiasouthcentral.cloudapp.azure.com`.
2. **Lock down SSH.** Go to VM → **Networking** → rule *SSH* → set **Source** to **My IP address** → Save.
   Only your network can then attempt to log in.

<details>
<summary>Same thing with the Azure CLI instead of the portal</summary>

```sh
az login
az group create -n kuantum-rg -l centralindia
az vm create -g kuantum-rg -n kuantum-vm \
  --image Canonical:ubuntu-24_04-lts:server:latest --size Standard_B1s \
  --admin-username kunal --ssh-key-values ~/.ssh/id_ed25519.pub \
  --public-ip-sku Standard --public-ip-address-dns-name kuantum-kunal \
  --os-disk-size-gb 64
az vm open-port -g kuantum-rg -n kuantum-vm --port 80,443 --priority 1010
```
</details>

## 3. Deploy (one command, from the project root)

```sh
deploy/deploy.sh azureuser@kuantum-kunal.indiasouthcentral.cloudapp.azure.com ~/.config/kuantum/firebase-service-account.json
```

This command:
1. builds the server
2. checks it will run on Ubuntu 24.04
3. uploads it
4. prepares the VM (`setup-server.sh`: Caddy, a dedicated `kuantum` user, firewall, backups)
5. installs the Firebase key readable only by the service, and deletes the uploaded copy
6. restarts the service
7. waits until `https://…/health` answers

The first run takes about a minute while Caddy obtains the certificate.

For later updates, run the same command. The Firebase key argument can be left off once it's installed.

## 3b. Deploy from Azure Cloud Shell (if your network blocks SSH)

Some campus networks drop SSH entirely. Cloud Shell runs inside Azure, so only HTTPS is needed from your PC.

1. **On your PC**, build the bundle. It includes the Firebase key, so it goes straight to Azure:
   ```sh
   deploy/bundle.sh ~/.config/kuantum/firebase-service-account.json
   ```
   This creates `target/kuantum-deploy.tar.gz` (about 4 MB).
2. **In the portal**, click the **Cloud Shell** icon (`>_`, top bar) and choose **Bash**.
   If asked about storage, *No storage account required* is fine.
3. **Upload the bundle:** in Cloud Shell choose **Manage files → Upload** and pick `target/kuantum-deploy.tar.gz`.
   Then delete the local copy: `rm target/kuantum-deploy.tar.gz`.
4. **In Cloud Shell, run:**
   ```sh
   tar xzf kuantum-deploy.tar.gz && rm kuantum-deploy.tar.gz && ./kuantum-deploy/cloudshell-deploy.sh
   ```

The script:
- gives Cloud Shell its own SSH key, authorised through the Azure VM agent (your PC's key never leaves your PC)
- opens SSH for Cloud Shell's IP only
- installs the server
- removes the temporary rule and the Firebase key from Cloud Shell
- waits for HTTPS

If you changed the resource group or VM name, set `KUANTUM_RG=…` / `KUANTUM_VM=…` before running it.
To update later, repeat steps 1–4.

## 4. Point the app at it

`android/gradle.properties` already contains:

```properties
kuantum.server=https://kuantum-kunal.indiasouthcentral.cloudapp.azure.com
```

If you chose a different DNS label, change it there. Then build:

```sh
cd android && ./gradlew :app:assembleRelease   # app/build/outputs/apk/release/app-release.apk
```

Install it on any phone. It now works anywhere, not just on your PC's network.

## Operating the server

| Task | Command (on the VM: `ssh azureuser@kuantum-kunal.indiasouthcentral.cloudapp.azure.com`) |
|---|---|
| Live logs | `journalctl -u kuantum -f` |
| Status | `systemctl status kuantum caddy` |
| Restart | `sudo systemctl restart kuantum` |
| Settings | `sudo nano /etc/kuantum/kuantum.env`, then restart |
| Backups | `/var/lib/kuantum/backups/` (daily, kept 7 days) |
| Data | `/var/lib/kuantum/` (database + encrypted attachment blobs) |

## Security notes

- **The server is never exposed directly.** It listens only on `127.0.0.1:8080`; Caddy is the only public entry
  (ports 80/443), and the VM firewall (`ufw`) and Azure's network security group both block everything else.
- **Rate limits see the real client.** Every request reaches the server from Caddy on `127.0.0.1`, so
  `kuantum.env` sets `KUANTUM_TRUST_PROXY=1`: the server then takes the client IP for its per-IP rate
  limits from the last `X-Forwarded-For` entry, which Caddy writes. (`setup-server.sh` adds the line to an
  existing env file that lacks it.) Never set it on a server that is reachable without the proxy, since
  clients could then pick their own IP. Caddy accepts request bodies up to 120 MB, matching the server's
  110 MiB attachment limit.
- **The service is sandboxed.** It runs as an unprivileged `kuantum` user. systemd sandboxing (`ProtectSystem=strict`,
  no capabilities, `MemoryDenyWriteExecute`, …) limits it to writing `/var/lib/kuantum` only.
- **A server compromise exposes no message content.** It reveals when users are active and, for
  messages not sent with sealed sender, who talks to whom, but message contents and attachments are
  end-to-end encrypted.
- **Cost:** B1s and a 64 GiB P6 disk are covered by the free tier for 12 months.
  The public IP may use a few dollars a month of your student credit.
  Check **Cost Management** in the portal.
