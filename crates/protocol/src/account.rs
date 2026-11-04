//! A user's long-term identity plus all of their private prekeys.
//! Lives on the device only; the public halves are uploaded to the server.

use std::collections::BTreeMap;
use std::time::{SystemTime, UNIX_EPOCH};

use zeroize::Zeroizing;

use crate::codec::{Reader, Writer};
use crate::crypto::{DhKeyPair, IdentityKeyPair, KEM_SEED_LEN, KemKeyPair};
use crate::error::{Error, Result};
use crate::pqxdh::{KemPreKeyPublic, OneTimePreKeyPublic, PqxdhHeader, SignedPreKeyPublic, encode_kem, encode_x25519};

const ACCOUNT_VERSION: u8 = 1;
const UPLOAD_VERSION: u8 = 1;
pub const DEFAULT_ONE_TIME_KEYS: u32 = 100;

struct StoredSignedPreKey {
    key: DhKeyPair,
    signature: [u8; 64],
    created_at: u64, // unix seconds
}

struct StoredKemPreKey {
    key: KemKeyPair,
    signature: [u8; 64],
    last_resort: bool,
}

/// Everything public the server needs. It must hand out each one-time key at most once.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PreKeyUpload {
    pub identity_key: [u8; 32],
    pub signed_pre_key: SignedPreKeyPublic,
    pub last_resort_kem_pre_key: KemPreKeyPublic,
    pub one_time_kem_pre_keys: Vec<KemPreKeyPublic>,
    pub one_time_pre_keys: Vec<OneTimePreKeyPublic>,
}

pub(crate) struct ResolvedPreKeys<'a> {
    pub signed_pre_key: &'a DhKeyPair,
    pub kem_pre_key: &'a KemKeyPair,
    pub one_time_pre_key: Option<&'a DhKeyPair>,
}

pub struct Account {
    identity: IdentityKeyPair,
    signed_pre_keys: BTreeMap<u32, StoredSignedPreKey>,
    kem_pre_keys: BTreeMap<u32, StoredKemPreKey>,
    one_time_pre_keys: BTreeMap<u32, DhKeyPair>,
    current_signed_pre_key_id: u32,
    last_resort_kem_pre_key_id: u32,
    next_id: u32,
}

impl Account {
    pub fn create(one_time_key_count: u32) -> Self {
        let mut account = Self {
            identity: IdentityKeyPair::generate(),
            signed_pre_keys: BTreeMap::new(),
            kem_pre_keys: BTreeMap::new(),
            one_time_pre_keys: BTreeMap::new(),
            current_signed_pre_key_id: 0,
            last_resort_kem_pre_key_id: 0,
            next_id: 1,
        };
        account.rotate_signed_pre_key();
        account.last_resort_kem_pre_key_id = account.add_kem_pre_key(true).id;
        account.generate_one_time_pre_keys(one_time_key_count);
        account.generate_one_time_kem_pre_keys(one_time_key_count);
        account
    }

    pub fn identity(&self) -> &IdentityKeyPair {
        &self.identity
    }

    pub fn identity_key(&self) -> [u8; 32] {
        self.identity.public_key()
    }

    /// The full set of public keys, for registration with the server.
    pub fn pre_key_upload(&self) -> PreKeyUpload {
        PreKeyUpload {
            identity_key: self.identity_key(),
            signed_pre_key: self.signed_public(self.current_signed_pre_key_id),
            last_resort_kem_pre_key: self.kem_public(self.last_resort_kem_pre_key_id),
            one_time_kem_pre_keys: self
                .kem_pre_keys
                .iter()
                .filter(|(_, k)| !k.last_resort)
                .map(|(&id, _)| self.kem_public(id))
                .collect(),
            one_time_pre_keys: self
                .one_time_pre_keys
                .iter()
                .map(|(&id, k)| OneTimePreKeyPublic { id, public_key: k.public })
                .collect(),
        }
    }

    /// Signal rotates the signed prekey every week or so. Old ones are kept briefly for in-flight messages.
    pub fn rotate_signed_pre_key(&mut self) -> SignedPreKeyPublic {
        let id = self.take_id();
        let key = DhKeyPair::generate();
        let signature = self.identity.sign(&encode_x25519(&key.public));
        self.signed_pre_keys.insert(id, StoredSignedPreKey { key, signature, created_at: now() });
        self.current_signed_pre_key_id = id;
        self.signed_public(id)
    }

    /// Drops signed prekeys (other than the current one) older than `max_age_secs`.
    pub fn prune_signed_pre_keys(&mut self, max_age_secs: u64) {
        let cutoff = now().saturating_sub(max_age_secs);
        let current = self.current_signed_pre_key_id;
        self.signed_pre_keys.retain(|&id, k| id == current || k.created_at >= cutoff);
    }

