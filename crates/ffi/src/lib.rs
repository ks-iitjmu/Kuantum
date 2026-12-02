//! Kotlin-facing API for the Kuantum protocol, generated with UniFFI.
//!
//! Everything crosses the boundary as bytes in the protocol's own wire formats, so Kotlin never
//! handles key material piecemeal. Objects are thread-safe and can be shared between coroutines.
//!
//! Persistence contract: after any call that changes state (`encrypt`, `decrypt`, `respond`,
//! `top_up_upload`, key rotation), save `to_bytes()` of every object involved. Encrypt the bytes
//! with an Android Keystore key before writing them to disk.
//!
//! Sessions and envelopes from before the post-quantum ratchet (format version 1) fail with
//! `KuantumError::Malformed` (Kotlin: `KuantumException.Malformed`): delete such a session and
//! set up a new one with a fresh bundle.

use std::sync::{Arc, Mutex, MutexGuard};

use kuantum_protocol as kp;

uniffi::setup_scaffolding!();

#[derive(Debug, thiserror::Error, uniffi::Error)]
#[uniffi(flat_error)]
pub enum KuantumError {
    #[error("invalid signature: {0}")]
    InvalidSignature(String),
    #[error("invalid public key")]
    InvalidKey,
    #[error("malformed input: {0}")]
    Malformed(String),
    #[error("message authentication failed")]
    DecryptionFailed,
    #[error("too many skipped messages")]
    TooManySkipped,
    #[error("unknown or already used prekey")]
    UnknownPreKey,
    #[error("cannot send before receiving the first message")]
    NotReadyToSend,
    #[error("message belongs to a different session")]
    WrongSession,
}

impl From<kp::Error> for KuantumError {
    fn from(e: kp::Error) -> Self {
        match e {
            kp::Error::InvalidSignature(what) => Self::InvalidSignature(what.into()),
            kp::Error::InvalidKey => Self::InvalidKey,
            kp::Error::Decode(what) => Self::Malformed(what.into()),
            kp::Error::DecryptionFailed => Self::DecryptionFailed,
            kp::Error::TooManySkipped => Self::TooManySkipped,
            kp::Error::UnknownPreKey | kp::Error::PreKeyMismatch => Self::UnknownPreKey,
            kp::Error::NotReadyToSend => Self::NotReadyToSend,
            kp::Error::WrongSession => Self::WrongSession,
        }
    }
}

type Result<T> = std::result::Result<T, KuantumError>;

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

// ---------------------------------------------------------------------------------------------

/// The user's identity key and private prekeys. One per installation.
#[derive(uniffi::Object)]
pub struct KuantumAccount(Mutex<kp::Account>);

#[uniffi::export]
impl KuantumAccount {
    /// New identity with `one_time_keys` one-time prekeys of each kind (100 is a good default).
    #[uniffi::constructor]
    pub fn create(one_time_keys: u32) -> Arc<Self> {
        Arc::new(Self(Mutex::new(kp::Account::create(one_time_keys))))
    }

    #[uniffi::constructor]
    pub fn from_bytes(bytes: Vec<u8>) -> Result<Arc<Self>> {
        Ok(Arc::new(Self(Mutex::new(kp::Account::from_bytes(&bytes)?))))
    }

    pub fn to_bytes(&self) -> Vec<u8> {
        lock(&self.0).to_bytes().to_vec()
    }

    /// Ed25519 public identity key (32 bytes).
    pub fn identity_key(&self) -> Vec<u8> {
        lock(&self.0).identity_key().to_vec()
    }

    /// Body for `PUT /v1/keys` (registration / reinstall).
    pub fn pre_key_upload(&self) -> Vec<u8> {
        lock(&self.0).pre_key_upload().encode()
    }

    /// Generates fresh one-time keys and returns the body for `POST /v1/keys`.
    /// Persist the account afterwards.
    pub fn top_up_upload(&self, one_time_keys: u32, kem_one_time_keys: u32) -> Vec<u8> {
        let mut account = lock(&self.0);
        let one_time_pre_keys = account.generate_one_time_pre_keys(one_time_keys);
        let one_time_kem_pre_keys = account.generate_one_time_kem_pre_keys(kem_one_time_keys);
        kp::PreKeyUpload { one_time_pre_keys, one_time_kem_pre_keys, ..account.pre_key_upload() }.encode()
    }

