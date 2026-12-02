//! Attachment format 2: streaming, chunked encryption for large files (STREAM construction).
//! Neither side ever needs the whole file in memory.
//!
//! ```text
//! padded  = plaintext || zeros                      (same ~5% size buckets as format 1)
//! chunks  = padded split into 64 KiB pieces         (the last one is 1..=64 KiB)
//! nonce_i = 0x000000 || i (u64, big-endian) || last (0x01 for the final chunk, else 0x00)
//! blob    = version(1) = 2 || AES-256-GCM(key, nonce_i, chunk_i, ad = "Kuantum_Attachment_v2") ...
//! digest  = SHA-256(blob)                           (computed incrementally on both sides)
//! ```
//!
//! The key is random per file; the key, digest and true size travel inside the end-to-end
//! encrypted message, as with format 1. The counter in the nonce detects reordered or dropped
//! chunks, the last-chunk flag detects truncation and extension, and the true size fixes the
//! expected blob length up front. Each chunk is authenticated before its plaintext is released;
//! `finish` then checks that the blob was complete and matches the digest, so a caller must
//! discard everything it received if `finish` fails.

use sha2::{Digest as _, Sha256};
use subtle::ConstantTimeEq as _;
use zeroize::Zeroizing;

use crate::crypto::{aead_open, aead_seal, random};
use crate::error::{Error, Result};

/// Plaintext bytes per chunk.
pub const ATTACHMENT_CHUNK_SIZE: usize = 64 * 1024;
const VERSION: u8 = 2;
const AD: &[u8] = b"Kuantum_Attachment_v2";
const TAG_LEN: usize = 16;
const MIN_PADDED: u64 = 541;

/// What `AttachmentEncryptor::finish` returns. Upload everything `update` returned followed by
/// `tail`; send `key`, `digest` and `size` inside the end-to-end encrypted message.
pub struct StreamedAttachment {
    pub tail: Vec<u8>,
    pub key: Zeroizing<[u8; 32]>,
    pub digest: [u8; 32],
    pub size: u64,
}

pub struct AttachmentEncryptor {
    key: Zeroizing<[u8; 32]>,
    buffer: Zeroizing<Vec<u8>>, // plaintext not yet encrypted (at most one chunk)
    counter: u64,
    size: u64,
    started: bool,
    hasher: Sha256,
}

impl Default for AttachmentEncryptor {
    fn default() -> Self {
        Self::new()
    }
}

impl AttachmentEncryptor {
    /// A fresh random key.
    pub fn new() -> Self {
        Self {
            key: Zeroizing::new(random()),
            buffer: Zeroizing::new(Vec::with_capacity(ATTACHMENT_CHUNK_SIZE)),
            counter: 0,
            size: 0,
            started: false,
            hasher: Sha256::new(),
        }
    }

    /// Encrypts as much as possible and returns the ciphertext to append to the blob (may be empty).
    /// The last chunk is held back because only `finish` knows it is the last.
    pub fn update(&mut self, plaintext: &[u8]) -> Vec<u8> {
        self.size += plaintext.len() as u64;
        let mut out = Vec::with_capacity(plaintext.len() + plaintext.len() / ATTACHMENT_CHUNK_SIZE * TAG_LEN + 32);
        self.absorb(plaintext, &mut out);
        self.hasher.update(&out);
        out
    }

    /// Pads, encrypts the final chunk(s) and returns the rest of the blob with the key and digest.
    pub fn finish(mut self) -> StreamedAttachment {
        static ZEROS: [u8; ATTACHMENT_CHUNK_SIZE] = [0; ATTACHMENT_CHUNK_SIZE];
        let mut tail = Vec::new();
        let mut padding = padded_len(self.size) - self.size;
        while padding > 0 {
            let n = padding.min(ATTACHMENT_CHUNK_SIZE as u64);
            self.absorb(&ZEROS[..n as usize], &mut tail);
            padding -= n;
        }
        self.start(&mut tail);
        let last = core::mem::take(&mut *self.buffer);
        tail.extend_from_slice(&aead_seal(&self.key, &chunk_nonce(self.counter, true), &last, AD));
        self.hasher.update(&tail);
        let digest = core::mem::take(&mut self.hasher).finalize().into();
        StreamedAttachment { tail, key: self.key.clone(), digest, size: self.size }
    }

