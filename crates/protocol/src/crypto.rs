//! Thin wrappers around the only cryptographic building blocks we use.
//! Everything protocol-level (PQXDH, Double Ratchet) is implemented on top of these.
//!
//! | Purpose             | Primitive                          | Crate           |
//! |---------------------|------------------------------------|-----------------|
//! | Identity signatures | Ed25519                            | `ed25519-dalek` |
//! | Diffie-Hellman      | X25519                             | `x25519-dalek`  |
//! | Post-quantum KEM    | ML-KEM-1024 (PQXDH), ML-KEM-768 (ratchet), FIPS 203 | `ml-kem` |
//! | KDF / MAC           | HKDF, HMAC over SHA-256 / SHA-512  | `hkdf`, `hmac`, `sha2` |
//! | AEAD                | AES-256-GCM                        | `aes-gcm`       |
//! | Randomness          | OS CSPRNG                          | `getrandom`     |

use aes_gcm::aead::{Aead, KeyInit as _, Payload};
use aes_gcm::{Aes256Gcm, Nonce};
use ed25519_dalek::{Signature, Signer as _, SigningKey, VerifyingKey};
use hkdf::Hkdf;
use hmac::{Hmac, Mac as _};
use ml_kem::{
    Decapsulate as _, DecapsulationKey, Encapsulate as _, EncapsulationKey, KeyExport as _, MlKem768, MlKem1024,
    TryKeyInit as _,
};
use sha2::{Sha256, Sha512};
use subtle::ConstantTimeEq as _;
use zeroize::Zeroizing;

use crate::error::{Error, Result};

pub const KEM_PUBLIC_KEY_LEN: usize = 1568;
pub const KEM_CIPHERTEXT_LEN: usize = 1568;
pub const KEM_SEED_LEN: usize = 64;
/// ML-KEM-768 sizes, used by the Double Ratchet (sent with every message, so smaller than PQXDH's).
pub const RATCHET_KEM_PUBLIC_KEY_LEN: usize = 1184;
pub const RATCHET_KEM_CIPHERTEXT_LEN: usize = 1088;

/// A 32-byte secret that is wiped from memory when dropped.
pub type Secret32 = Zeroizing<[u8; 32]>;

/// Type prefixes for `Encode(PK)` so a signature over one key type can never be
/// reinterpreted as a signature over another (same idea as Signal's 0x05 prefix).
pub(crate) const KEY_TYPE_X25519: u8 = 0x05;
pub(crate) const KEY_TYPE_ML_KEM_1024: u8 = 0x08;

pub(crate) fn random<const N: usize>() -> [u8; N] {
    let mut out = [0u8; N];
    getrandom::fill(&mut out).expect("OS random number generator failed");
    out
}

// ---------------------------------------------------------------------------------------------
// Identity keys: Ed25519 for signing prekeys, converted to X25519 for the DH steps of PQXDH.

pub struct IdentityKeyPair {
    signing: SigningKey, // zeroized on drop by ed25519-dalek
}

impl IdentityKeyPair {
    pub fn generate() -> Self {
        Self::from_seed(&Zeroizing::new(random()))
    }

    pub fn from_seed(seed: &[u8; 32]) -> Self {
        Self { signing: SigningKey::from_bytes(seed) }
    }

    pub fn seed(&self) -> Secret32 {
        Zeroizing::new(self.signing.to_bytes())
    }

    pub fn public_key(&self) -> [u8; 32] {
        self.signing.verifying_key().to_bytes()
    }

    pub(crate) fn sign(&self, message: &[u8]) -> [u8; 64] {
        self.signing.sign(message).to_bytes()
    }

    /// The X25519 scalar matching `identity_dh_public(self.public_key())`.
    pub(crate) fn dh(&self, their_public: &[u8; 32]) -> Result<Secret32> {
        let scalar = Zeroizing::new(self.signing.to_scalar_bytes());
        x25519(&scalar, their_public)
    }
}

/// Ed25519 public key -> X25519 public key. Rejects invalid and small-order keys.
pub(crate) fn identity_dh_public(identity_key: &[u8; 32]) -> Result<[u8; 32]> {
    let key = VerifyingKey::from_bytes(identity_key).map_err(|_| Error::InvalidKey)?;
    if key.is_weak() {
        return Err(Error::InvalidKey);
    }
    Ok(key.to_montgomery().to_bytes())
}

pub(crate) fn verify(identity_key: &[u8; 32], message: &[u8], signature: &[u8; 64]) -> bool {
    VerifyingKey::from_bytes(identity_key)
        .and_then(|key| key.verify_strict(message, &Signature::from_bytes(signature)))
        .is_ok()
}

// ---------------------------------------------------------------------------------------------
// X25519

#[derive(Clone)]
pub struct DhKeyPair {
    pub public: [u8; 32],
    secret: Secret32,
}

impl DhKeyPair {
    pub fn generate() -> Self {
        Self::from_secret(Zeroizing::new(random()))
    }

    pub fn from_secret(secret: Secret32) -> Self {
        let public = x25519_dalek::x25519(*secret, x25519_dalek::X25519_BASEPOINT_BYTES);
        Self { public, secret }
    }

    pub(crate) fn secret(&self) -> &Secret32 {
        &self.secret
    }

    pub(crate) fn dh(&self, their_public: &[u8; 32]) -> Result<Secret32> {
        x25519(&self.secret, their_public)
    }
}

/// X25519 that rejects low-order public keys (all-zero shared secret).
fn x25519(secret: &[u8; 32], their_public: &[u8; 32]) -> Result<Secret32> {
    let shared = Zeroizing::new(x25519_dalek::x25519(*secret, *their_public));
    if bool::from(shared.ct_eq(&[0u8; 32])) {
        return Err(Error::InvalidKey);
    }
    Ok(shared)
}

