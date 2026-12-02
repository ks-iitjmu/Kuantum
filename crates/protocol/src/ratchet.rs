//! Double Ratchet, following <https://signal.org/docs/specifications/doubleratchet/>, with an
//! ML-KEM-768 step added to every DH ratchet step.
//!
//! The root key is seeded from the PQXDH output, so an attacker who only recorded traffic cannot
//! rebuild the chain even with a quantum computer. The KEM steps extend this to post-compromise
//! security: after a state compromise, the next round trip heals the session against a quantum
//! attacker too, not just a classical one.
//!
//! Each party advertises a ratchet KEM public key next to its ratchet DH key. When a party starts a
//! new sending chain, it encapsulates to the peer's latest KEM key and repeats the ciphertext in
//! every header of that chain (so out-of-order delivery works); the receiver decapsulates with the
//! matching secret key before replacing it:
//!
//! ```text
//! RK, CK = KDF_RK(RK, DH(DHs, DHr) || SS)    SS omitted only for the initiator's first chain,
//!                                            which the PQXDH secret already covers
//! ```

use std::collections::VecDeque;

use subtle::ConstantTimeEq as _;
use zeroize::Zeroizing;

use crate::codec::{Reader, Writer};
use crate::crypto::{
    DhKeyPair, RATCHET_KEM_CIPHERTEXT_LEN, RATCHET_KEM_PUBLIC_KEY_LEN, RatchetKemKeyPair, Secret32, aead_open,
    aead_seal, hkdf_sha256, hmac_sha256, ratchet_kem_encapsulate,
};
use crate::error::{Error, Result};

const MAX_SKIP: u32 = 1000; // max messages skipped within one chain
const MAX_STORED_SKIPPED_KEYS: usize = 2000; // cap across all chains, oldest evicted first

const RK_INFO: &[u8] = b"Kuantum_DoubleRatchet_RootKey";
const MK_INFO: &[u8] = b"Kuantum_DoubleRatchet_MessageKey";
const STATE_VERSION: u8 = 2;

/// Encoded header length when it carries a KEM ciphertext (every chain but the initiator's first).
pub(crate) const HEADER_LEN: usize = 32 + 4 + 4 + RATCHET_KEM_PUBLIC_KEY_LEN + 1 + RATCHET_KEM_CIPHERTEXT_LEN;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct MessageHeader {
    pub dh: [u8; 32],            // sender's current ratchet public key
    pub pn: u32,                 // length of the sender's previous sending chain
    pub n: u32,                  // message number in the current sending chain
    pub kem_pk: Vec<u8>,         // sender's current ratchet KEM public key (ML-KEM-768)
    pub kem_ct: Option<Vec<u8>>, // encapsulated to the receiver's KEM key; same for the whole chain
}

impl MessageHeader {
    pub(crate) fn write(&self, w: &mut Writer) {
        w.raw(&self.dh).u32(self.pn).u32(self.n).raw(&self.kem_pk);
        match &self.kem_ct {
            Some(ct) => w.u8(1).raw(ct),
            None => w.u8(0),
        };
    }

    pub(crate) fn read(r: &mut Reader) -> Result<Self> {
        Ok(Self {
            dh: r.array()?,
            pn: r.u32()?,
            n: r.u32()?,
            kem_pk: r.raw(RATCHET_KEM_PUBLIC_KEY_LEN)?.to_vec(),
            kem_ct: match r.u8()? {
                0 => None,
                1 => Some(r.raw(RATCHET_KEM_CIPHERTEXT_LEN)?.to_vec()),
                _ => return Err(Error::Decode("message header")),
            },
        })
    }
}

#[derive(Clone)]
struct SkippedKey {
    dh: [u8; 32],
    n: u32,
    message_key: Secret32,
}

