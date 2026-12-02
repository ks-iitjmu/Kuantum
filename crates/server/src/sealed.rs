//! Sealed-sender delivery and the access keys that gate it.
//!
//! `POST /v1/sealed/{username}` needs no account: the sender proves it is one of the recipient's
//! contacts with the recipient's access key (`X-Access-Key`), a random 16-byte value the
//! recipient shares only inside end-to-end encrypted messages. The body is opaque (see
//! `kuantum_protocol::seal`); it is queued and delivered like any message, with an empty sender.
//! The server stores only SHA-256 of each access key.

use std::sync::Arc;

use axum::Json;
use axum::body::Bytes;
use axum::extract::{Path, Query, State};
use axum::http::HeaderMap;
use base64::Engine as _;
use base64::engine::general_purpose::STANDARD;
use serde::{Deserialize, Serialize};
use sha2::{Digest as _, Sha256};
use subtle::ConstantTimeEq as _;

use crate::db::AccessInfo;
use crate::error::ApiError;
use crate::frames::ServerFrame;
use crate::ratelimit::ClientIp;
use crate::{AppState, MAX_ENVELOPE_LEN, now_ms};

/// Largest sealed message: a full-size envelope plus the sealed-sender wrapper.
pub const MAX_SEALED_BODY: usize = MAX_ENVELOPE_LEN + 1024;
pub const ACCESS_KEY_LEN: usize = 16;
pub const ACCESS_KEY_HEADER: &str = "x-access-key";

pub fn hash_access_key(key: &[u8]) -> [u8; 32] {
    Sha256::digest(key).into()
}

/// Decodes a base64 access key (standard alphabet, 16 bytes).
pub fn decode_access_key(value: &str) -> Option<[u8; ACCESS_KEY_LEN]> {
    STANDARD.decode(value.trim()).ok()?.try_into().ok()
}

/// Looks up `username` and checks the `X-Access-Key` header against their stored hash.
/// Unknown user, no key set, missing/malformed header and wrong key all give `None`, after the
/// same constant-time comparison.
pub(crate) fn authorize(state: &AppState, username: &str, headers: &HeaderMap) -> Result<Option<AccessInfo>, ApiError> {
    let presented = headers
        .get(ACCESS_KEY_HEADER)
        .and_then(|v| v.to_str().ok())
        .and_then(decode_access_key)
        .map(|k| hash_access_key(&k));
    let info = state.db.access_info(username)?;
    // Compare against something even when there is nothing to match, so timing reveals little.
    let stored = info.as_ref().and_then(|i| i.access_key_hash).unwrap_or([0xa5; 32]);
    let matches = bool::from(presented.unwrap_or([0x5a; 32]).ct_eq(&stored));
    let valid = matches && presented.is_some() && info.as_ref().is_some_and(|i| i.access_key_hash.is_some());
    Ok(info.filter(|_| valid))
}

#[derive(Deserialize)]
pub struct SendQuery {
    #[serde(default)]
    ephemeral: bool,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SendResponse {
    server_id: i64,
    sent_at_ms: i64,
}

pub async fn send(
    ClientIp(ip): ClientIp,
    State(state): State<Arc<AppState>>,
    Path(username): Path<String>,
    Query(query): Query<SendQuery>,
    headers: HeaderMap,
    body: Bytes,
) -> Result<Json<SendResponse>, ApiError> {
    state.limits.sealed_send.check(ip)?;
    let recipient = authorize(&state, &username, &headers)?.ok_or(ApiError::Unauthorized)?;
    if body.len() > MAX_SEALED_BODY {
        return Err(ApiError::PayloadTooLarge);
    }
    if body.is_empty() {
        return Err(ApiError::BadRequest("empty message"));
    }
    let now = now_ms();
    if query.ephemeral {
        let frame = ServerFrame::Message { server_id: 0, sent_at_ms: now, from: "", envelope: &body };
        state.hub.send_ephemeral(recipient.user_id, frame.encode());
        return Ok(Json(SendResponse { server_id: 0, sent_at_ms: now }));
    }
    match state.db.enqueue(recipient.user_id, "", &body, now)? {
        Some(server_id) => {
            crate::notify(&state, recipient.user_id);
            Ok(Json(SendResponse { server_id, sent_at_ms: now }))
        }
        None => Err(ApiError::QueueFull),
    }
}
