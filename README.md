# Kuantum

Post-quantum end-to-end encrypted chat. Android app (Kotlin + Jetpack Compose, Material 3 Expressive),
protocol and server in Rust, SQLite on both ends.

```
crates/
  protocol/   kuantum-protocol: PQXDH + post-quantum Double Ratchet + sealed sender, from basic primitives only
  server/     Rust relay + prekey directory, embedded SQLite (WAL)
  ffi/        Kotlin bindings for the protocol (UniFFI)
scripts/      build-android.sh: native libraries + Kotlin bindings
deploy/       Azure VM deployment: Caddy (HTTPS) + systemd, one-command deploy.sh
android/      Kotlin + Jetpack Compose app (Material 3 Expressive)
```

## Protocol (`crates/protocol`)

| Layer | Design | Primitives |
|---|---|---|
| Session setup | Signal **PQXDH**: 3–4 × X25519 + **ML-KEM-1024**, HKDF-SHA512 | `x25519-dalek`, `ml-kem`, `hkdf` |
| Messages | Signal **Double Ratchet** with an **ML-KEM-768** step on every DH step: HKDF-SHA256 root chain, HMAC-SHA256 chains, AES-256-GCM | `ml-kem`, `hmac`, `sha2`, `aes-gcm` |
| Metadata | **Sealed sender**: ephemeral X25519 to the recipient's identity key, AES-256-GCM | `x25519-dalek`, `aes-gcm` |
| Attachments | Format 1: one AES-256-GCM blob. Format 2: streamed 64 KiB AES-256-GCM chunks (STREAM) | `aes-gcm`, `sha2` |
| Identity | Ed25519 signs every prekey, converted to X25519 for DH | `ed25519-dalek` |
| Verification | 60-digit safety numbers (SHA-512 × 5200) | `sha2` |
| Hygiene | Secrets zeroized on drop, constant-time comparisons, OS CSPRNG | `zeroize`, `subtle`, `getrandom` |

| Module | Responsibility |
|---|---|
| `crypto.rs` | The only file that touches crypto crates |
| `pqxdh.rs` | Key agreement, prekey bundle format and signature checks |
| `ratchet.rs` | Double Ratchet + KEM ratchet: skipped keys, transactional decrypt, persistence |
| `sealed.rs` | Sealed sender: `seal` / `unseal` |
| `attachment.rs`, `attachment_stream.rs` | Attachment formats 1 (in memory) and 2 (streaming) |
| `account.rs` | Identity + private prekeys; prekey upload format (verified on decode) |
| `session.rs` | `Session::initiate / respond / encrypt / decrypt`; `Envelope` wire format |
| `codec.rs` | Bounds-checked binary encoding |
| `fingerprint.rs` | Safety numbers |

Security properties:

- **Harvest-now-decrypt-later safe.** The root key needs both X25519 and ML-KEM to recover,
  and every ratchet step mixes in the previous root key.
- **Forward secrecy and post-compromise security, also against quantum attackers.** Every DH ratchet
  step also runs an ML-KEM-768 encapsulation, so a compromised session heals after one round trip
  even if X25519 is broken.
- **The server can't forge keys.** Uploads and bundles are signature-checked, and one-time keys
  are deleted only after the first message authenticates.