#[derive(Clone)]
pub(crate) struct DoubleRatchet {
    dh_self: DhKeyPair,                  // DHs
    dh_remote: Option<[u8; 32]>,         // DHr
    kem_self: Option<RatchetKemKeyPair>, // advertised in our headers; none until the responder's first step
    kem_ct_send: Option<Vec<u8>>,        // KEM ciphertext belonging to our current sending chain
    root_key: Secret32,                  // RK
    send_chain: Option<Secret32>,        // CKs
    recv_chain: Option<Secret32>,        // CKr
    send_count: u32,                     // Ns
    recv_count: u32,                     // Nr
    prev_send_count: u32,                // PN
    skipped: VecDeque<SkippedKey>,
    associated_data: Vec<u8>,
}

impl DoubleRatchet {
    /// Alice: Bob's signed prekey acts as his first ratchet public key. Bob has no ratchet KEM key
    /// yet, so this first chain is protected by the PQXDH secret alone.
    pub fn init_initiator(
        shared_key: &Secret32,
        remote_ratchet_key: [u8; 32],
        associated_data: Vec<u8>,
    ) -> Result<Self> {
        let dh_self = DhKeyPair::generate();
        let (root_key, send_chain) = kdf_root(shared_key, &*dh_self.dh(&remote_ratchet_key)?, None);
        Ok(Self {
            dh_self,
            dh_remote: Some(remote_ratchet_key),
            kem_self: Some(RatchetKemKeyPair::generate()),
            kem_ct_send: None,
            root_key,
            send_chain: Some(send_chain),
            recv_chain: None,
            send_count: 0,
            recv_count: 0,
            prev_send_count: 0,
            skipped: VecDeque::new(),
            associated_data,
        })
    }

    /// Bob: his signed prekey pair is his first ratchet key pair.
    pub fn init_responder(shared_key: &Secret32, own_ratchet_key: DhKeyPair, associated_data: Vec<u8>) -> Self {
        Self {
            dh_self: own_ratchet_key,
            dh_remote: None,
            kem_self: None,
            kem_ct_send: None,
            root_key: shared_key.clone(),
            send_chain: None,
            recv_chain: None,
            send_count: 0,
            recv_count: 0,
            prev_send_count: 0,
            skipped: VecDeque::new(),
            associated_data,
        }
    }

    pub fn encrypt(&mut self, plaintext: &[u8]) -> Result<(MessageHeader, Vec<u8>)> {
        let (Some(chain), Some(kem_self)) = (self.send_chain.as_mut(), &self.kem_self) else {
            return Err(Error::NotReadyToSend);
        };
        let message_key = kdf_chain(chain);
        let header = MessageHeader {
            dh: self.dh_self.public,
            pn: self.prev_send_count,
            n: self.send_count,
            kem_pk: kem_self.public.clone(),
            kem_ct: self.kem_ct_send.clone(),
        };
        self.send_count = self.send_count.checked_add(1).ok_or(Error::TooManySkipped)?;
        let ciphertext = seal(&message_key, plaintext, &self.ad_for(&header));
        Ok((header, ciphertext))
    }

    /// On any error the state is left untouched, so forged messages cannot desynchronise us.
    pub fn decrypt(&mut self, header: &MessageHeader, ciphertext: &[u8]) -> Result<Vec<u8>> {
        // Common case: next message in the current receiving chain. No clone, no KEM operations;
        // the header's KEM fields are authenticated as associated data.
        if self.dh_remote.is_some_and(|dh| bool::from(dh.ct_eq(&header.dh)))
            && header.n == self.recv_count
            && let Some(chain) = &self.recv_chain
        {
            let mut next_chain = chain.clone();
            let message_key = kdf_chain(&mut next_chain);
            let plaintext = open(&message_key, ciphertext, &self.ad_for(header))?;
            self.recv_chain = Some(next_chain);
            self.recv_count += 1;
            return Ok(plaintext);
        }
        let mut draft = self.clone();
        let plaintext = draft.decrypt_slow(header, ciphertext)?;
        *self = draft;
        Ok(plaintext)
    }

