//! HTTP endpoints. Key material travels in the protocol crate's binary formats.
//!
//! | Method | Path                     | Auth | Body / response                                   |
//! |--------|--------------------------|------|---------------------------------------------------|
//! | POST   | /v1/register             | -    | JSON `{username, password}` -> 201                |
//! | PUT    | /v1/keys                 | yes  | `PreKeyUpload` bytes: replace all keys -> 204     |
//! | POST   | /v1/keys                 | yes  | `PreKeyUpload` bytes: add one-time keys -> 204    |
//! | GET    | /v1/keys/count           | yes  | JSON `{one_time, kem_one_time}`                   |
//! | GET    | /v1/users/{username}/keys| yes  | `PreKeyBundle` bytes (one-time keys are consumed) |
//! | PUT    | /v1/push-token           | yes  | JSON `{token}` (FCM registration token) -> 204    |
//! | DELETE | /v1/push-token           | yes  | 204                                               |
//! | DELETE | /v1/account              | yes  | 204                                               |
//! | GET    | /v1/ws                   | yes  | WebSocket upgrade (see `frames`)                  |

use std::sync::Arc;

use axum::Json;
use axum::body::Bytes;
use axum::extract::{Path, State};
use axum::http::StatusCode;
use axum::http::header::CONTENT_TYPE;
use axum::response::IntoResponse;
use kuantum_protocol::PreKeyUpload;
use serde::{Deserialize, Serialize};

use crate::AppState;
use crate::auth::{AuthUser, MIN_PASSWORD_LEN, hash_token, valid_username};
use crate::db::AddKeysOutcome;
use crate::error::ApiError;
use crate::now_ms;

#[derive(Deserialize)]
pub struct RegisterRequest {
    username: String,
    password: String,
}

pub async fn register(
    State(state): State<Arc<AppState>>,
    Json(req): Json<RegisterRequest>,
) -> Result<StatusCode, ApiError> {
    if !valid_username(&req.username) {
        return Err(ApiError::BadRequest("invalid username"));
    }
    if req.password.len() < MIN_PASSWORD_LEN || req.password.len() > 256 {
        return Err(ApiError::BadRequest("password must be 32-256 random characters"));
    }
    match state.db.create_user(&req.username, &hash_token(&req.password), now_ms())? {
        Some(_) => Ok(StatusCode::CREATED),
        None => Err(ApiError::Conflict("username taken")),
    }
}

pub async fn replace_keys(
    user: AuthUser,
    State(state): State<Arc<AppState>>,
    body: Bytes,
) -> Result<StatusCode, ApiError> {
    let upload = decode_upload(&body)?;
    if upload.one_time_pre_keys.len() as u32 > crate::db::MAX_ONE_TIME_KEYS
        || upload.one_time_kem_pre_keys.len() as u32 > crate::db::MAX_ONE_TIME_KEYS
    {
        return Err(ApiError::BadRequest("too many one-time keys"));
    }
    state.db.replace_keys(user.id, &upload)?;
    Ok(StatusCode::NO_CONTENT)
}

pub async fn add_keys(user: AuthUser, State(state): State<Arc<AppState>>, body: Bytes) -> Result<StatusCode, ApiError> {
    let upload = decode_upload(&body)?;
    match state.db.add_keys(user.id, &upload)? {
        AddKeysOutcome::Added => Ok(StatusCode::NO_CONTENT),
        AddKeysOutcome::NoKeysRegistered => Err(ApiError::Conflict("no keys registered; use PUT")),
        AddKeysOutcome::IdentityMismatch => Err(ApiError::Conflict("identity key changed; use PUT")),
        AddKeysOutcome::TooManyKeys => Err(ApiError::BadRequest("too many one-time keys")),
    }
}

#[derive(Serialize)]
pub struct KeyCounts {
    one_time: u32,
    kem_one_time: u32,
}

pub async fn key_counts(user: AuthUser, State(state): State<Arc<AppState>>) -> Result<Json<KeyCounts>, ApiError> {
    let (one_time, kem_one_time) = state.db.key_counts(user.id)?;
    Ok(Json(KeyCounts { one_time, kem_one_time }))
}

pub async fn fetch_bundle(
    _user: AuthUser,
    State(state): State<Arc<AppState>>,
    Path(username): Path<String>,
) -> Result<impl IntoResponse, ApiError> {
    let user_id = state.db.user_id(&username)?.ok_or(ApiError::NotFound)?;
    let bundle = state.db.take_bundle(user_id)?.ok_or(ApiError::NotFound)?;
    Ok(([(CONTENT_TYPE, "application/octet-stream")], bundle.encode()))
}

#[derive(Deserialize)]
pub struct PushTokenRequest {
    token: String,
}

/// The app's FCM registration token, used to wake it when messages arrive while it's offline.
pub async fn set_push_token(
    user: AuthUser,
    State(state): State<Arc<AppState>>,
    Json(req): Json<PushTokenRequest>,
) -> Result<StatusCode, ApiError> {
    if req.token.is_empty() || req.token.len() > 4096 {
        return Err(ApiError::BadRequest("invalid push token"));
    }
    state.db.set_push_token(user.id, Some(&req.token))?;
    Ok(StatusCode::NO_CONTENT)
}

pub async fn delete_push_token(user: AuthUser, State(state): State<Arc<AppState>>) -> Result<StatusCode, ApiError> {
    state.db.set_push_token(user.id, None)?;
    Ok(StatusCode::NO_CONTENT)
}

pub async fn delete_account(user: AuthUser, State(state): State<Arc<AppState>>) -> Result<StatusCode, ApiError> {
    state.db.delete_user(user.id)?;
    Ok(StatusCode::NO_CONTENT)
}

/// Verifies every signature, so the server never hands out keys their owner didn't sign.
fn decode_upload(body: &[u8]) -> Result<PreKeyUpload, ApiError> {
    PreKeyUpload::decode(body).map_err(|_| ApiError::BadRequest("invalid prekey upload"))
}