    /// New one-time X25519 prekeys. Upload the returned public halves when the server runs low.
    pub fn generate_one_time_pre_keys(&mut self, count: u32) -> Vec<OneTimePreKeyPublic> {
        (0..count)
            .map(|_| {
                let id = self.take_id();
                let key = DhKeyPair::generate();
                let public = OneTimePreKeyPublic { id, public_key: key.public };
                self.one_time_pre_keys.insert(id, key);
                public
            })
            .collect()
    }

    /// New one-time ML-KEM prekeys. Upload the returned public halves when the server runs low.
    pub fn generate_one_time_kem_pre_keys(&mut self, count: u32) -> Vec<KemPreKeyPublic> {
        (0..count).map(|_| self.add_kem_pre_key(false)).collect()
    }

    /// Looks up the private keys named in an incoming PQXDH header without deleting them.
    pub(crate) fn resolve_pre_keys(&self, header: &PqxdhHeader) -> Result<ResolvedPreKeys<'_>> {
        let signed = self.signed_pre_keys.get(&header.signed_pre_key_id).ok_or(Error::UnknownPreKey)?;
        let kem = self.kem_pre_keys.get(&header.kem_pre_key_id).ok_or(Error::UnknownPreKey)?;
        let one_time = match header.one_time_pre_key_id {
            Some(id) => Some(self.one_time_pre_keys.get(&id).ok_or(Error::UnknownPreKey)?),
            None => None,
        };
        Ok(ResolvedPreKeys { signed_pre_key: &signed.key, kem_pre_key: &kem.key, one_time_pre_key: one_time })
    }

    /// Called once the first message decrypted successfully: one-time keys must never be reused.
    /// Secrets are zeroized when dropped.
    pub(crate) fn consume_pre_keys(&mut self, header: &PqxdhHeader) {
        if self.kem_pre_keys.get(&header.kem_pre_key_id).is_some_and(|k| !k.last_resort) {
            self.kem_pre_keys.remove(&header.kem_pre_key_id);
        }
        if let Some(id) = header.one_time_pre_key_id {
            self.one_time_pre_keys.remove(&id);
        }
    }

    fn add_kem_pre_key(&mut self, last_resort: bool) -> KemPreKeyPublic {
        let id = self.take_id();
        let key = KemKeyPair::generate();
        let signature = self.identity.sign(&encode_kem(&key.public));
        self.kem_pre_keys.insert(id, StoredKemPreKey { key, signature, last_resort });
        self.kem_public(id)
    }

    fn signed_public(&self, id: u32) -> SignedPreKeyPublic {
        let k = &self.signed_pre_keys[&id];
        SignedPreKeyPublic { id, public_key: k.key.public, signature: k.signature }
    }

    fn kem_public(&self, id: u32) -> KemPreKeyPublic {
        let k = &self.kem_pre_keys[&id];
        KemPreKeyPublic { id, public_key: k.key.public.clone(), signature: k.signature }
    }

    fn take_id(&mut self) -> u32 {
        let id = self.next_id;
        self.next_id = self.next_id.checked_add(1).expect("prekey id space exhausted");
        id
    }

    // ---- Persistence: store these bytes in encrypted storage (e.g. Android Keystore-wrapped) ----

    pub fn to_bytes(&self) -> Zeroizing<Vec<u8>> {
        let mut w = Writer::default();
        w.u8(ACCOUNT_VERSION).raw(&*self.identity.seed());
        w.u32(self.current_signed_pre_key_id).u32(self.last_resort_kem_pre_key_id).u32(self.next_id);
        w.u32(self.signed_pre_keys.len() as u32);
        for (&id, k) in &self.signed_pre_keys {
            w.u32(id).raw(&**k.key.secret()).raw(&k.signature).u64(k.created_at);
        }
        // ML-KEM keys are stored as 64-byte seeds; public keys are recomputed on load.
        w.u32(self.kem_pre_keys.len() as u32);
        for (&id, k) in &self.kem_pre_keys {
            w.u32(id).raw(k.key.seed()).raw(&k.signature).u8(k.last_resort as u8);
        }
        w.u32(self.one_time_pre_keys.len() as u32);
        for (&id, k) in &self.one_time_pre_keys {
            w.u32(id).raw(&**k.secret());
        }
        Zeroizing::new(w.finish())
    }

    pub fn from_bytes(bytes: &[u8]) -> Result<Self> {
        let mut r = Reader::new(bytes, "account");
        r.version(ACCOUNT_VERSION)?;
        let identity = IdentityKeyPair::from_seed(&Zeroizing::new(r.array()?));
        let (current_signed_pre_key_id, last_resort_kem_pre_key_id, next_id) = (r.u32()?, r.u32()?, r.u32()?);

        let mut signed_pre_keys = BTreeMap::new();
        for _ in 0..r.count(4 + 32 + 64 + 8)? {
            let id = r.u32()?;
            let key = DhKeyPair::from_secret(Zeroizing::new(r.array()?));
            signed_pre_keys.insert(id, StoredSignedPreKey { key, signature: r.array()?, created_at: r.u64()? });
        }
        let mut kem_pre_keys = BTreeMap::new();
        for _ in 0..r.count(4 + KEM_SEED_LEN + 64 + 1)? {
            let id = r.u32()?;
            let key = KemKeyPair::from_seed(Zeroizing::new(r.array()?));
            kem_pre_keys.insert(id, StoredKemPreKey { key, signature: r.array()?, last_resort: r.u8()? == 1 });
        }
        let mut one_time_pre_keys = BTreeMap::new();
        for _ in 0..r.count(4 + 32)? {
            let id = r.u32()?;
            one_time_pre_keys.insert(id, DhKeyPair::from_secret(Zeroizing::new(r.array()?)));
        }
        r.finish()?;

        if !signed_pre_keys.contains_key(&current_signed_pre_key_id)
            || !kem_pre_keys.contains_key(&last_resort_kem_pre_key_id)
        {
            return Err(Error::Decode("account"));
        }
        Ok(Self {
            identity,
            signed_pre_keys,
            kem_pre_keys,
            one_time_pre_keys,
            current_signed_pre_key_id,
            last_resort_kem_pre_key_id,
            next_id,
        })
    }
}

