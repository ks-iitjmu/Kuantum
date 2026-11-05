# Changelog

All notable changes to Kuantum. Versions follow [Semantic Versioning](https://semver.org/);
pre-releases are tagged `-alpha.N` / `-beta.N`.

## 0.1.0-alpha.2 - 2026-11-05

App-only update: the server and wire protocol are unchanged, so alpha.1 servers keep working.
Installs over alpha.1 and keeps your chats.

### Profiles
- **Profile photo, name, about and birthday,** edited from a new *Edit profile* screen (Settings).
  Sign-up now also asks for your name.
- **Shared end-to-end encrypted,** as a message, with everyone you've written to, and sent again
  whenever you edit it. The server never sees it.
- **Names and photos everywhere:** chats, contacts, the chat header, contact profiles and notifications.

### Cleaner app
- **Technical details moved to Settings › Privacy and Security,** which now holds the encryption
  overview, your identity key and server, prekey status, and every contact's safety number with the
  *Mark as verified* switch. Other screens no longer show encryption labels, keys or safety numbers.
- **Loading screen** shows the app icon instead of morphing shapes.
- **Uniform layout:** all tabs share one header; settings, profile and privacy rows use the same
  rounded, segmented groups as the chat list, with icons in Material shapes.
- **Welcome screen:** matching corner shapes; server settings only in development builds.

### Fixes
- **Long-pressing a photo or file** now opens the message menu (reply, copy, delete) instead of
  opening the attachment.
- **Theme picker labels** no longer get cut off.

### Under the hood
- **Database schema v3:** a `profiles` table, migrated automatically on first launch.
- **Push-test key:** the server's push tests generate their RSA key at runtime; no key files are
  kept in the repository.

## 0.1.0-alpha.1 - 2026-11-04

First alpha. Expect breaking changes before 1.0, including to the wire format and database.

### Protocol
- **PQXDH key agreement:** X25519 combined with **ML-KEM-1024**, then HKDF-SHA512, following Signal's specification.
- **Double Ratchet:** AES-256-GCM message keys, skipped-message handling, replay protection,
  and a transactional decrypt that leaves state untouched on any error.
- **Built from basic primitives only:** `ed25519-dalek`, `x25519-dalek`, `ml-kem`, `hkdf`, `hmac`, `sha2`, `aes-gcm`.
- **60-digit safety numbers.**
- **Attachment encryption:** a random key per file, a SHA-256 digest, and size-bucket padding.

### Server
- **Registration and prekeys:** registration, signature-checked prekey uploads, and one-time prekeys that are handed out only once.
- **Messaging:** a WebSocket relay with in-order, at-least-once delivery, an offline queue, and typing indicators.
- **Attachments:** an encrypted blob store with a 1 GiB quota per user and 30-day expiry.
- **Push:** content-free Firebase (FCM) wake-ups for users who are offline.
- **Storage:** embedded SQLite in WAL mode.

### Android app
- **Look:** Kotlin and Jetpack Compose with Material 3 Expressive; light, dark and dynamic colour themes.
- **Screens:**
  - registration
  - chats, contacts and settings
  - chat with replies, read receipts and typing indicators
  - photo and file attachments with a full-screen viewer
  - contact profile with safety-number verification
- **Storage:** an SQLCipher database whose key is sealed by the Android Keystore; attachments stay encrypted at rest.
- **Notifications:** push wake-ups and conversation-style notifications.
- **Size:** 9.9 MB universal APK (minSdk 26).

### Deployment
- **One-command deploy:** to an Ubuntu VM over SSH, or from Azure Cloud Shell when your network blocks SSH.
- **Hosting setup:** Caddy with automatic HTTPS, a sandboxed systemd service, and nightly database backups.

### Known limitations
- **Single device per account:** no linked devices, multi-device sync or backup restore.
- **No groups, voice or video calls.**
- **Attachments are limited to 25 MB** and are processed in memory; videos have no preview.
- **Classical authentication:** identity keys use classical Ed25519 (as in Signal's PQXDH).
  The ratchet's post-compromise recovery uses X25519 only.
- **No rate limiting** on the server yet.
- **Release signing:** the APK is signed with the project's own key, so it isn't on Google Play.
  Builds signed with the earlier debug key must be uninstalled before installing this one.

