//! Attachments (photos, files) are encrypted on the device with a fresh random key and uploaded
//! as opaque blobs. The key, digest and real size travel inside the end-to-end encrypted message,
//! so the server only ever stores random-looking bytes.
//!
//! ```text
//! padded    = plaintext || zeros            (length rounded up to a size bucket)
//! blob      = nonce(12) || AES-256-GCM(key, nonce, padded, ad = "Kuantum_Attachment_v1")
//! digest    = SHA-256(blob)                 (checked before decrypting)
//! ```
//!
//! Padding to buckets ~5% apart (as Signal does) hides the exact file size from the server.

use subtle::ConstantTimeEq as _;
use zeroize::Zeroizing;

use crate::crypto::{aead_open, aead_seal, random, sha256};
use crate::error::{Error, Result};

const AD: &[u8] = b"Kuantum_Attachment_v1";
const NONCE_LEN: usize = 12;
const MIN_PADDED: usize = 541;

pub struct EncryptedAttachment {
    pub blob: Vec<u8>,
    pub key: Zeroizing<[u8; 32]>,
    pub digest: [u8; 32],
}

pub fn encrypt_attachment(plaintext: &[u8]) -> EncryptedAttachment {
    let key = Zeroizing::new(random::<32>());
    let nonce = random::<NONCE_LEN>();
    let mut padded = Zeroizing::new(Vec::with_capacity(padded_len(plaintext.len())));
    padded.extend_from_slice(plaintext);
    padded.resize(padded_len(plaintext.len()), 0);

    let mut blob = Vec::with_capacity(NONCE_LEN + padded.len() + 16);
    blob.extend_from_slice(&nonce);
    blob.extend_from_slice(&aead_seal(&key, &nonce, &padded, AD));
    let digest = sha256(&blob);
    EncryptedAttachment { blob, key, digest }
}

/// Verifies the digest, decrypts, and strips the padding back to `size` bytes.
pub fn decrypt_attachment(blob: &[u8], key: &[u8; 32], digest: &[u8; 32], size: u64) -> Result<Vec<u8>> {
    if !bool::from(sha256(blob).ct_eq(digest)) {
        return Err(Error::DecryptionFailed);
    }
    if blob.len() < NONCE_LEN {
        return Err(Error::Decode("attachment"));
    }
    let (nonce, ciphertext) = blob.split_at(NONCE_LEN);
    let mut plaintext = aead_open(key, nonce.try_into().expect("12 bytes"), ciphertext, AD)?;
    let size = usize::try_from(size).map_err(|_| Error::Decode("attachment size"))?;
    if size > plaintext.len() {
        return Err(Error::Decode("attachment size"));
    }
    plaintext.truncate(size);
    Ok(plaintext)
}

/// Signal's bucket scheme: max(541, 1.05^ceil(log_1.05(n))).
fn padded_len(n: usize) -> usize {
    if n <= MIN_PADDED {
        return MIN_PADDED;
    }
    let bucket = 1.05f64.powf(((n as f64).ln() / 1.05f64.ln()).ceil()).floor() as usize;
    bucket.max(n)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip_and_size_hiding() {
        for len in [0usize, 1, 540, 541, 542, 10_000, 1_000_000] {
            let data: Vec<u8> = (0..len).map(|i| (i % 251) as u8).collect();
            let enc = encrypt_attachment(&data);
            assert!(enc.blob.len() >= len + NONCE_LEN + 16);
            assert_eq!(decrypt_attachment(&enc.blob, &enc.key, &enc.digest, len as u64).unwrap(), data);
        }
        // Nearby sizes land in the same bucket, so the server can't tell them apart.
        let top = padded_len(100_000);
        let a = encrypt_attachment(&vec![1u8; top]);
        let b = encrypt_attachment(&vec![1u8; top - 1_000]);
        assert_eq!(a.blob.len(), b.blob.len());
        // Buckets grow by ~5%, so padding overhead stays small.
        assert!(padded_len(1_000_000) < 1_050_001);
    }

    #[test]
    fn tampering_and_wrong_keys_are_rejected() {
        let enc = encrypt_attachment(b"secret photo");
        let mut blob = enc.blob.clone();
        blob[20] ^= 1;
        assert_eq!(decrypt_attachment(&blob, &enc.key, &enc.digest, 12), Err(Error::DecryptionFailed));

        let digest = sha256(&blob); // attacker recomputes the digest, but can't forge the GCM tag
        assert_eq!(decrypt_attachment(&blob, &enc.key, &digest, 12), Err(Error::DecryptionFailed));

        let wrong_key = [7u8; 32];
        assert_eq!(decrypt_attachment(&enc.blob, &wrong_key, &enc.digest, 12), Err(Error::DecryptionFailed));
        assert!(decrypt_attachment(&enc.blob, &enc.key, &enc.digest, 10_000).is_err());
    }
}