    /// Weekly: new signed prekey. Returns the body for `POST /v1/keys`. Persist the account afterwards.
    pub fn rotate_signed_pre_key(&self) -> Vec<u8> {
        let mut account = lock(&self.0);
        account.rotate_signed_pre_key();
        kp::PreKeyUpload { one_time_pre_keys: vec![], one_time_kem_pre_keys: vec![], ..account.pre_key_upload() }
            .encode()
    }

    /// Forget old signed prekeys (keep about a month for delayed messages).
    pub fn prune_signed_pre_keys(&self, max_age_secs: u64) {
        lock(&self.0).prune_signed_pre_keys(max_age_secs);
    }
}

// ---------------------------------------------------------------------------------------------

/// One end-to-end encrypted conversation with one contact.
#[derive(uniffi::Object)]
pub struct KuantumSession(Mutex<kp::Session>);

#[derive(uniffi::Record)]
pub struct IncomingSession {
    pub session: Arc<KuantumSession>,
    pub plaintext: Vec<u8>,
}

#[uniffi::export]
impl KuantumSession {
    /// Start a conversation from a bundle fetched from `GET /v1/users/{username}/keys`.
    /// Verifies the bundle's signatures.
    #[uniffi::constructor]
    pub fn initiate(account: Arc<KuantumAccount>, bundle: Vec<u8>) -> Result<Arc<Self>> {
        let bundle = kp::PreKeyBundle::decode(&bundle)?;
        let session = kp::Session::initiate(&lock(&account.0), &bundle)?;
        Ok(Arc::new(Self(Mutex::new(session))))
    }

    #[uniffi::constructor]
    pub fn from_bytes(bytes: Vec<u8>) -> Result<Arc<Self>> {
        Ok(Arc::new(Self(Mutex::new(kp::Session::from_bytes(&bytes)?))))
    }

    pub fn to_bytes(&self) -> Vec<u8> {
        lock(&self.0).to_bytes().to_vec()
    }

    pub fn remote_identity_key(&self) -> Vec<u8> {
        lock(&self.0).remote_identity_key().to_vec()
    }

    /// Returns an encoded envelope ready to put in a SEND frame.
    pub fn encrypt(&self, plaintext: Vec<u8>) -> Result<Vec<u8>> {
        Ok(lock(&self.0).encrypt(&plaintext)?.encode())
    }

    /// Fails without changing state if the envelope is forged, replayed or malformed.
    pub fn decrypt(&self, envelope: Vec<u8>) -> Result<Vec<u8>> {
        let envelope = kp::Envelope::decode(&envelope)?;
        Ok(lock(&self.0).decrypt(&envelope)?)
    }
}

/// Bob's side: the first message from someone with no existing session (`is_prekey_envelope`).
/// Consumes the one-time prekeys it used, so persist the account afterwards.
#[uniffi::export]
pub fn respond(account: Arc<KuantumAccount>, envelope: Vec<u8>) -> Result<IncomingSession> {
    let envelope = kp::Envelope::decode(&envelope)?;
    let (session, plaintext) = kp::Session::respond(&mut lock(&account.0), &envelope)?;
    Ok(IncomingSession { session: Arc::new(KuantumSession(Mutex::new(session))), plaintext })
}

/// True if this envelope carries a PQXDH handshake (it may start a new session).
#[uniffi::export]
pub fn is_prekey_envelope(envelope: Vec<u8>) -> Result<bool> {
    Ok(kp::Envelope::decode(&envelope)?.is_prekey())
}

/// The sender's identity key inside a prekey envelope, to compare with a stored contact key.
#[uniffi::export]
pub fn prekey_envelope_identity(envelope: Vec<u8>) -> Result<Option<Vec<u8>>> {
    Ok(kp::Envelope::decode(&envelope)?.pqxdh.map(|h| h.identity_key.to_vec()))
}