    fn decrypt_slow(&mut self, header: &MessageHeader, ciphertext: &[u8]) -> Result<Vec<u8>> {
        let ad = self.ad_for(header);

        if let Some(i) = self.skipped.iter().position(|k| k.n == header.n && bool::from(k.dh.ct_eq(&header.dh))) {
            let key = self.skipped.remove(i).expect("index from position()");
            return open(&key.message_key, ciphertext, &ad);
        }

        if !self.dh_remote.is_some_and(|dh| bool::from(dh.ct_eq(&header.dh))) {
            self.skip_message_keys(header.pn)?;
            self.dh_ratchet_step(header)?;
        }
        self.skip_message_keys(header.n)?;

        let chain = self.recv_chain.as_mut().expect("receiving chain exists after a DH ratchet step");
        let message_key = kdf_chain(chain);
        self.recv_count += 1;
        open(&message_key, ciphertext, &ad)
    }

    fn skip_message_keys(&mut self, until: u32) -> Result<()> {
        if until.saturating_sub(self.recv_count) > MAX_SKIP {
            return Err(Error::TooManySkipped);
        }
        let (Some(chain), Some(dh)) = (self.recv_chain.as_mut(), self.dh_remote) else {
            return Ok(());
        };
        while self.recv_count < until {
            self.skipped.push_back(SkippedKey { dh, n: self.recv_count, message_key: kdf_chain(chain) });
            self.recv_count += 1;
            if self.skipped.len() > MAX_STORED_SKIPPED_KEYS {
                self.skipped.pop_front();
            }
        }
        Ok(())
    }

    fn dh_ratchet_step(&mut self, header: &MessageHeader) -> Result<()> {
        // Decapsulate with the KEM key the peer saw in our headers, before replacing it. Once we
        // have advertised a key, every new chain from the peer must carry a ciphertext for it.
        let kem_recv = match (&self.kem_self, &header.kem_ct) {
            (Some(kem), Some(ct)) => Some(kem.decapsulate(ct)?),
            (None, None) => None,
            _ => return Err(Error::DecryptionFailed),
        };
        let remote = header.dh;
        self.prev_send_count = self.send_count;
        self.send_count = 0;
        self.recv_count = 0;
        self.dh_remote = Some(remote);
        let (root_key, recv_chain) = kdf_root(&self.root_key, &*self.dh_self.dh(&remote)?, kem_recv.as_ref());

        self.dh_self = DhKeyPair::generate();
        self.kem_self = Some(RatchetKemKeyPair::generate());
        let (kem_ct, kem_send) = ratchet_kem_encapsulate(&header.kem_pk)?;
        let (root_key, send_chain) = kdf_root(&root_key, &*self.dh_self.dh(&remote)?, Some(&kem_send));
        self.kem_ct_send = Some(kem_ct);
        self.root_key = root_key;
        self.recv_chain = Some(recv_chain);
        self.send_chain = Some(send_chain);
        Ok(())
    }

    fn ad_for(&self, header: &MessageHeader) -> Vec<u8> {
        let mut w = Writer::with_capacity(self.associated_data.len() + HEADER_LEN);
        w.raw(&self.associated_data);
        header.write(&mut w);
        w.finish()
    }

    // ---- Persistence ----

    pub fn write(&self, w: &mut Writer) {
        w.u8(STATE_VERSION);
        w.raw(&**self.dh_self.secret());
        write_opt32(w, self.dh_remote.as_ref());
        // ML-KEM keys are stored as 64-byte seeds; the public key is recomputed on load.
        match &self.kem_self {
            Some(k) => w.u8(1).raw(k.seed()),
            None => w.u8(0),
        };
        match &self.kem_ct_send {
            Some(ct) => w.u8(1).raw(ct),
            None => w.u8(0),
        };
        w.raw(&*self.root_key);
        write_opt32(w, self.send_chain.as_deref());
        write_opt32(w, self.recv_chain.as_deref());
        w.u32(self.send_count).u32(self.recv_count).u32(self.prev_send_count);
        w.u32(self.skipped.len() as u32);
        for k in &self.skipped {
            w.raw(&k.dh).u32(k.n).raw(&*k.message_key);
        }
        w.bytes(&self.associated_data);
    }