- **The server doesn't learn who sends a message** when the app uses sealed sender.
- **Limitations:** authentication is classical Ed25519, the same as Signal's PQXDH, and the sealed
  sender layer is classical X25519 (it protects metadata, as Signal's does; contents stay post-quantum).

Performance (release build, desktop CPU): handshake ≈ 0.9 ms, message encrypt+decrypt ≈ 2 µs,
DH + KEM ratchet step ≈ 0.37 ms per direction, sealed sender seal+unseal ≈ 0.1 ms, streaming
attachments ≈ 0.9 GB/s. Overhead per message: 2,331 bytes (58 before the KEM ratchet; the ML-KEM-768
public key and ciphertext are 1,184 + 1,088 bytes), 2,888 bytes for a first (prekey) message,
plus 55 bytes for sealed sender.

### Post-quantum ratchet

Each party advertises an ML-KEM-768 ratchet public key in every message header, next to its X25519
ratchet key. When a party receives the peer's new ratchet key, it decapsulates the ciphertext
addressed to its current KEM key, then generates a fresh KEM key pair, encapsulates to the peer's
advertised KEM key, and mixes both secrets into the root chain:

```text
RK, CKr = HKDF(RK, DH(DHs, DHr_new) || Decaps(KEMs, ct_in))      receiving chain
RK, CKs = HKDF(RK, DH(DHs_new, DHr_new) || ss_out)               (ct_out, ss_out) = Encaps(KEM_pk of peer)
header  = DHs pn n KEM_pk [ct_out]                               authenticated as associated data
```

Every message of a chain repeats the same KEM key and ciphertext, so out-of-order delivery works.
Only the initiator's first chain has no ciphertext (the responder has no ratchet KEM key yet); that
chain is protected by the PQXDH secret. Decryption stays transactional, and the common case (next
message in the current chain) does no KEM work. ML-KEM-768 keeps per-message overhead around 2.3 KB;
PQXDH keeps ML-KEM-1024. Session state and envelopes are version 2: version 1 data fails to decode
(`KuantumException.Malformed`), and the app discards such sessions and sets up new ones.

### Sealed sender

```text
DH         = X25519(ephemeral, IK_B converted to X25519)
key, nonce = HKDF-SHA256(salt = E_pub || IK_B, DH, "Kuantum_SealedSender_v1")
sealed     = 0x01 | E_pub(32) | AES-256-GCM(sender_len(1) sender envelope, ad = 0x01 || E_pub || IK_B)
```

The server only sees the recipient (and the access key that lets the sender reach them). There is no
server-signed sender certificate: the recipient authenticates the claimed sender itself, because a
normal envelope only decrypts with the session shared with that sender, and for a prekey envelope the
app compares the PQXDH identity key with the one stored for that username.

### Attachment format 2 (streaming)

```text
blob    = 0x02 || AES-256-GCM(key, nonce_i, chunk_i, ad = "Kuantum_Attachment_v2") for each chunk
chunk_i = 64 KiB of padded plaintext (the last one 1..=64 KiB); padding uses format 1's ~5% buckets
nonce_i = 0x000000 || i (u64, big-endian) || 0x01 for the last chunk, else 0x00
digest  = SHA-256(blob), computed incrementally
```

The per-file key, the digest and the real size travel in the encrypted message. The counter detects
reordering, the last-chunk flag detects truncation and extension, and the real size fixes the
expected blob length. Each chunk is authenticated before its plaintext is released; `finish()`
confirms the blob was complete and matches the digest. Format 1 (`encryptAttachment`) is unchanged.

```sh
cargo test -p kuantum-protocol
cargo run --release -p kuantum-protocol --example bench
```

## Kotlin bindings (`crates/ffi`)

UniFFI exposes the protocol to Kotlin as package `app.kuantum.crypto`:

| Kotlin | Purpose |
|---|---|
| `KuantumAccount.create(100)` / `.fromBytes(b)` | Identity + prekeys; `preKeyUpload()`, `topUpUpload(n, m)`, `rotateSignedPreKey()`, `toBytes()` |
| `KuantumSession.initiate(account, bundle)` / `.fromBytes(b)` | `encrypt(bytes)`, `decrypt(envelope)`, `remoteIdentityKey()`, `toBytes()` |
| `respond(account, envelope)` | First message from a new contact → `IncomingSession(session, plaintext)` |
| `sealSender(sender, recipientIdentityKey, envelope)` / `unsealSender(account, sealed)` | Sealed sender → `SealedContent(sender, envelope)` |
| `AttachmentEncryptor()`: `update(bytes)`, `finish()` | Streaming attachment encryption → `StreamedAttachment(tail, key, digest, size)` |
| `AttachmentDecryptor(key, digest, size)`: `update(bytes)`, `finish()` | Streaming decryption; discard the output if `finish()` throws |
| `encryptAttachment`, `decryptAttachment` | Attachment format 1 (in memory) |
| `isPrekeyEnvelope`, `prekeyEnvelopeIdentity`, `safetyNumber`, `attachmentChunkSize` | Helpers |

All values cross as `ByteArray` in the protocol's wire formats, and every object is thread-safe.
After any state-changing call, persist `toBytes()` encrypted with an Android Keystore key.

```sh
scripts/build-android.sh      # → target/android/jniLibs/<abi>/libkuantum_ffi.so + target/android/kotlin/
```

The script builds arm64-v8a, armeabi-v7a and x86_64 (for the emulator) with minSdk 26 and 16 KB page alignment.
The arm64 library is about 660 KB. The generated Kotlin code needs `net.java.dev.jna:jna:<ver>@aar`.

## Server (`crates/server`)

A prekey directory plus a store-and-forward relay. It never sees plaintext or private keys, and for
sealed-sender messages not even the sender.
It is built on axum + tokio, with SQLite embedded in WAL mode (a single file, no separate database process).
The release binary is about 4 MB.

```sh
KUANTUM_ADDR=0.0.0.0:8080 KUANTUM_DB=kuantum.db cargo run --release -p kuantum-server
cargo test -p kuantum-server     # end-to-end: real server, HTTP + WebSocket clients, real sessions
```

Auth is HTTP Basic with a random password of 32 or more characters, generated by the app. Only its SHA-256 is stored.

| Method | Path | Body / response |
|---|---|---|
| POST | `/v1/register` | JSON `{username, password}` → 201 / 409 taken |
| PUT | `/v1/keys` | `PreKeyUpload` bytes, replaces all keys (signatures verified) → 204 |
| POST | `/v1/keys` | `PreKeyUpload` bytes, adds one-time keys (same identity) → 204 |
| GET | `/v1/keys/count` | JSON `{one_time, kem_one_time}`; top up when low |
| GET | `/v1/users/{username}/keys` | `PreKeyBundle` bytes; one-time keys are deleted atomically |
| POST | `/v1/attachments` | encrypted blob (≤ 110 MiB, streamed to disk) → JSON `{id}` (1 GiB quota per user, 30-day expiry); 413 too large |
| GET | `/v1/attachments/{id}` | the encrypted blob (streamed, with `Content-Length`) |
| PUT / DELETE | `/v1/push-token` | JSON `{token}`: the device's FCM token for wake-ups |
| PUT | `/v1/access-key` | JSON `{"key": "<standard base64 of 16 random bytes>"}` → 204 (400 if not 16 bytes) |
| PUT | `/v1/presence/active` | JSON `{"active": true\|false}` (app in foreground) → 204 |
| PUT | `/v1/presence/settings` | JSON `{"visible": true\|false}` (default visible) → 204 |
| DELETE | `/v1/account` | 204; also removes the access key and presence data |
| GET | `/v1/ws` | WebSocket, binary frames (see `crates/server/src/frames.rs`) |

Unauthenticated routes, gated by the **target** user's access key in header `X-Access-Key`
(standard base64 of the 16 bytes):

| Method | Path | Body / response |
|---|---|---|
| POST | `/v1/sealed/{username}[?ephemeral=true]` | raw sealed bytes (≤ 128 KiB + 1 KiB) → 200 JSON `{"serverId": i64, "sentAtMs": i64}` (`serverId` 0 when ephemeral); 401 unknown user / no access key / wrong key (identical); 413 too large; 429; 507 recipient queue full |
| GET | `/v1/presence/{username}` | 200 JSON `{"online": bool, "lastSeenMs": i64 \| null}`; 404 unknown user / no access key / wrong key / presence hidden (identical); 429 |

**Access keys** are 16 random bytes each user picks and shares with contacts inside end-to-end
encrypted messages; the server stores only their SHA-256 and compares in constant time. They keep
strangers from sending sealed messages (spam) or watching presence, like Signal's unidentified
access keys. **Sealed messages** are queued, pushed and delivered exactly like normal ones, but the
`MESSAGE` frame's sender is empty and its payload is the sealed message (open it with `unsealSender`).
The server never parses it. Ephemeral sealed messages (typing indicators) are delivered live only.

**Presence:** a user is online while they have a live WebSocket *and* last reported `active: true`.
When `active` goes from true to false, or the last WebSocket of an active user closes, the server
records `lastSeenMs` (persisted) and clears `active` (in memory).

**Rate limits** (token buckets in memory, idle buckets swept every minute). HTTP answers 429 with
`Retry-After` (seconds); a WebSocket `SEND` over the limit gets `ERROR` code 5 (`RateLimited`).

| What | Key | Limit |
|---|---|---|
| `POST /v1/register` | client IP | 10 per hour (burst 10) |
| `GET /v1/users/{username}/keys` | account | 30 per minute |
| `POST /v1/attachments` | account | 30 per minute |
| `POST /v1/sealed/{username}` | client IP | 30 per second (burst 120) |
| `GET /v1/presence/{username}` | client IP | 120 per minute |
| WebSocket `SEND` | account | 30 per second (burst 120) |

The client IP is the TCP peer address. Behind a reverse proxy, set `KUANTUM_TRUST_PROXY=1` to use the
**last** `X-Forwarded-For` entry instead (the address the proxy itself saw); leave it unset when the
server is reachable directly, or clients could choose their own IP.

WebSocket `ERROR` codes: 1 unknown recipient, 2 too large, 3 queue full, 4 malformed, 5 rate limited.

WebSocket delivery:

- **At-least-once, in order.** Queued messages are deleted only after the client sends `ACK`.
  The app must therefore skip server ids it has already processed.
- **`QUEUE_EMPTY`** is sent once the backlog has been delivered.
- **The ephemeral flag** (for typing indicators) delivers live and never stores.
- **One connection per user.** A new connection replaces the old one.
- **Limits:** 128 KiB per envelope, 10,000 queued messages per user, 30-day retention.

Deployment: see [deploy/README.md](deploy/README.md). It runs on an Azure VM behind Caddy (automatic HTTPS / `wss://`) as a sandboxed systemd service.

## Android app (`android/`)

Kotlin + Jetpack Compose, Material 3 Expressive (`material3 1.5`), minSdk 26.
Gradle builds the Rust library and its Kotlin bindings automatically (the `buildRust` task).
The universal release APK is about 10 MB, mostly SQLCipher's native library stored uncompressed for each CPU type. A per-device download from Play is about 4–5 MB.

| Screen | Highlights |
|---|---|
| Loading | App icon springs in, "Made with ♥ by Kunal Sharma" |
| Welcome | Name and username; generates keys on the phone, registers, uploads prekeys |
| Chats / Contacts | Segmented list, profile photos, unread badges, ticks, typing; search across all messages |
| Chat | Paged history, grouped bubbles, reactions, swipe to reply, voice messages, links, in-chat search, online / last seen, blurred long-press menu |
| Contact profile | Photo (tap for full screen), name, about, birthday |
| Settings | Profile card, connected toggle-button theme picker, dynamic colour, delete account |
| Edit profile | Photo (square-cropped, 640 px, ≤ 80 KB), name, about, birthday picker |
| Privacy and Security | Last-seen switch, safety numbers with QR show/scan and *mark as verified*, identity key, server, prekeys, how it works |

Profiles travel end-to-end encrypted as a `profile` payload inside a normal envelope. They're sent to
every contact you've written to, and again whenever you change your profile, and they're marked as
delivered only once the server confirms. The server can't tell them apart from messages.

Under the hood:

- **Storage:** the message database is encrypted with SQLCipher 4 (AES-256, per-page HMAC) in WAL mode.
  Its random 256-bit key is sealed by an Android Keystore AES-256-GCM key and passed in raw-key form,
  which skips PBKDF2 because the key is already random. Account and session state are additionally
  sealed by the Keystore key. An unencrypted database from an older build is encrypted in place on
  first launch (`sqlcipher_export`). Deleting the account destroys both the database and its key.
- **Delivery:** the WebSocket reconnects automatically. Messages written offline are sent on reconnect.
  To contacts who have shared their access key (inside their encrypted profile), every envelope is
  sent sealed: wrapped for their identity key and posted to `/v1/sealed/{username}` without logging in.
- **Receipts, reactions and typing** travel encrypted like messages. Receipts, reactions and profile
  updates wait in an outbox table until the server confirms them.
- **Reads:** the database exposes Flows that re-run only when a write touches what they show (each
  write names the keys it invalidates: the chat list, one chat's messages, one contact, ...).
  Chats load 60 messages at a time.
- **Voice messages:** AAC in MP4, 64 kbit/s mono, with 48 loudness samples for the waveform; played
  from decrypted memory through a `MediaDataSource`, never written to disk decrypted.
- **Key maintenance:** one-time prekeys are topped up below 20, and the signed prekey rotates weekly.

### Run it locally

```sh
cargo run --release -p kuantum-server                      # terminal 1: server on :8080
adb reverse tcp:8080 tcp:8080                              # emulator / USB phone -> PC
cd android && ./gradlew :app:installDebug                  # or press Run in Android Studio
cargo run --release -p kuantum-server --example echo_bot -- imogen http://127.0.0.1:8080 --greet <your-username>
```

The echo bot is a second user that replies to everything, with receipts and typing indicators.

## Push notifications (FCM)

The design is the same as Signal's. A push says only `{"type":"wake"}`, with no sender and no content.
On receiving it, the phone connects, downloads its queue, decrypts locally and shows the notification itself.

- **Server side.** When a message is queued for a user with no live connection, the server sends one
  high-priority FCM data message (coalesced to at most one per 10 s per user). Tokens that FCM reports as
  `UNREGISTERED` are deleted.
- **App side.** Twenty seconds after the app goes to the background, it closes its WebSocket, so the server
  pushes instead of queueing to a frozen process. Without Firebase configured, it stays connected as before.

Setup (one Firebase project; push stays off until both files exist):

1. Go to [console.firebase.google.com](https://console.firebase.google.com) and choose **Add project**.
2. Choose **Add app → Android**, with package name `app.kuantum`.
   Download `google-services.json` and save it as `android/app/google-services.json`.
3. Go to **Project settings → Service accounts → Generate new private key**.
   Keep this JSON on the server only and never commit it.
4. Start the server with it:
   ```sh
   KUANTUM_FCM_CREDENTIALS=/path/to/service-account.json cargo run --release -p kuantum-server
   ```
   The log says `push notifications enabled (Firebase project …)`.
   Keep the key outside the repo, e.g. `~/.config/kuantum/firebase-service-account.json` with mode `600`.
5. Rebuild the app. The emulator must use a "Google Play" system image.

The app uses FCM's `register()` / `onRegistered()` token API, which firebase-messaging 26 makes opt-in
(the `firebase_messaging_installation_id_enabled` flag in `AndroidManifest.xml`).
I verified it end to end on an emulator through project `kuantum-kunal`, including a cold start
where the push launched the app process, and the per-chat notification stacking unread messages.

## Attachments (photos and files)

Attachments are end-to-end encrypted with the same design as Signal's:

1. **Encrypt on the phone.** In `kuantum-protocol::attachment`, the plaintext is padded to a size bucket
   (about 5% apart, hiding the exact size) and encrypted with **AES-256-GCM under a fresh random key**.
   The blob is `nonce ‖ ciphertext`, with digest `SHA-256(blob)`.
2. **Upload.** The app uploads only the blob and gets back a random 128-bit id. The server stores opaque bytes on disk.
3. **Share the key in the message.** The id, key, digest, real size, MIME type, file name and a 48 px
   preview travel inside the end-to-end encrypted message.
4. **Download and verify.** The recipient downloads the blob and checks the digest and the GCM tag.
   The blob stays encrypted on the phone (`files/attachments/`); its key is in the SQLCipher database.
   It is decrypted only in memory for display.
5. **Opening in another app** writes a temporary decrypted copy to `cache/open/`, shared through
   `FileProvider`. These copies are removed on the next start.

Photos are re-encoded like WhatsApp does: the longest side becomes 1600 px, JPEG quality 82, EXIF rotation applied.
Photos up to 15 MB and other files up to 2 MB download automatically; larger ones download on tap.
Interrupted uploads and downloads resume on reconnect.

Large files use attachment format 2 (see the protocol section): the phone encrypts and decrypts them in
64 KiB chunks, so neither side holds the whole file in memory. The server accepts blobs up to 110 MiB
(100 MiB files plus chunk tags and padding) and streams them to and from disk.

Server: `KUANTUM_ATTACHMENTS=/path/to/dir` (default `./attachments`).