/// An attachment encrypted with a fresh random key. Upload `blob`; send `key`, `digest` and the
/// original size inside the end-to-end encrypted message.
#[derive(uniffi::Record)]
pub struct EncryptedAttachment {
    pub blob: Vec<u8>,
    pub key: Vec<u8>,
    pub digest: Vec<u8>,
}

#[uniffi::export]
pub fn encrypt_attachment(plaintext: Vec<u8>) -> EncryptedAttachment {
    let enc = kp::encrypt_attachment(&plaintext);
    EncryptedAttachment { blob: enc.blob, key: enc.key.to_vec(), digest: enc.digest.to_vec() }
}

/// Verifies the digest and decrypts; fails on any tampering.
#[uniffi::export]
pub fn decrypt_attachment(blob: Vec<u8>, key: Vec<u8>, digest: Vec<u8>, size: u64) -> Result<Vec<u8>> {
    let key: [u8; 32] = key.try_into().map_err(|_| KuantumError::InvalidKey)?;
    let digest: [u8; 32] = digest.try_into().map_err(|_| KuantumError::Malformed("digest".into()))?;
    Ok(kp::decrypt_attachment(&blob, &key, &digest, size)?)
}

// ---------------------------------------------------------------------------------------------
// Sealed sender

/// What `unseal_sender` returns. `sender` is only a claim until `envelope` decrypts with that
/// sender's session, or (for a prekey envelope) its identity key matches the stored contact key.
#[derive(uniffi::Record)]
pub struct SealedContent {
    pub sender: String,
    pub envelope: Vec<u8>,
}

/// Wraps an encrypted envelope so the server can't see who sent it (`POST /v1/sealed/{username}`).
#[uniffi::export]
pub fn seal_sender(sender: String, recipient_identity_key: Vec<u8>, envelope: Vec<u8>) -> Result<Vec<u8>> {
    let key = <[u8; 32]>::try_from(recipient_identity_key).map_err(|_| KuantumError::InvalidKey)?;
    Ok(kp::seal(&sender, &key, &envelope)?)
}

/// Opens a sealed message (a MESSAGE frame with an empty sender).
#[uniffi::export]
pub fn unseal_sender(account: Arc<KuantumAccount>, sealed: Vec<u8>) -> Result<SealedContent> {
    let (sender, envelope) = kp::unseal(&lock(&account.0), &sealed)?;
    Ok(SealedContent { sender, envelope })
}

// ---------------------------------------------------------------------------------------------
// Streaming attachments (format 2)

/// Plaintext bytes per chunk of a streamed attachment. Any `update` size works; multiples of this
/// avoid extra buffering.
#[uniffi::export]
pub fn attachment_chunk_size() -> u32 {
    kp::ATTACHMENT_CHUNK_SIZE as u32
}

/// Result of `AttachmentEncryptor::finish`. Upload everything `update` returned, then `tail`.
/// Send `key`, `digest` and `size` (the plaintext length) inside the end-to-end encrypted message.
#[derive(uniffi::Record)]
pub struct StreamedAttachment {
    pub tail: Vec<u8>,
    pub key: Vec<u8>,
    pub digest: Vec<u8>,
    pub size: u64,
}

/// Encrypts a large file piece by piece with a fresh random key (attachment format 2).
#[derive(uniffi::Object)]
pub struct AttachmentEncryptor(Mutex<Option<kp::AttachmentEncryptor>>);

#[uniffi::export]
impl AttachmentEncryptor {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self(Mutex::new(Some(kp::AttachmentEncryptor::new()))))
    }

    /// Returns ciphertext ready to append to the upload (possibly empty). No-op after `finish`.
    pub fn update(&self, plaintext: Vec<u8>) -> Vec<u8> {
        lock(&self.0).as_mut().map(|enc| enc.update(&plaintext)).unwrap_or_default()
    }

    /// Pads and encrypts the final chunk. Can be called once.
    pub fn finish(&self) -> Result<StreamedAttachment> {
        let enc = lock(&self.0).take().ok_or_else(|| KuantumError::Malformed("attachment already finished".into()))?;
        let done = enc.finish();
        Ok(StreamedAttachment {
            tail: done.tail,
            key: done.key.to_vec(),
            digest: done.digest.to_vec(),
            size: done.size,
        })
    }
}

