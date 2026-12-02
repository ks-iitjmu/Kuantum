//! Sealed sender: hides who sent a message from the server, like Signal's sealed sender.
//!
//! The sender wraps an already end-to-end encrypted envelope together with its own username in
//! a second layer addressed to the recipient's identity key:
//!
//! ```text
//! E          = fresh X25519 key pair
//! DH         = X25519(E, IK_B)                      (Ed25519 identity key converted to X25519)
//! key, nonce = HKDF-SHA256(salt = E_pub || IK_B, ikm = DH, info = "Kuantum_SealedSender_v1")
//! sealed     = version(1) = 1 | E_pub(32) | AES-256-GCM(key, nonce, sender_len(1) sender envelope,
//!                                                   ad = version || E_pub || IK_B)
//! ```
//!
//! There is no server-issued sender certificate. The recipient authenticates the claimed sender
//! itself: a normal envelope only decrypts with the session it shares with that sender, and for a
//! prekey envelope the app checks that the PQXDH identity key matches the one stored for that
//! username (or asks the user to verify a new contact). A forged sender name therefore fails to
//! decrypt or is flagged, and only someone who already holds the recipient's access key could
//! deliver it in the first place.
//!
//! This layer uses classical X25519 only: it protects metadata (who talks to whom) from the
//! server today, as Signal's does. Message contents remain protected by the post-quantum inner
//! envelope regardless.

use zeroize::Zeroizing;

use crate::account::Account;
use crate::crypto::{DhKeyPair, aead_open, aead_seal, hkdf_sha256, identity_dh_public};
use crate::error::{Error, Result};

const VERSION: u8 = 1;
const INFO: &[u8] = b"Kuantum_SealedSender_v1";
const TAG_LEN: usize = 16;
const HEADER_LEN: usize = 1 + 32;
/// Largest sealed message accepted (inner envelopes are at most 128 KiB, plus room for the wrapper).
pub const MAX_SEALED_LEN: usize = 128 * 1024 + 1024;
/// Longest sender name that fits the one-byte length prefix.
pub const MAX_SENDER_LEN: usize = 255;

/// Wraps `envelope` so that only the owner of `recipient_identity_key` learns `sender`.
pub fn seal(sender: &str, recipient_identity_key: &[u8; 32], envelope: &[u8]) -> Result<Vec<u8>> {
    if sender.is_empty() || sender.len() > MAX_SENDER_LEN {
        return Err(Error::Decode("sealed sender name"));
    }
    if HEADER_LEN + 1 + sender.len() + envelope.len() + TAG_LEN > MAX_SEALED_LEN {
        return Err(Error::Decode("sealed message too large"));
    }
    let recipient_dh = identity_dh_public(recipient_identity_key)?;
    let ephemeral = DhKeyPair::generate();
    let (key, nonce) = derive_keys(&*ephemeral.dh(&recipient_dh)?, &ephemeral.public, recipient_identity_key);

    let mut payload = Zeroizing::new(Vec::with_capacity(1 + sender.len() + envelope.len()));
    payload.push(sender.len() as u8);
    payload.extend_from_slice(sender.as_bytes());
    payload.extend_from_slice(envelope);

    let ad = associated_data(&ephemeral.public, recipient_identity_key);
    let mut sealed = Vec::with_capacity(HEADER_LEN + payload.len() + TAG_LEN);
    sealed.push(VERSION);
    sealed.extend_from_slice(&ephemeral.public);
    sealed.extend_from_slice(&aead_seal(&key, &nonce, &payload, &ad));
    Ok(sealed)
}

