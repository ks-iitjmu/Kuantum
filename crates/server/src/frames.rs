//! Binary WebSocket frames (all integers big-endian). The server never sees plaintext:
//! `envelope` is an opaque `kuantum_protocol::Envelope`.
//!
//! Client -> server
//! ```text
//! 0x01 SEND   client_seq:u64  flags:u8 (bit0 = ephemeral, don't queue)  to_len:u8  to  envelope...
//! 0x02 ACK    count:u16  server_id:u64 * count
//! ```
//! Server -> client
//! ```text
//! 0x01 MESSAGE      server_id:u64 (0 = ephemeral)  sent_at_ms:u64  from_len:u8  from  envelope...
//!                   (from is empty for sealed-sender messages; the payload is then a sealed message)
//! 0x02 SENT         client_seq:u64  server_id:u64  sent_at_ms:u64
//! 0x03 ERROR        client_seq:u64  code:u8 (1 unknown recipient, 2 too large, 3 queue full,
//!                                            4 malformed, 5 rate limited)
//! 0x04 QUEUE_EMPTY  (all queued messages have been delivered)
//! ```

pub const FLAG_EPHEMERAL: u8 = 0x01;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum ErrorCode {
    UnknownRecipient = 1,
    TooLarge = 2,
    QueueFull = 3,
    Malformed = 4,
    /// Too many SEND frames; retry later.
    RateLimited = 5,
}

#[derive(Debug, PartialEq, Eq)]
pub enum ClientFrame<'a> {
    Send { client_seq: u64, ephemeral: bool, to: &'a str, envelope: &'a [u8] },
    Ack { ids: Vec<i64> },
}

impl<'a> ClientFrame<'a> {
    pub fn decode(b: &'a [u8]) -> Option<Self> {
        let (&kind, rest) = b.split_first()?;
        match kind {
            0x01 => {
                let (client_seq, rest) = read_u64(rest)?;
                let (&flags, rest) = rest.split_first()?;
                let (&to_len, rest) = rest.split_first()?;
                let (to, envelope) = rest.split_at_checked(to_len as usize)?;
                let to = std::str::from_utf8(to).ok()?;
                Some(Self::Send { client_seq, ephemeral: flags & FLAG_EPHEMERAL != 0, to, envelope })
            }
            0x02 => {
                let (count, mut rest) = rest.split_first_chunk::<2>()?;
                let count = u16::from_be_bytes(*count) as usize;
                if rest.len() != count * 8 {
                    return None;
                }
                let mut ids = Vec::with_capacity(count);
                while let Some((id, tail)) = read_u64(rest) {
                    ids.push(i64::try_from(id).ok()?);
                    rest = tail;
                }
                Some(Self::Ack { ids })
            }
            _ => None,
        }
    }

    pub fn encode(&self) -> Vec<u8> {
        match self {
            Self::Send { client_seq, ephemeral, to, envelope } => {
                let mut b = vec![0x01];
                b.extend_from_slice(&client_seq.to_be_bytes());
                b.push(if *ephemeral { FLAG_EPHEMERAL } else { 0 });
                b.push(to.len() as u8);
                b.extend_from_slice(to.as_bytes());
                b.extend_from_slice(envelope);
                b
            }
            Self::Ack { ids } => {
                let mut b = vec![0x02];
                b.extend_from_slice(&(ids.len() as u16).to_be_bytes());
                ids.iter().for_each(|id| b.extend_from_slice(&id.to_be_bytes()));
                b
            }
        }
    }
}

#[derive(Debug, PartialEq, Eq)]
pub enum ServerFrame<'a> {
    Message { server_id: i64, sent_at_ms: i64, from: &'a str, envelope: &'a [u8] },
    Sent { client_seq: u64, server_id: i64, sent_at_ms: i64 },
    Error { client_seq: u64, code: u8 },
    QueueEmpty,
}

impl<'a> ServerFrame<'a> {
    pub fn encode(&self) -> Vec<u8> {
        match self {
            Self::Message { server_id, sent_at_ms, from, envelope } => {
                let mut b = Vec::with_capacity(18 + from.len() + envelope.len());
                b.push(0x01);
                b.extend_from_slice(&server_id.to_be_bytes());
                b.extend_from_slice(&sent_at_ms.to_be_bytes());
                b.push(from.len() as u8);
                b.extend_from_slice(from.as_bytes());
                b.extend_from_slice(envelope);
                b
            }
            Self::Sent { client_seq, server_id, sent_at_ms } => {
                let mut b = vec![0x02];
                b.extend_from_slice(&client_seq.to_be_bytes());
                b.extend_from_slice(&server_id.to_be_bytes());
                b.extend_from_slice(&sent_at_ms.to_be_bytes());
                b
            }
            Self::Error { client_seq, code } => {
                let mut b = vec![0x03];
                b.extend_from_slice(&client_seq.to_be_bytes());
                b.push(*code);
                b
            }
            Self::QueueEmpty => vec![0x04],
        }
    }

    pub fn decode(b: &'a [u8]) -> Option<Self> {
        let (&kind, rest) = b.split_first()?;
        match kind {
            0x01 => {
                let (server_id, rest) = read_u64(rest)?;
                let (sent_at_ms, rest) = read_u64(rest)?;
                let (&from_len, rest) = rest.split_first()?;
                let (from, envelope) = rest.split_at_checked(from_len as usize)?;
                Some(Self::Message {
                    server_id: server_id as i64,
                    sent_at_ms: sent_at_ms as i64,
                    from: std::str::from_utf8(from).ok()?,
                    envelope,
                })
            }
            0x02 => {
                let (client_seq, rest) = read_u64(rest)?;
                let (server_id, rest) = read_u64(rest)?;
                let (sent_at_ms, rest) = read_u64(rest)?;
                rest.is_empty().then_some(Self::Sent {
                    client_seq,
                    server_id: server_id as i64,
                    sent_at_ms: sent_at_ms as i64,
                })
            }
            0x03 => {
                let (client_seq, rest) = read_u64(rest)?;
                match rest {
                    [code] => Some(Self::Error { client_seq, code: *code }),
                    _ => None,
                }
            }
            0x04 if rest.is_empty() => Some(Self::QueueEmpty),
            _ => None,
        }
    }
}

fn read_u64(b: &[u8]) -> Option<(u64, &[u8])> {
    let (n, rest) = b.split_first_chunk::<8>()?;
    Some((u64::from_be_bytes(*n), rest))
}
