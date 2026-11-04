//! PQXDH: Post-Quantum Extended Diffie-Hellman key agreement,
//! following <https://signal.org/docs/specifications/pqxdh/>.
//!
//! ```text
//! DH1 = DH(IK_A, SPK_B)    DH2 = DH(EK_A, IK_B)    DH3 = DH(EK_A, SPK_B)
//! DH4 = DH(EK_A, OPK_B)    (only if a one-time prekey was available)
//! (CT, SS) = ML-KEM-1024.Encaps(PQPK_B)
//! SK = HKDF-SHA512(F || DH1 || DH2 || DH3 [|| DH4] || SS)
//! ```
//!
//! An attacker has to break BOTH X25519 and ML-KEM to recover SK, so recorded traffic stays
//! safe against a future quantum computer ("harvest now, decrypt later").

use zeroize::Zeroizing;

use crate::codec::{Reader, Writer};
use crate::crypto::{
    DhKeyPair, IdentityKeyPair, KEM_CIPHERTEXT_LEN, KEM_PUBLIC_KEY_LEN, KEY_TYPE_ML_KEM_1024, KEY_TYPE_X25519,
    KemKeyPair, Secret32, hkdf_sha512, identity_dh_public, kem_encapsulate, verify,
};
use crate::error::{Error, Result};

const INFO: &[u8] = b"Kuantum_PQXDH_CURVE25519_SHA-512_ML-KEM-1024";
const F: [u8; 32] = [0xff; 32]; // domain separation from XEdDSA, as in the spec
const SALT: [u8; 64] = [0; 64]; // zero-filled, hash output length
const BUNDLE_VERSION: u8 = 1;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SignedPreKeyPublic {
    pub id: u32,
    pub public_key: [u8; 32],
    pub signature: [u8; 64],
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct KemPreKeyPublic {
    pub id: u32,
    pub public_key: Vec<u8>, // KEM_PUBLIC_KEY_LEN bytes
    pub signature: [u8; 64],
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct OneTimePreKeyPublic {
    pub id: u32,
    pub public_key: [u8; 32],
}

/// What the server hands to Alice so she can start a session with Bob.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PreKeyBundle {
    pub identity_key: [u8; 32],
    pub signed_pre_key: SignedPreKeyPublic,
    pub kem_pre_key: KemPreKeyPublic, // one-time if available, else last-resort
    pub one_time_pre_key: Option<OneTimePreKeyPublic>,
}

/// Sent by Alice alongside her first message(s) so Bob can derive the same key.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PqxdhHeader {
    pub identity_key: [u8; 32],
    pub ephemeral_key: [u8; 32],
    pub kem_ciphertext: Vec<u8>, // KEM_CIPHERTEXT_LEN bytes
    pub signed_pre_key_id: u32,
    pub kem_pre_key_id: u32,
    pub one_time_pre_key_id: Option<u32>,
}

pub(crate) struct PqxdhOutput {
    pub shared_key: Secret32,     // becomes the Double Ratchet root key
    pub associated_data: Vec<u8>, // IK_A || IK_B, bound into every message
}

pub(crate) fn encode_x25519(public_key: &[u8; 32]) -> Vec<u8> {
    [&[KEY_TYPE_X25519][..], public_key].concat()
}

pub(crate) fn encode_kem(public_key: &[u8]) -> Vec<u8> {
    [&[KEY_TYPE_ML_KEM_1024][..], public_key].concat()
}

impl PreKeyBundle {
    /// Checks both prekey signatures against the identity key.
    pub fn verify(&self) -> Result<()> {
        let spk = &self.signed_pre_key;
        if !verify(&self.identity_key, &encode_x25519(&spk.public_key), &spk.signature) {
            return Err(Error::InvalidSignature("signed prekey"));
        }
        let kem = &self.kem_pre_key;
        if !verify(&self.identity_key, &encode_kem(&kem.public_key), &kem.signature) {
            return Err(Error::InvalidSignature("KEM prekey"));
        }
        Ok(())
    }

    pub fn encode(&self) -> Vec<u8> {
        let mut w = Writer::with_capacity(1 + 32 + 100 + KEM_PUBLIC_KEY_LEN + 100);
        w.u8(BUNDLE_VERSION).raw(&self.identity_key);
        w.u32(self.signed_pre_key.id).raw(&self.signed_pre_key.public_key).raw(&self.signed_pre_key.signature);
        w.u32(self.kem_pre_key.id).raw(&self.kem_pre_key.public_key).raw(&self.kem_pre_key.signature);
        match &self.one_time_pre_key {
            Some(k) => w.u8(1).u32(k.id).raw(&k.public_key),
            None => w.u8(0),
        };
        w.finish()
    }

