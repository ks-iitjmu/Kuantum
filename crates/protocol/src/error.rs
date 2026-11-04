#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum Error {
    #[error("invalid signature on {0}")]
    InvalidSignature(&'static str),
    #[error("invalid public key")]
    InvalidKey,
    #[error("malformed input: {0}")]
    Decode(&'static str),
    #[error("message authentication failed")]
    DecryptionFailed,
    #[error("too many skipped messages")]
    TooManySkipped,
    #[error("unknown or already used prekey")]
    UnknownPreKey,
    #[error("one-time prekey mismatch")]
    PreKeyMismatch,
    #[error("cannot send before receiving the first message")]
    NotReadyToSend,
    #[error("prekey message belongs to a different session")]
    WrongSession,
}

pub type Result<T> = core::result::Result<T, Error>;