/// Opens a sealed message addressed to `account`. Returns (claimed sender, inner envelope).
/// The sender is only a claim until the inner envelope decrypts (see the module docs).
pub fn unseal(account: &Account, sealed: &[u8]) -> Result<(String, Vec<u8>)> {
    if sealed.len() > MAX_SEALED_LEN || sealed.len() < HEADER_LEN + 2 + TAG_LEN {
        return Err(Error::Decode("sealed message"));
    }
    let (header, ciphertext) = sealed.split_at(HEADER_LEN);
    if header[0] != VERSION {
        return Err(Error::Decode("sealed message"));
    }
    let ephemeral: [u8; 32] = header[1..].try_into().expect("32 bytes");
    let own_key = account.identity_key();
    let (key, nonce) = derive_keys(&*account.identity().dh(&ephemeral)?, &ephemeral, &own_key);
    let payload = Zeroizing::new(aead_open(&key, &nonce, ciphertext, &associated_data(&ephemeral, &own_key))?);

    let (&sender_len, rest) = payload.split_first().ok_or(Error::Decode("sealed message"))?;
    let (sender, envelope) = rest.split_at_checked(sender_len as usize).ok_or(Error::Decode("sealed message"))?;
    let sender = std::str::from_utf8(sender).map_err(|_| Error::Decode("sealed sender name"))?;
    if sender.is_empty() {
        return Err(Error::Decode("sealed sender name"));
    }
    Ok((sender.to_owned(), envelope.to_vec()))
}

/// A fresh ephemeral key per message, so a nonce derived alongside the key is never reused.
fn derive_keys(dh: &[u8; 32], ephemeral: &[u8; 32], recipient: &[u8; 32]) -> (Zeroizing<[u8; 32]>, [u8; 12]) {
    let mut okm = Zeroizing::new([0u8; 44]);
    hkdf_sha256(&[&ephemeral[..], recipient].concat(), dh, INFO, &mut *okm);
    (Zeroizing::new(okm[..32].try_into().unwrap()), okm[32..].try_into().unwrap())
}

fn associated_data(ephemeral: &[u8; 32], recipient: &[u8; 32]) -> Vec<u8> {
    [&[VERSION][..], ephemeral, recipient].concat()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip() {
        let bob = Account::create(0);
        for envelope in [vec![], vec![7u8; 1], vec![9u8; 100_000]] {
            let sealed = seal("alice", &bob.identity_key(), &envelope).unwrap();
            assert_eq!(unseal(&bob, &sealed).unwrap(), ("alice".to_owned(), envelope));
        }
        let long_name = "x".repeat(MAX_SENDER_LEN);
        let sealed = seal(&long_name, &bob.identity_key(), b"e").unwrap();
        assert_eq!(unseal(&bob, &sealed).unwrap().0, long_name);
    }

    #[test]
    fn hides_the_sender() {
        let bob = Account::create(0);
        let a = seal("alice", &bob.identity_key(), b"same envelope").unwrap();
        let b = seal("alice", &bob.identity_key(), b"same envelope").unwrap();
        assert_ne!(a, b); // fresh ephemeral key every time
        assert!(!a.windows(5).any(|w| w == b"alice"));
    }

    #[test]
    fn wrong_recipient_fails() {
        let bob = Account::create(0);
        let eve = Account::create(0);
        let sealed = seal("alice", &bob.identity_key(), b"for bob").unwrap();
        assert_eq!(unseal(&eve, &sealed), Err(Error::DecryptionFailed));
    }

    #[test]
    fn tampering_and_truncation_fail() {
        let bob = Account::create(0);
        let sealed = seal("alice", &bob.identity_key(), b"envelope bytes").unwrap();
        for i in 0..sealed.len() {
            let mut bad = sealed.clone();
            bad[i] ^= 0x01;
            assert!(unseal(&bob, &bad).is_err(), "flipped byte {i}");
        }
        for len in 0..sealed.len() {
            assert!(unseal(&bob, &sealed[..len]).is_err(), "truncated to {len}");
        }
        let mut extended = sealed.clone();
        extended.push(0);
        assert!(unseal(&bob, &extended).is_err());
        assert!(unseal(&bob, &vec![1u8; MAX_SEALED_LEN + 1]).is_err());
    }

    #[test]
    fn rejects_bad_inputs() {
        let bob = Account::create(0);
        assert!(seal("", &bob.identity_key(), b"x").is_err());
        assert!(seal(&"x".repeat(256), &bob.identity_key(), b"x").is_err());
        assert!(seal("alice", &bob.identity_key(), &vec![0u8; MAX_SEALED_LEN]).is_err());
        assert_eq!(seal("alice", &[0u8; 32], b"x"), Err(Error::InvalidKey)); // small-order key
    }
}