    /// Parses a bundle from the server. Signatures are checked by `Session::initiate`.
    pub fn decode(bytes: &[u8]) -> Result<Self> {
        let mut r = Reader::new(bytes, "prekey bundle");
        r.version(BUNDLE_VERSION)?;
        let bundle = Self {
            identity_key: r.array()?,
            signed_pre_key: SignedPreKeyPublic { id: r.u32()?, public_key: r.array()?, signature: r.array()? },
            kem_pre_key: KemPreKeyPublic {
                id: r.u32()?,
                public_key: r.raw(KEM_PUBLIC_KEY_LEN)?.to_vec(),
                signature: r.array()?,
            },
            one_time_pre_key: match r.u8()? {
                0 => None,
                1 => Some(OneTimePreKeyPublic { id: r.u32()?, public_key: r.array()? }),
                _ => return Err(Error::Decode("prekey bundle")),
            },
        };
        r.finish()?;
        Ok(bundle)
    }
}

impl PqxdhHeader {
    pub(crate) fn write(&self, w: &mut Writer) {
        w.raw(&self.identity_key).raw(&self.ephemeral_key).raw(&self.kem_ciphertext);
        w.u32(self.signed_pre_key_id).u32(self.kem_pre_key_id).opt_u32(self.one_time_pre_key_id);
    }

    pub(crate) fn read(r: &mut Reader) -> Result<Self> {
        Ok(Self {
            identity_key: r.array()?,
            ephemeral_key: r.array()?,
            kem_ciphertext: r.raw(KEM_CIPHERTEXT_LEN)?.to_vec(),
            signed_pre_key_id: r.u32()?,
            kem_pre_key_id: r.u32()?,
            one_time_pre_key_id: r.opt_u32()?,
        })
    }
}

/// Alice's side. Verifies the bundle, then derives the shared key and the header to send.
pub(crate) fn initiate(identity: &IdentityKeyPair, bundle: &PreKeyBundle) -> Result<(PqxdhOutput, PqxdhHeader)> {
    bundle.verify()?;
    let ik_b = identity_dh_public(&bundle.identity_key)?;
    let spk_b = &bundle.signed_pre_key.public_key;
    let ephemeral = DhKeyPair::generate();

    let dh1 = identity.dh(spk_b)?;
    let dh2 = ephemeral.dh(&ik_b)?;
    let dh3 = ephemeral.dh(spk_b)?;
    let dh4 = bundle.one_time_pre_key.as_ref().map(|k| ephemeral.dh(&k.public_key)).transpose()?;
    let (kem_ciphertext, ss) = kem_encapsulate(&bundle.kem_pre_key.public_key)?;

    let output = PqxdhOutput {
        shared_key: derive_shared_key(&dh1, &dh2, &dh3, dh4.as_ref(), &ss),
        associated_data: [identity.public_key(), bundle.identity_key].concat(),
    };
    let header = PqxdhHeader {
        identity_key: identity.public_key(),
        ephemeral_key: ephemeral.public,
        kem_ciphertext,
        signed_pre_key_id: bundle.signed_pre_key.id,
        kem_pre_key_id: bundle.kem_pre_key.id,
        one_time_pre_key_id: bundle.one_time_pre_key.as_ref().map(|k| k.id),
    };
    Ok((output, header))
}

/// Bob's side, using the private prekeys named in Alice's header.
pub(crate) fn respond(
    identity: &IdentityKeyPair,
    header: &PqxdhHeader,
    signed_pre_key: &DhKeyPair,
    kem_pre_key: &KemKeyPair,
    one_time_pre_key: Option<&DhKeyPair>,
) -> Result<PqxdhOutput> {
    if header.one_time_pre_key_id.is_some() != one_time_pre_key.is_some() {
        return Err(Error::PreKeyMismatch);
    }
    let ik_a = identity_dh_public(&header.identity_key)?;

    let dh1 = signed_pre_key.dh(&ik_a)?;
    let dh2 = identity.dh(&header.ephemeral_key)?;
    let dh3 = signed_pre_key.dh(&header.ephemeral_key)?;
    let dh4 = one_time_pre_key.map(|k| k.dh(&header.ephemeral_key)).transpose()?;
    let ss = kem_pre_key.decapsulate(&header.kem_ciphertext)?;

    Ok(PqxdhOutput {
        shared_key: derive_shared_key(&dh1, &dh2, &dh3, dh4.as_ref(), &ss),
        associated_data: [header.identity_key, identity.public_key()].concat(),
    })
}

fn derive_shared_key(
    dh1: &[u8; 32],
    dh2: &[u8; 32],
    dh3: &[u8; 32],
    dh4: Option<&Secret32>,
    ss: &[u8; 32],
) -> Secret32 {
    let mut ikm = Zeroizing::new(Vec::with_capacity(32 * 6));
    ikm.extend_from_slice(&F);
    ikm.extend_from_slice(dh1);
    ikm.extend_from_slice(dh2);
    ikm.extend_from_slice(dh3);
    if let Some(dh4) = dh4 {
        ikm.extend_from_slice(&**dh4);
    }
    ikm.extend_from_slice(ss);
    let mut sk = Zeroizing::new([0u8; 32]);
    hkdf_sha512(&SALT, &ikm, INFO, &mut *sk);
    sk
}