// ---------------------------------------------------------------------------------------------
// ML-KEM-1024. Private keys are stored as their 64-byte FIPS 203 seed (d || z).

#[derive(Clone)]
pub struct KemKeyPair {
    pub public: Vec<u8>,
    seed: Zeroizing<[u8; KEM_SEED_LEN]>,
}

impl KemKeyPair {
    pub fn generate() -> Self {
        Self::from_seed(Zeroizing::new(random()))
    }

    pub fn from_seed(seed: Zeroizing<[u8; KEM_SEED_LEN]>) -> Self {
        let dk = DecapsulationKey::<MlKem1024>::from_seed((*seed).into());
        let public = dk.encapsulation_key().to_bytes().to_vec();
        Self { public, seed }
    }

    pub(crate) fn seed(&self) -> &[u8; KEM_SEED_LEN] {
        &self.seed
    }

    pub(crate) fn decapsulate(&self, ciphertext: &[u8]) -> Result<Secret32> {
        let dk = DecapsulationKey::<MlKem1024>::from_seed((*self.seed).into());
        let shared = dk.decapsulate_slice(ciphertext).map_err(|_| Error::Decode("KEM ciphertext"))?;
        Ok(Zeroizing::new(shared.into()))
    }
}

/// Returns (ciphertext, shared secret).
pub(crate) fn kem_encapsulate(public_key: &[u8]) -> Result<(Vec<u8>, Secret32)> {
    let ek = EncapsulationKey::<MlKem1024>::new_from_slice(public_key).map_err(|_| Error::InvalidKey)?;
    let (ciphertext, shared) = ek.encapsulate();
    Ok((ciphertext.to_vec(), Zeroizing::new(shared.into())))
}

// ---------------------------------------------------------------------------------------------
// ML-KEM-768 for the Double Ratchet's KEM steps. Also stored as a 64-byte seed.

#[derive(Clone)]
pub struct RatchetKemKeyPair {
    pub public: Vec<u8>,
    seed: Zeroizing<[u8; KEM_SEED_LEN]>,
}

impl RatchetKemKeyPair {
    pub fn generate() -> Self {
        Self::from_seed(Zeroizing::new(random()))
    }

    pub fn from_seed(seed: Zeroizing<[u8; KEM_SEED_LEN]>) -> Self {
        let dk = DecapsulationKey::<MlKem768>::from_seed((*seed).into());
        let public = dk.encapsulation_key().to_bytes().to_vec();
        Self { public, seed }
    }

    pub(crate) fn seed(&self) -> &[u8; KEM_SEED_LEN] {
        &self.seed
    }

    pub(crate) fn decapsulate(&self, ciphertext: &[u8]) -> Result<Secret32> {
        let dk = DecapsulationKey::<MlKem768>::from_seed((*self.seed).into());
        let shared = dk.decapsulate_slice(ciphertext).map_err(|_| Error::Decode("KEM ciphertext"))?;
        Ok(Zeroizing::new(shared.into()))
    }
}

/// Returns (ciphertext, shared secret).
pub(crate) fn ratchet_kem_encapsulate(public_key: &[u8]) -> Result<(Vec<u8>, Secret32)> {
    let ek = EncapsulationKey::<MlKem768>::new_from_slice(public_key).map_err(|_| Error::InvalidKey)?;
    let (ciphertext, shared) = ek.encapsulate();
    Ok((ciphertext.to_vec(), Zeroizing::new(shared.into())))
}

// ---------------------------------------------------------------------------------------------
// KDFs and MAC

pub(crate) fn hkdf_sha256(salt: &[u8], ikm: &[u8], info: &[u8], out: &mut [u8]) {
    Hkdf::<Sha256>::new(Some(salt), ikm).expand(info, out).expect("HKDF output length is valid");
}

pub(crate) fn hkdf_sha512(salt: &[u8], ikm: &[u8], info: &[u8], out: &mut [u8]) {
    Hkdf::<Sha512>::new(Some(salt), ikm).expand(info, out).expect("HKDF output length is valid");
}

pub(crate) fn hmac_sha256(key: &[u8], data: &[u8]) -> [u8; 32] {
    let mut mac = Hmac::<Sha256>::new_from_slice(key).expect("HMAC accepts any key length");
    mac.update(data);
    mac.finalize().into_bytes().into()
}

pub(crate) fn sha256(data: &[u8]) -> [u8; 32] {
    use sha2::Digest as _;
    Sha256::digest(data).into()
}

pub(crate) fn sha512(data: &[u8]) -> [u8; 64] {
    use sha2::Digest as _;
    Sha512::digest(data).into()
}

// ---------------------------------------------------------------------------------------------
// AEAD

pub(crate) fn aead_seal(key: &[u8; 32], nonce: &[u8; 12], plaintext: &[u8], ad: &[u8]) -> Vec<u8> {
    Aes256Gcm::new(key.into())
        .encrypt(&Nonce::from(*nonce), Payload { msg: plaintext, aad: ad })
        .expect("AES-GCM encryption cannot fail for in-memory buffers")
}

pub(crate) fn aead_open(key: &[u8; 32], nonce: &[u8; 12], ciphertext: &[u8], ad: &[u8]) -> Result<Vec<u8>> {
    Aes256Gcm::new(key.into())
        .decrypt(&Nonce::from(*nonce), Payload { msg: ciphertext, aad: ad })
        .map_err(|_| Error::DecryptionFailed)
}