/// Decrypts a format 2 attachment piece by piece. Plaintext returned by `update` is authenticated,
/// but only `finish` proves the file is complete: discard everything if it fails.
#[derive(uniffi::Object)]
pub struct AttachmentDecryptor(Mutex<Option<kp::AttachmentDecryptor>>);

#[uniffi::export]
impl AttachmentDecryptor {
    #[uniffi::constructor]
    pub fn new(key: Vec<u8>, digest: Vec<u8>, size: u64) -> Result<Arc<Self>> {
        let key: [u8; 32] = key.try_into().map_err(|_| KuantumError::InvalidKey)?;
        let digest: [u8; 32] = digest.try_into().map_err(|_| KuantumError::Malformed("digest".into()))?;
        Ok(Arc::new(Self(Mutex::new(Some(kp::AttachmentDecryptor::new(&key, &digest, size)?)))))
    }

    /// Feeds downloaded bytes; returns the plaintext available so far (never beyond `size`).
    pub fn update(&self, ciphertext: Vec<u8>) -> Result<Vec<u8>> {
        let mut dec = lock(&self.0);
        let dec = dec.as_mut().ok_or(KuantumError::DecryptionFailed)?;
        Ok(dec.update(&ciphertext)?)
    }

    /// Verifies the final chunk, the total length and the digest. Can be called once.
    pub fn finish(&self) -> Result<()> {
        let dec = lock(&self.0).take().ok_or(KuantumError::DecryptionFailed)?;
        Ok(dec.finish()?)
    }
}

// ---------------------------------------------------------------------------------------------