    pub fn read(r: &mut Reader) -> Result<Self> {
        r.version(STATE_VERSION)?;
        let dh_self = DhKeyPair::from_secret(Zeroizing::new(r.array()?));
        let dh_remote = read_opt32(r)?.map(|k| *k);
        let kem_self = match r.u8()? {
            0 => None,
            1 => Some(RatchetKemKeyPair::from_seed(Zeroizing::new(r.array()?))),
            _ => return Err(Error::Decode("ratchet state")),
        };
        let kem_ct_send = match r.u8()? {
            0 => None,
            1 => Some(r.raw(RATCHET_KEM_CIPHERTEXT_LEN)?.to_vec()),
            _ => return Err(Error::Decode("ratchet state")),
        };
        let root_key = Zeroizing::new(r.array()?);
        let send_chain = read_opt32(r)?;
        let recv_chain = read_opt32(r)?;
        let (send_count, recv_count, prev_send_count) = (r.u32()?, r.u32()?, r.u32()?);
        let skipped_len = r.count(68)?;
        let mut skipped = VecDeque::with_capacity(skipped_len);
        for _ in 0..skipped_len {
            skipped.push_back(SkippedKey { dh: r.array()?, n: r.u32()?, message_key: Zeroizing::new(r.array()?) });
        }
        let associated_data = r.bytes()?.to_vec();
        Ok(Self {
            dh_self,
            dh_remote,
            kem_self,
            kem_ct_send,
            root_key,
            send_chain,
            recv_chain,
            send_count,
            recv_count,
            prev_send_count,
            skipped,
            associated_data,
        })
    }
}

fn write_opt32(w: &mut Writer, v: Option<&[u8; 32]>) {
    match v {
        Some(v) => w.u8(1).raw(v),
        None => w.u8(0),
    };
}

fn read_opt32(r: &mut Reader) -> Result<Option<Secret32>> {
    match r.u8()? {
        0 => Ok(None),
        1 => Ok(Some(Zeroizing::new(r.array()?))),
        _ => Err(Error::Decode("ratchet state")),
    }
}

/// KDF_RK: HKDF keyed by the root key, input = DH output || KEM shared secret (when present).
/// Returns (new root key, chain key).
fn kdf_root(root_key: &[u8; 32], dh_out: &[u8; 32], kem_out: Option<&Secret32>) -> (Secret32, Secret32) {
    let mut ikm = Zeroizing::new([0u8; 64]);
    ikm[..32].copy_from_slice(dh_out);
    let ikm_len = match kem_out {
        Some(ss) => {
            ikm[32..].copy_from_slice(&**ss);
            64
        }
        None => 32,
    };
    let mut okm = Zeroizing::new([0u8; 64]);
    hkdf_sha256(root_key, &ikm[..ikm_len], RK_INFO, &mut *okm);
    let (rk, ck) = okm.split_at(32);
    (Zeroizing::new(rk.try_into().unwrap()), Zeroizing::new(ck.try_into().unwrap()))
}

/// KDF_CK: advances the chain key in place and returns the message key.
fn kdf_chain(chain_key: &mut Secret32) -> Secret32 {
    let message_key = Zeroizing::new(hmac_sha256(&**chain_key, &[0x01]));
    *chain_key = Zeroizing::new(hmac_sha256(&**chain_key, &[0x02]));
    message_key
}

/// Each message key is used exactly once, so a nonce derived from it is safe.
fn message_cipher_keys(message_key: &[u8; 32]) -> (Secret32, [u8; 12]) {
    let mut okm = Zeroizing::new([0u8; 44]);
    hkdf_sha256(&[0u8; 32], message_key, MK_INFO, &mut *okm);
    (Zeroizing::new(okm[..32].try_into().unwrap()), okm[32..].try_into().unwrap())
}

fn seal(message_key: &[u8; 32], plaintext: &[u8], ad: &[u8]) -> Vec<u8> {
    let (key, nonce) = message_cipher_keys(message_key);
    aead_seal(&key, &nonce, plaintext, ad)
}

fn open(message_key: &[u8; 32], ciphertext: &[u8], ad: &[u8]) -> Result<Vec<u8>> {
    let (key, nonce) = message_cipher_keys(message_key);
    aead_open(&key, &nonce, ciphertext, ad)
}