    /// Buffers `input`, sealing every chunk that is known not to be the last.
    fn absorb(&mut self, mut input: &[u8], out: &mut Vec<u8>) {
        self.start(out);
        loop {
            let take = (ATTACHMENT_CHUNK_SIZE - self.buffer.len()).min(input.len());
            self.buffer.extend_from_slice(&input[..take]);
            input = &input[take..];
            if input.is_empty() {
                return;
            }
            // The buffer is full and more data follows, so this chunk is not the last.
            out.extend_from_slice(&aead_seal(&self.key, &chunk_nonce(self.counter, false), &self.buffer, AD));
            self.buffer.clear();
            self.counter += 1;
        }
    }

    fn start(&mut self, out: &mut Vec<u8>) {
        if !self.started {
            out.push(VERSION);
            self.started = true;
        }
    }
}

pub struct AttachmentDecryptor {
    key: Zeroizing<[u8; 32]>,
    digest: [u8; 32],
    size: u64,
    chunks: u64,         // total number of chunks
    last_chunk_len: u64, // ciphertext length of the final chunk
    counter: u64,        // next chunk to open
    remaining: u64,      // blob bytes still expected
    released: u64,       // plaintext bytes returned so far (never more than `size`)
    buffer: Vec<u8>,     // ciphertext of the current, incomplete chunk
    hasher: Sha256,
    started: bool, // version byte seen
    failed: bool,
}

impl AttachmentDecryptor {
    /// `key`, `digest` and `size` come from the end-to-end encrypted message.
    pub fn new(key: &[u8; 32], digest: &[u8; 32], size: u64) -> Result<Self> {
        let padded = padded_len(size);
        let chunk = ATTACHMENT_CHUNK_SIZE as u64;
        let chunks = padded.div_ceil(chunk);
        let total = chunks
            .checked_mul(TAG_LEN as u64)
            .and_then(|tags| tags.checked_add(padded))
            .and_then(|n| n.checked_add(1))
            .ok_or(Error::Decode("attachment size"))?;
        Ok(Self {
            key: Zeroizing::new(*key),
            digest: *digest,
            size,
            chunks,
            last_chunk_len: padded - (chunks - 1) * chunk + TAG_LEN as u64,
            counter: 0,
            remaining: total,
            released: 0,
            buffer: Vec::with_capacity(ATTACHMENT_CHUNK_SIZE + TAG_LEN),
            hasher: Sha256::new(),
            started: false,
            failed: false,
        })
    }

    /// Feeds the next piece of the blob; returns newly authenticated plaintext (may be empty).
    /// After an error, every further call fails.
    pub fn update(&mut self, ciphertext: &[u8]) -> Result<Vec<u8>> {
        if self.failed {
            return Err(Error::DecryptionFailed);
        }
        let result = self.process(ciphertext);
        self.failed = result.is_err();
        result
    }

    /// Checks that the whole blob arrived and matches the digest.
    pub fn finish(self) -> Result<()> {
        if self.failed || self.remaining != 0 || self.counter != self.chunks {
            return Err(Error::DecryptionFailed);
        }
        let digest: [u8; 32] = self.hasher.finalize().into();
        if !bool::from(digest.ct_eq(&self.digest)) {
            return Err(Error::DecryptionFailed);
        }
        Ok(())
    }

    fn process(&mut self, mut input: &[u8]) -> Result<Vec<u8>> {
        if input.len() as u64 > self.remaining {
            return Err(Error::DecryptionFailed); // longer than the size implies: extended
        }
        self.hasher.update(input);
        self.remaining -= input.len() as u64;
        if !self.started
            && let Some((&version, rest)) = input.split_first()
        {
            if version != VERSION {
                return Err(Error::Decode("attachment version"));
            }
            self.started = true;
            input = rest;
        }

        let mut out = Vec::with_capacity(input.len());
        while !input.is_empty() {
            let last = self.counter + 1 == self.chunks;
            let chunk_len = if last { self.last_chunk_len } else { (ATTACHMENT_CHUNK_SIZE + TAG_LEN) as u64 };
            let take = (chunk_len as usize - self.buffer.len()).min(input.len());
            self.buffer.extend_from_slice(&input[..take]);
            input = &input[take..];
            if self.buffer.len() < chunk_len as usize {
                break;
            }
            let plaintext = Zeroizing::new(aead_open(&self.key, &chunk_nonce(self.counter, last), &self.buffer, AD)?);
            self.buffer.clear();
            self.counter += 1;
            let wanted = (self.size - self.released).min(plaintext.len() as u64) as usize;
            out.extend_from_slice(&plaintext[..wanted]);
            self.released += wanted as u64;
        }
        Ok(out)
    }
}