/// 60-digit safety number, formatted as 12 groups of 5 digits. Same result on both phones.
#[uniffi::export]
pub fn safety_number(
    local_identity_key: Vec<u8>,
    local_username: String,
    remote_identity_key: Vec<u8>,
    remote_username: String,
) -> Result<String> {
    let key = |k: Vec<u8>| <[u8; 32]>::try_from(k).map_err(|_| KuantumError::InvalidKey);
    Ok(kp::safety_number(&key(local_identity_key)?, &local_username, &key(remote_identity_key)?, &remote_username))
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Mirrors what the Kotlin app will do, including persisting state through bytes.
    #[test]
    fn conversation_through_the_ffi_surface() {
        let alice = KuantumAccount::create(2);
        let bob = KuantumAccount::create(2);

        // Server side, simplified: build a bundle from Bob's upload.
        let up = kp::PreKeyUpload::decode(&bob.pre_key_upload()).unwrap();
        let bundle = kp::PreKeyBundle {
            identity_key: up.identity_key,
            signed_pre_key: up.signed_pre_key,
            kem_pre_key: up.one_time_kem_pre_keys[0].clone(),
            one_time_pre_key: Some(up.one_time_pre_keys[0].clone()),
        }
        .encode();

        let to_bob = KuantumSession::initiate(alice.clone(), bundle).unwrap();
        let first = to_bob.encrypt(b"hello".to_vec()).unwrap();
        assert!(is_prekey_envelope(first.clone()).unwrap());
        assert_eq!(prekey_envelope_identity(first.clone()).unwrap(), Some(alice.identity_key()));

        let incoming = respond(bob.clone(), first).unwrap();
        assert_eq!(incoming.plaintext, b"hello");
        let bob = KuantumAccount::from_bytes(bob.to_bytes()).unwrap();
        let to_alice = KuantumSession::from_bytes(incoming.session.to_bytes()).unwrap();

        let reply = to_alice.encrypt(b"hi".to_vec()).unwrap();
        assert!(!is_prekey_envelope(reply.clone()).unwrap());
        assert_eq!(to_bob.decrypt(reply.clone()).unwrap(), b"hi");
        assert!(matches!(to_bob.decrypt(reply), Err(KuantumError::DecryptionFailed)));

        let top_up = kp::PreKeyUpload::decode(&bob.top_up_upload(3, 4)).unwrap();
        assert_eq!((top_up.one_time_pre_keys.len(), top_up.one_time_kem_pre_keys.len()), (3, 4));
        let rotated = kp::PreKeyUpload::decode(&bob.rotate_signed_pre_key()).unwrap();
        assert!(rotated.one_time_pre_keys.is_empty() && rotated.one_time_kem_pre_keys.is_empty());

        let a = safety_number(alice.identity_key(), "alice".into(), bob.identity_key(), "bob".into()).unwrap();
        let b = safety_number(bob.identity_key(), "bob".into(), alice.identity_key(), "alice".into()).unwrap();
        assert_eq!(a, b);
        assert!(matches!(KuantumSession::from_bytes(vec![1, 2, 3]), Err(KuantumError::Malformed(_))));

        let photo = vec![42u8; 5000];
        let enc = encrypt_attachment(photo.clone());
        assert_eq!(decrypt_attachment(enc.blob.clone(), enc.key.clone(), enc.digest.clone(), 5000).unwrap(), photo);
        assert!(decrypt_attachment(enc.blob, vec![0; 32], enc.digest, 5000).is_err());

        // Sealed sender around a normal envelope.
        let envelope = to_bob.encrypt(b"sealed".to_vec()).unwrap();
        let sealed = seal_sender("alice".into(), bob.identity_key(), envelope.clone()).unwrap();
        let content = unseal_sender(bob.clone(), sealed.clone()).unwrap();
        assert_eq!((content.sender.as_str(), &content.envelope), ("alice", &envelope));
        assert_eq!(to_alice.decrypt(content.envelope).unwrap(), b"sealed");
        assert!(matches!(unseal_sender(alice.clone(), sealed), Err(KuantumError::DecryptionFailed)));
        assert!(matches!(seal_sender("a".into(), vec![1; 31], vec![]), Err(KuantumError::InvalidKey)));
    }

    #[test]
    fn old_version_state_is_malformed() {
        let mut state = KuantumSession::initiate(KuantumAccount::create(0), {
            let up = kp::PreKeyUpload::decode(&KuantumAccount::create(0).pre_key_upload()).unwrap();
            kp::PreKeyBundle {
                identity_key: up.identity_key,
                signed_pre_key: up.signed_pre_key,
                kem_pre_key: up.last_resort_kem_pre_key,
                one_time_pre_key: None,
            }
            .encode()
        })
        .unwrap()
        .to_bytes();
        state[0] = 1;
        assert!(matches!(KuantumSession::from_bytes(state), Err(KuantumError::Malformed(_))));
        assert!(matches!(is_prekey_envelope(vec![1, 2, 0, 0]), Err(KuantumError::Malformed(_))));
    }

    #[test]
    fn streaming_attachments() {
        let file: Vec<u8> = (0..300_000u32).map(|i| (i % 253) as u8).collect();
        let enc = AttachmentEncryptor::new();
        let mut blob = Vec::new();
        for piece in file.chunks(50_000) {
            blob.extend(enc.update(piece.to_vec()));
        }
        let done = enc.finish().unwrap();
        blob.extend(&done.tail);
        assert_eq!(done.size, file.len() as u64);
        assert!(enc.update(vec![1, 2, 3]).is_empty()); // after finish: no-op
        assert!(enc.finish().is_err());

        let dec = AttachmentDecryptor::new(done.key.clone(), done.digest.clone(), done.size).unwrap();
        let mut out = Vec::new();
        for piece in blob.chunks(attachment_chunk_size() as usize + 999) {
            out.extend(dec.update(piece.to_vec()).unwrap());
        }
        dec.finish().unwrap();
        assert_eq!(out, file);
        assert!(dec.finish().is_err());
        assert!(dec.update(vec![0]).is_err());

        let dec = AttachmentDecryptor::new(done.key.clone(), vec![0; 32], done.size).unwrap();
        dec.update(blob).unwrap();
        assert!(matches!(dec.finish(), Err(KuantumError::DecryptionFailed)));
        assert!(AttachmentDecryptor::new(vec![0; 31], done.digest, done.size).is_err());
    }
}
