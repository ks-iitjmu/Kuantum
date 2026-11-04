//! Double Ratchet, following <https://signal.org/docs/specifications/doubleratchet/>.
//!
//! The root key is seeded from the PQXDH output, so even if X25519 is later broken by a quantum
//! computer, an attacker who only recorded traffic cannot rebuild the chain: every root-key step
//! mixes in the previous (post-quantum protected) root key.

use std::collections::VecDeque;

use subtle::ConstantTimeEq as _;
use zeroize::Zeroizing;

use crate::codec::{Reader, Writer};
use crate::crypto::{DhKeyPair, Secret32, aead_open, aead_seal, hkdf_sha256, hmac_sha256};
use crate::error::{Error, Result};

const MAX_SKIP: u32 = 1000; // max messages skipped within one chain
const MAX_STORED_SKIPPED_KEYS: usize = 2000; // cap across all chains, oldest evicted first

const RK_INFO: &[u8] = b"Kuantum_DoubleRatchet_RootKey";
const MK_INFO: &[u8] = b"Kuantum_DoubleRatchet_MessageKey";
const STATE_VERSION: u8 = 1;

pub(crate) const HEADER_LEN: usize = 32 + 4 + 4;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct MessageHeader {
    pub dh: [u8; 32], // sender's current ratchet public key
    pub pn: u32,      // length of the sender's previous sending chain
    pub n: u32,       // message number in the current sending chain
}

impl MessageHeader {
    pub(crate) fn write(&self, w: &mut Writer) {
        w.raw(&self.dh).u32(self.pn).u32(self.n);
    }

    pub(crate) fn read(r: &mut Reader) -> Result<Self> {
        Ok(Self { dh: r.array()?, pn: r.u32()?, n: r.u32()? })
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
    dh_self: DhKeyPair,           // DHs
    dh_remote: Option<[u8; 32]>,  // DHr
    root_key: Secret32,           // RK
    send_chain: Option<Secret32>, // CKs
    recv_chain: Option<Secret32>, // CKr
    send_count: u32,              // Ns
    recv_count: u32,              // Nr
    prev_send_count: u32,         // PN
    skipped: VecDeque<SkippedKey>,
    associated_data: Vec<u8>,
}

impl DoubleRatchet {
    /// Alice: Bob's signed prekey acts as his first ratchet public key.
    pub fn init_initiator(
        shared_key: &Secret32,
        remote_ratchet_key: [u8; 32],
        associated_data: Vec<u8>,
    ) -> Result<Self> {
        let dh_self = DhKeyPair::generate();
        let (root_key, send_chain) = kdf_root(shared_key, &*dh_self.dh(&remote_ratchet_key)?);
        Ok(Self {
            dh_self,
            dh_remote: Some(remote_ratchet_key),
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
        let chain = self.send_chain.as_mut().ok_or(Error::NotReadyToSend)?;
        let message_key = kdf_chain(chain);
        let header = MessageHeader { dh: self.dh_self.public, pn: self.prev_send_count, n: self.send_count };
        self.send_count = self.send_count.checked_add(1).ok_or(Error::TooManySkipped)?;
        Ok((header, seal(&message_key, plaintext, &self.ad_for(&header))))
    }

    /// On any error the state is left untouched, so forged messages cannot desynchronise us.
    pub fn decrypt(&mut self, header: &MessageHeader, ciphertext: &[u8]) -> Result<Vec<u8>> {
        // Common case: next message in the current receiving chain. No clone needed.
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
            self.dh_ratchet_step(header.dh)?;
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

    fn dh_ratchet_step(&mut self, remote: [u8; 32]) -> Result<()> {
        self.prev_send_count = self.send_count;
        self.send_count = 0;
        self.recv_count = 0;
        self.dh_remote = Some(remote);
        let (root_key, recv_chain) = kdf_root(&self.root_key, &*self.dh_self.dh(&remote)?);
        self.dh_self = DhKeyPair::generate();
        let (root_key, send_chain) = kdf_root(&root_key, &*self.dh_self.dh(&remote)?);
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

/// KDF_RK: HKDF keyed by the root key, input = DH output. Returns (new root key, chain key).
fn kdf_root(root_key: &[u8; 32], dh_out: &[u8; 32]) -> (Secret32, Secret32) {
    let mut okm = Zeroizing::new([0u8; 64]);
    hkdf_sha256(root_key, dh_out, RK_INFO, &mut *okm);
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