fn chunk_nonce(counter: u64, last: bool) -> [u8; 12] {
    let mut nonce = [0u8; 12];
    nonce[3..11].copy_from_slice(&counter.to_be_bytes());
    nonce[11] = last as u8;
    nonce
}

/// The same buckets as format 1, max(541, floor(1.05^k)), but computed with plain multiplication
/// (exactly rounded in IEEE 754) instead of `powf`/`ln`, so both phones always agree on the
/// padded length the decryptor relies on.
pub(crate) fn padded_len(n: u64) -> u64 {
    if n <= MIN_PADDED {
        return MIN_PADDED;
    }
    let mut bucket = 1.0f64;
    while (bucket.floor() as u64) < n {
        bucket *= 1.05;
    }
    (bucket.floor() as u64).max(n)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::crypto::sha256;

    const K: usize = ATTACHMENT_CHUNK_SIZE;

    fn data(len: usize) -> Vec<u8> {
        (0..len).map(|i| (i * 31 % 251) as u8).collect()
    }

    fn encrypt(plaintext: &[u8], piece: usize) -> (Vec<u8>, StreamedAttachment) {
        let mut enc = AttachmentEncryptor::new();
        let mut blob = Vec::new();
        for p in plaintext.chunks(piece.max(1)) {
            blob.extend(enc.update(p));
        }
        let done = enc.finish();
        blob.extend_from_slice(&done.tail);
        (blob, done)
    }

    fn decrypt(blob: &[u8], a: &StreamedAttachment, piece: usize) -> Result<Vec<u8>> {
        let mut dec = AttachmentDecryptor::new(&a.key, &a.digest, a.size)?;
        let mut out = Vec::new();
        for p in blob.chunks(piece.max(1)) {
            out.extend(dec.update(p)?);
        }
        dec.finish()?;
        Ok(out)
    }

    #[test]
    fn round_trip_around_chunk_boundaries() {
        for len in [0, 1, 540, 541, 542, K - 1, K, K + 1, 2 * K - 1, 2 * K, 2 * K + 1, 3 * 1024 * 1024 + 17] {
            let plaintext = data(len);
            for piece in [1 << 20, 7, K, K + 1, 4093] {
                if piece < 4093 && len > 3 * K {
                    continue; // byte-at-a-time over megabytes is just slow
                }
                let (blob, a) = encrypt(&plaintext, piece);
                assert_eq!(a.size, len as u64);
                assert_eq!(a.digest, sha256(&blob));
                let padded = padded_len(len as u64) as usize;
                assert_eq!(blob.len(), 1 + padded + padded.div_ceil(K) * TAG_LEN, "len {len}");
                for dpiece in [1 << 20, 13, K + TAG_LEN] {
                    assert_eq!(decrypt(&blob, &a, dpiece).unwrap(), plaintext, "len {len} piece {piece}/{dpiece}");
                }
            }
        }
    }

    #[test]
    fn plaintext_is_released_progressively_and_never_past_size() {
        let plaintext = data(5 * K + 100);
        let (blob, a) = encrypt(&plaintext, K);
        let mut dec = AttachmentDecryptor::new(&a.key, &a.digest, a.size).unwrap();
        let first = dec.update(&blob[..1 + 2 * (K + TAG_LEN)]).unwrap();
        assert_eq!(first, &plaintext[..2 * K]);
        let rest = dec.update(&blob[1 + 2 * (K + TAG_LEN)..]).unwrap();
        assert_eq!(rest, &plaintext[2 * K..]);
        dec.finish().unwrap();
    }

    #[test]
    fn same_bucket_same_blob_length() {
        let top = padded_len(300_000) as usize;
        let (a, _) = encrypt(&data(top), K);
        let (b, _) = encrypt(&data(top - 5_000), K);
        assert_eq!(a.len(), b.len());
        // Identical to format 1's buckets.
        for n in [0u64, 541, 542, 1000, 65_536, 1_000_000, 99_999_999] {
            let v1 = if n <= 541 {
                541
            } else {
                (1.05f64.powf(((n as f64).ln() / 1.05f64.ln()).ceil()).floor() as u64).max(n)
            };
            assert_eq!(padded_len(n), v1);
        }
    }

    #[test]
    fn tampering_is_detected() {
        let plaintext = data(3 * K + 10);
        let (blob, a) = encrypt(&plaintext, K);
        let chunk = K + TAG_LEN;

        // Flipped bit anywhere (version byte, first, middle or last chunk).
        for i in [0, 1, 1 + chunk + 5, blob.len() - 1] {
            let mut bad = blob.clone();
            bad[i] ^= 1;
            assert!(decrypt(&bad, &a, 1 << 20).is_err(), "byte {i}");
        }
        // Truncated: at a chunk boundary, mid-chunk, or missing the final chunk.
        for len in [0, 1, 1 + chunk, 1 + 2 * chunk + 9, blob.len() - 1] {
            assert!(decrypt(&blob[..len], &a, 1 << 20).is_err(), "truncated to {len}");
        }
        // Extended with garbage or a duplicated chunk.
        let mut extended = blob.clone();
        extended.push(0);
        assert!(decrypt(&extended, &a, 1 << 20).is_err());
        let mut extended = blob.clone();
        extended.extend_from_slice(&blob[1..1 + chunk]);
        assert!(decrypt(&extended, &a, 1 << 20).is_err());
        // Reordered chunks.
        let mut reordered = blob.clone();
        reordered[1..1 + chunk].copy_from_slice(&blob[1 + chunk..1 + 2 * chunk]);
        reordered[1 + chunk..1 + 2 * chunk].copy_from_slice(&blob[1..1 + chunk]);
        assert!(decrypt(&reordered, &a, 1 << 20).is_err());
        // Dropping the true last chunk and flagging nothing: the previous one isn't marked last.
        let short = data(2 * K);
        let (blob2, a2) = encrypt(&short, K);
        assert!(decrypt(&blob2[..blob2.len() - 1], &a2, 1 << 20).is_err());
    }

    #[test]
    fn wrong_digest_key_or_size_is_rejected() {
        let plaintext = data(K + 3);
        let (blob, a) = encrypt(&plaintext, K);

        let wrong = StreamedAttachment { tail: vec![], key: a.key.clone(), digest: [0; 32], size: a.size };
        assert_eq!(decrypt(&blob, &wrong, 1 << 20), Err(Error::DecryptionFailed));
        let wrong = StreamedAttachment { tail: vec![], key: Zeroizing::new([7; 32]), digest: a.digest, size: a.size };
        assert_eq!(decrypt(&blob, &wrong, 1 << 20), Err(Error::DecryptionFailed));
        // A size in a different bucket changes the expected length.
        let wrong = StreamedAttachment { tail: vec![], key: a.key.clone(), digest: a.digest, size: 10 * a.size };
        assert!(decrypt(&blob, &wrong, 1 << 20).is_err());
        assert!(AttachmentDecryptor::new(&[0; 32], &[0; 32], u64::MAX).is_err());

        // Attacker recomputes the digest after tampering, but can't forge the GCM tags.
        let mut bad = blob.clone();
        bad[10] ^= 1;
        let forged = StreamedAttachment { tail: vec![], key: a.key.clone(), digest: sha256(&bad), size: a.size };
        assert_eq!(decrypt(&bad, &forged, 1 << 20), Err(Error::DecryptionFailed));
    }

    #[test]
    fn errors_are_sticky() {
        let (blob, a) = encrypt(&data(2 * K), K);
        let mut dec = AttachmentDecryptor::new(&a.key, &a.digest, a.size).unwrap();
        let mut bad = blob.clone();
        bad[5] ^= 1;
        assert!(dec.update(&bad[..1 + K + TAG_LEN]).is_err());
        assert!(dec.update(&blob[1 + K + TAG_LEN..]).is_err());
        assert!(dec.finish().is_err());
    }
}