impl PreKeyUpload {
    pub fn encode(&self) -> Vec<u8> {
        let mut w = Writer::default();
        w.u8(UPLOAD_VERSION).raw(&self.identity_key);
        w.u32(self.signed_pre_key.id).raw(&self.signed_pre_key.public_key).raw(&self.signed_pre_key.signature);
        write_kem(&mut w, &self.last_resort_kem_pre_key);
        w.u32(self.one_time_kem_pre_keys.len() as u32);
        self.one_time_kem_pre_keys.iter().for_each(|k| write_kem(&mut w, k));
        w.u32(self.one_time_pre_keys.len() as u32);
        for k in &self.one_time_pre_keys {
            w.u32(k.id).raw(&k.public_key);
        }
        w.finish()
    }

    /// Parses and verifies every signature, so the server never stores keys the owner didn't sign.
    pub fn decode(bytes: &[u8]) -> Result<Self> {
        use crate::crypto::KEM_PUBLIC_KEY_LEN;
        let mut r = Reader::new(bytes, "prekey upload");
        r.version(UPLOAD_VERSION)?;
        let identity_key = r.array()?;
        let signed_pre_key = SignedPreKeyPublic { id: r.u32()?, public_key: r.array()?, signature: r.array()? };
        let last_resort_kem_pre_key = read_kem(&mut r)?;
        let one_time_kem_pre_keys =
            (0..r.count(4 + KEM_PUBLIC_KEY_LEN + 64)?).map(|_| read_kem(&mut r)).collect::<Result<Vec<_>>>()?;
        let one_time_pre_keys = (0..r.count(4 + 32)?)
            .map(|_| Ok(OneTimePreKeyPublic { id: r.u32()?, public_key: r.array()? }))
            .collect::<Result<Vec<_>>>()?;
        r.finish()?;

        let upload =
            Self { identity_key, signed_pre_key, last_resort_kem_pre_key, one_time_kem_pre_keys, one_time_pre_keys };
        upload.verify()?;
        Ok(upload)
    }

    fn verify(&self) -> Result<()> {
        use crate::crypto::verify;
        let spk = &self.signed_pre_key;
        if !verify(&self.identity_key, &encode_x25519(&spk.public_key), &spk.signature) {
            return Err(Error::InvalidSignature("signed prekey"));
        }
        for k in std::iter::once(&self.last_resort_kem_pre_key).chain(&self.one_time_kem_pre_keys) {
            if !verify(&self.identity_key, &encode_kem(&k.public_key), &k.signature) {
                return Err(Error::InvalidSignature("KEM prekey"));
            }
        }
        Ok(())
    }
}

fn write_kem(w: &mut Writer, k: &KemPreKeyPublic) {
    w.u32(k.id).raw(&k.public_key).raw(&k.signature);
}

fn read_kem(r: &mut Reader) -> Result<KemPreKeyPublic> {
    Ok(KemPreKeyPublic {
        id: r.u32()?,
        public_key: r.raw(crate::crypto::KEM_PUBLIC_KEY_LEN)?.to_vec(),
        signature: r.array()?,
    })
}

fn now() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_secs())
}
