//! Encrypted attachment blobs. Clients encrypt before uploading (see `kuantum_protocol::attachment`),
//! so these are opaque bytes; the key only exists inside end-to-end encrypted messages.
//!
//! | Method | Path                      | Body / response                               |
//! |--------|---------------------------|-----------------------------------------------|
//! | POST   | /v1/attachments           | encrypted blob (≤ 30 MiB) -> JSON `{id}`       |
//! | GET    | /v1/attachments/{id}      | the blob                                      |
//!
//! IDs are 128-bit random hex strings. Blobs are deleted after 30 days.

use std::path::{Path, PathBuf};
use std::sync::Arc;

use axum::Json;
use axum::body::Bytes;
use axum::extract::{Path as UrlPath, State};
use axum::http::header::CONTENT_TYPE;
use axum::response::IntoResponse;
use serde::Serialize;

use crate::auth::AuthUser;
use crate::error::ApiError;
use crate::{AppState, now_ms};

pub const MAX_ATTACHMENT_BYTES: usize = 30 * 1024 * 1024;
/// Total stored per uploader, to bound abuse.
const QUOTA_BYTES: i64 = 1024 * 1024 * 1024;

pub struct AttachmentStore {
    dir: PathBuf,
}

impl AttachmentStore {
    pub fn open(dir: impl Into<PathBuf>) -> std::io::Result<Self> {
        let dir = dir.into();
        std::fs::create_dir_all(&dir)?;
        Ok(Self { dir })
    }

    fn path(&self, id: &str) -> PathBuf {
        self.dir.join(id)
    }

    pub fn dir(&self) -> &Path {
        &self.dir
    }
}

#[derive(Serialize)]
pub struct UploadResponse {
    id: String,
}

pub async fn upload(
    user: AuthUser,
    State(state): State<Arc<AppState>>,
    body: Bytes,
) -> Result<Json<UploadResponse>, ApiError> {
    if body.is_empty() {
        return Err(ApiError::BadRequest("empty attachment"));
    }
    if state.db.attachment_bytes(user.id)? + body.len() as i64 > QUOTA_BYTES {
        return Err(ApiError::BadRequest("attachment storage quota exceeded"));
    }
    let mut raw = [0u8; 16];
    getrandom::fill(&mut raw).map_err(|_| ApiError::Internal)?;
    let id: String = raw.iter().map(|b| format!("{b:02x}")).collect();

    // Write to a temporary name first so a crash never leaves a truncated blob behind.
    let path = state.attachments.path(&id);
    let tmp = path.with_extension("part");
    tokio::fs::write(&tmp, &body).await.map_err(io_error)?;
    tokio::fs::rename(&tmp, &path).await.map_err(io_error)?;
    state.db.insert_attachment(&id, user.id, body.len() as i64, now_ms())?;
    Ok(Json(UploadResponse { id }))
}

pub async fn download(
    _user: AuthUser,
    State(state): State<Arc<AppState>>,
    UrlPath(id): UrlPath<String>,
) -> Result<impl IntoResponse, ApiError> {
    if id.len() != 32 || !id.bytes().all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase()) {
        return Err(ApiError::NotFound);
    }
    let bytes = match tokio::fs::read(state.attachments.path(&id)).await {
        Ok(bytes) => bytes,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Err(ApiError::NotFound),
        Err(e) => return Err(io_error(e)),
    };
    Ok(([(CONTENT_TYPE, "application/octet-stream")], bytes))
}

/// Deletes blobs older than `cutoff_ms`. Returns how many were removed.
pub fn purge(state: &AppState, cutoff_ms: i64) -> usize {
    let Ok(ids) = state.db.take_expired_attachments(cutoff_ms) else { return 0 };
    for id in &ids {
        let _ = std::fs::remove_file(state.attachments.path(id));
    }
    ids.len()
}

fn io_error(e: std::io::Error) -> ApiError {
    tracing::error!("attachment storage error: {e}");
    ApiError::Internal
}
