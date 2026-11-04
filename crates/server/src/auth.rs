//! HTTP Basic auth with a client-generated random password.
//!
//! The password is >= 32 random bytes chosen by the app (never by a human), so a single SHA-256
//! is enough to store it; slow password hashing only matters for low-entropy secrets.

use std::sync::Arc;

use axum::extract::FromRequestParts;
use axum::http::header::AUTHORIZATION;
use axum::http::request::Parts;
use base64::Engine as _;
use base64::engine::general_purpose::STANDARD;
use sha2::{Digest as _, Sha256};
use subtle::ConstantTimeEq as _;

use crate::AppState;
use crate::error::ApiError;

pub const MIN_PASSWORD_LEN: usize = 32;

pub struct AuthUser {
    pub id: i64,
    pub username: String,
}

pub fn hash_token(password: &str) -> [u8; 32] {
    Sha256::digest(password.as_bytes()).into()
}

/// 3-32 chars of a-z, 0-9, '_' or '.'; must start with a letter.
pub fn valid_username(name: &str) -> bool {
    (3..=32).contains(&name.len())
        && name.starts_with(|c: char| c.is_ascii_lowercase())
        && name.chars().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '_' || c == '.')
}

impl FromRequestParts<Arc<AppState>> for AuthUser {
    type Rejection = ApiError;

    async fn from_request_parts(parts: &mut Parts, state: &Arc<AppState>) -> Result<Self, ApiError> {
        let (username, password) = parts
            .headers
            .get(AUTHORIZATION)
            .and_then(|v| v.to_str().ok())
            .and_then(|v| v.strip_prefix("Basic "))
            .and_then(|v| STANDARD.decode(v).ok())
            .and_then(|v| String::from_utf8(v).ok())
            .and_then(|v| v.split_once(':').map(|(u, p)| (u.to_owned(), p.to_owned())))
            .ok_or(ApiError::Unauthorized)?;

        let presented = hash_token(&password);
        match state.db.credentials(&username)? {
            Some((id, stored)) if bool::from(presented.ct_eq(&stored)) => Ok(Self { id, username }),
            _ => Err(ApiError::Unauthorized),
        }
    }
}
