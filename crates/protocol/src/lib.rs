//! Kuantum protocol: post-quantum, Signal-style end-to-end encryption.
//!
//! * [`pqxdh`]: session setup with X25519 + ML-KEM-1024 (Signal's PQXDH)
//! * Double Ratchet with an ML-KEM-768 step on every DH step: per-message keys with forward
//!   secrecy and post-compromise security, against quantum attackers too
//! * [`seal`] / [`unseal`]: sealed sender, which hides the sender from the server
//! * Attachments: [`encrypt_attachment`] (format 1, in memory) and [`AttachmentEncryptor`] /
//!   [`AttachmentDecryptor`] (format 2, streaming in 64 KiB chunks)
//! * [`Account`]: identity + prekeys (device only); [`Session`]: one conversation
//!
//! ```
//! use kuantum_protocol::{Account, PreKeyBundle, Session};
//!
//! let alice = Account::create(1);
//! let mut bob = Account::create(1);
//!
//! // The server stores Bob's upload and hands Alice a bundle with one one-time key of each kind.
//! let up = bob.pre_key_upload();
//! let bundle = PreKeyBundle {
//!     identity_key: up.identity_key,
//!     signed_pre_key: up.signed_pre_key,
//!     kem_pre_key: up.one_time_kem_pre_keys[0].clone(),
//!     one_time_pre_key: Some(up.one_time_pre_keys[0].clone()),
//! };
//!
//! let mut to_bob = Session::initiate(&alice, &bundle).unwrap();
//! let envelope = to_bob.encrypt(b"hello").unwrap();
//! let (mut to_alice, plaintext) = Session::respond(&mut bob, &envelope).unwrap();
//! assert_eq!(plaintext, b"hello");
//!
//! let reply = to_alice.encrypt(b"hi!").unwrap();
//! assert_eq!(to_bob.decrypt(&reply).unwrap(), b"hi!");
//! ```

mod account;
mod attachment;
mod attachment_stream;
mod codec;
mod crypto;
mod error;
mod fingerprint;
pub mod pqxdh;
mod ratchet;
mod sealed;
mod session;

pub use account::{Account, DEFAULT_ONE_TIME_KEYS, PreKeyUpload};
pub use attachment::{EncryptedAttachment, decrypt_attachment, encrypt_attachment};
pub use attachment_stream::{ATTACHMENT_CHUNK_SIZE, AttachmentDecryptor, AttachmentEncryptor, StreamedAttachment};
pub use crypto::{
    IdentityKeyPair, KEM_CIPHERTEXT_LEN, KEM_PUBLIC_KEY_LEN, RATCHET_KEM_CIPHERTEXT_LEN, RATCHET_KEM_PUBLIC_KEY_LEN,
};
pub use error::{Error, Result};
pub use fingerprint::safety_number;
pub use pqxdh::{KemPreKeyPublic, OneTimePreKeyPublic, PreKeyBundle, SignedPreKeyPublic};
pub use ratchet::MessageHeader;
pub use sealed::{MAX_SEALED_LEN, MAX_SENDER_LEN, seal, unseal};
pub use session::{Envelope, Session};
