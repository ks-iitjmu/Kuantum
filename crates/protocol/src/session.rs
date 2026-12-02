//! A 1:1 encrypted conversation: PQXDH to start, Double Ratchet for every message after.
//!
//! Wire format of an encrypted message (`Envelope::encode`):
//! ```text
//! version(1) = 2 | type(1)
//!   type 1 (prekey):  PqxdhHeader | MessageHeader | ciphertext
//!   type 2 (message): MessageHeader | ciphertext
//! PqxdhHeader   = identity(32) ephemeral(32) kem_ct(1568) spk_id(4) kem_id(4) has_opk(1) [opk_id(4)]
//! MessageHeader = ratchet_pub(32) pn(4) n(4) ratchet_kem_pk(1184) has_kem_ct(1) [ratchet_kem_ct(1088)]
//! ```
//!
//! Version 1 (before the KEM ratchet) envelopes and session state are rejected with
//! `Error::Decode`; such sessions must be discarded and set up again.

use subtle::ConstantTimeEq as _;
use zeroize::Zeroizing;

use crate::account::Account;
use crate::codec::{Reader, Writer};
use crate::error::{Error, Result};
use crate::pqxdh::{self, PqxdhHeader, PreKeyBundle};
use crate::ratchet::{DoubleRatchet, HEADER_LEN, MessageHeader};

const ENVELOPE_VERSION: u8 = 2;
const TYPE_PREKEY: u8 = 1;
const TYPE_MESSAGE: u8 = 2;
const SESSION_VERSION: u8 = 2;
const AEAD_TAG_LEN: usize = 16;

/// An encrypted message as it travels over the network. The server only sees these bytes.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Envelope {
    /// Present until the recipient first replies (Alice repeats the handshake, like Signal).
    pub pqxdh: Option<PqxdhHeader>,
    pub header: MessageHeader,
    pub ciphertext: Vec<u8>,
}

impl Envelope {
    pub fn is_prekey(&self) -> bool {
        self.pqxdh.is_some()
    }

    pub fn encode(&self) -> Vec<u8> {
        let mut w = Writer::with_capacity(2 + 1700 + HEADER_LEN + self.ciphertext.len());
        w.u8(ENVELOPE_VERSION);
        match &self.pqxdh {
            Some(h) => {
                w.u8(TYPE_PREKEY);
                h.write(&mut w);
            }
            None => {
                w.u8(TYPE_MESSAGE);
            }
        }
        self.header.write(&mut w);
        w.raw(&self.ciphertext);
        w.finish()
    }

    pub fn decode(bytes: &[u8]) -> Result<Self> {
        let mut r = Reader::new(bytes, "envelope");
        r.version(ENVELOPE_VERSION)?;
        let pqxdh = match r.u8()? {
            TYPE_PREKEY => Some(PqxdhHeader::read(&mut r)?),
            TYPE_MESSAGE => None,
            _ => return Err(Error::Decode("envelope")),
        };
        let header = MessageHeader::read(&mut r)?;
        let ciphertext = r.rest().to_vec();
        if ciphertext.len() < AEAD_TAG_LEN {
            return Err(Error::Decode("envelope"));
        }
        Ok(Self { pqxdh, header, ciphertext })
    }
}

pub struct Session {
    remote_identity_key: [u8; 32],
    ratchet: DoubleRatchet,
    pending_pqxdh: Option<PqxdhHeader>, // initiator: until the first reply arrives
    base_key: Option<[u8; 32]>,         // responder: Alice's ephemeral key, to recognise repeats
}

impl Session {
    /// Alice: start a session from Bob's prekey bundle (fetched from the server).
    pub fn initiate(account: &Account, bundle: &PreKeyBundle) -> Result<Self> {
        let (out, header) = pqxdh::initiate(account.identity(), bundle)?;
        let ratchet =
            DoubleRatchet::init_initiator(&out.shared_key, bundle.signed_pre_key.public_key, out.associated_data)?;
        Ok(Self { remote_identity_key: bundle.identity_key, ratchet, pending_pqxdh: Some(header), base_key: None })
    }

    /// Bob: create a session from Alice's first message. Consumes the one-time prekeys it used,
    /// but only after the message authenticated, so forged messages can't burn Bob's keys.
    pub fn respond(account: &mut Account, envelope: &Envelope) -> Result<(Self, Vec<u8>)> {
        let header = envelope.pqxdh.as_ref().ok_or(Error::WrongSession)?;
        let keys = account.resolve_pre_keys(header)?;
        let out =
            pqxdh::respond(account.identity(), header, keys.signed_pre_key, keys.kem_pre_key, keys.one_time_pre_key)?;
        let mut ratchet =
            DoubleRatchet::init_responder(&out.shared_key, keys.signed_pre_key.clone(), out.associated_data);
        let plaintext = ratchet.decrypt(&envelope.header, &envelope.ciphertext)?;
        account.consume_pre_keys(header);
        let session = Self {
            remote_identity_key: header.identity_key,
            ratchet,
            pending_pqxdh: None,
            base_key: Some(header.ephemeral_key),
        };
        Ok((session, plaintext))
    }

    pub fn remote_identity_key(&self) -> &[u8; 32] {
        &self.remote_identity_key
    }

    pub fn encrypt(&mut self, plaintext: &[u8]) -> Result<Envelope> {
        let (header, ciphertext) = self.ratchet.encrypt(plaintext)?;
        Ok(Envelope { pqxdh: self.pending_pqxdh.clone(), header, ciphertext })
    }

    pub fn decrypt(&mut self, envelope: &Envelope) -> Result<Vec<u8>> {
        if let Some(h) = &envelope.pqxdh {
            // Only a repeat of the handshake we already answered; anything else needs `respond`.
            let same = self.base_key.is_some_and(|k| bool::from(k.ct_eq(&h.ephemeral_key)))
                && bool::from(h.identity_key.ct_eq(&self.remote_identity_key));
            if !same {
                return Err(Error::WrongSession);
            }
        }
        let plaintext = self.ratchet.decrypt(&envelope.header, &envelope.ciphertext)?;
        self.pending_pqxdh = None; // the peer has clearly set up its side
        Ok(plaintext)
    }

    // ---- Persistence ----

    pub fn to_bytes(&self) -> Zeroizing<Vec<u8>> {
        let mut w = Writer::default();
        w.u8(SESSION_VERSION).raw(&self.remote_identity_key);
        match &self.pending_pqxdh {
            Some(h) => {
                w.u8(1);
                h.write(&mut w);
            }
            None => {
                w.u8(0);
            }
        }
        match &self.base_key {
            Some(k) => w.u8(1).raw(k),
            None => w.u8(0),
        };
        self.ratchet.write(&mut w);
        Zeroizing::new(w.finish())
    }

    pub fn from_bytes(bytes: &[u8]) -> Result<Self> {
        let mut r = Reader::new(bytes, "session");
        r.version(SESSION_VERSION)?;
        let remote_identity_key = r.array()?;
        let pending_pqxdh = match r.u8()? {
            0 => None,
            1 => Some(PqxdhHeader::read(&mut r)?),
            _ => return Err(Error::Decode("session")),
        };
        let base_key = match r.u8()? {
            0 => None,
            1 => Some(r.array()?),
            _ => return Err(Error::Decode("session")),
        };
        let ratchet = DoubleRatchet::read(&mut r)?;
        r.finish()?;
        Ok(Self { remote_identity_key, ratchet, pending_pqxdh, base_key })
    }
}
