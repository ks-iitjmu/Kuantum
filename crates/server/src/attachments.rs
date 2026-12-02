//! Encrypted attachment blobs. Clients encrypt before uploading (see `kuantum_protocol::attachment`),
//! so these are opaque bytes; the key only exists inside end-to-end encrypted messages.
//!
//! | Method | Path                      | Body / response                               |
//! |--------|---------------------------|-----------------------------------------------|
//! | POST   | /v1/attachments           | encrypted blob (≤ 110 MiB) -> JSON `{id}`     |
//! | GET    | /v1/attachments/{id}      | the blob                                      |
//!
//! Uploads and downloads are streamed to and from disk, so memory use doesn't grow with file
//! size. IDs are 128-bit random hex strings. Blobs are deleted after 30 days.

use std::path::{Path, PathBuf};
use std::sync::Arc;

use axum::Json;
use axum::body::{Body, Bytes};
use axum::extract::{Path as UrlPath, State};
use axum::http::header::{CONTENT_LENGTH, CONTENT_TYPE};
use axum::http::{HeaderMap, HeaderValue};
use axum::response::IntoResponse;
use futures_util::StreamExt as _;
use serde::Serialize;
use tokio::io::{AsyncReadExt as _, AsyncWriteExt as _};

use crate::auth::AuthUser;
use crate::error::ApiError;
use crate::{AppState, now_ms};

/// 100 MiB files plus chunk tags and size padding (format 2 attachments).
pub const MAX_ATTACHMENT_BYTES: usize = 110 * 1024 * 1024;
/// Total stored per uploader, to bound abuse.
const QUOTA_BYTES: i64 = 1024 * 1024 * 1024;
const READ_CHUNK: usize = 64 * 1024;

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

/// Deletes a partially written upload unless it was completed (also when the client disconnects
/// and the handler is dropped mid-stream).
struct PartialFile(Option<PathBuf>);

impl Drop for PartialFile {
    fn drop(&mut self) {
        if let Some(path) = self.0.take() {
            let _ = std::fs::remove_file(path);
        }
    }
}

pub async fn upload(
    user: AuthUser,
    State(state): State<Arc<AppState>>,
    headers: HeaderMap,
    body: Body,
) -> Result<Json<UploadResponse>, ApiError> {
    state.limits.attachment_upload.check(user.id)?;
    let allowance = u64::try_from(QUOTA_BYTES - state.db.attachment_bytes(user.id)?).unwrap_or(0);
    let check = |size: u64| {
        if size > MAX_ATTACHMENT_BYTES as u64 {
            Err(ApiError::PayloadTooLarge)
        } else if size > allowance {
            Err(ApiError::BadRequest("attachment storage quota exceeded"))
        } else {
            Ok(())
        }
    };
    // Refuse early when the declared length is already too much.
    if let Some(declared) = headers.get(CONTENT_LENGTH).and_then(|v| v.to_str().ok()).and_then(|v| v.parse().ok()) {
        check(declared)?;
    }

    let mut raw = [0u8; 16];
    getrandom::fill(&mut raw).map_err(|_| ApiError::Internal)?;
    let id: String = raw.iter().map(|b| format!("{b:02x}")).collect();

    // Write to a temporary name first so a crash never leaves a truncated blob behind.
    let path = state.attachments.path(&id);
    let tmp = path.with_extension("part");
    let mut partial = PartialFile(Some(tmp.clone()));
    let mut file = tokio::fs::File::create(&tmp).await.map_err(io_error)?;
    let mut size = 0u64;
    let mut stream = body.into_data_stream();
    while let Some(chunk) = stream.next().await {
        let chunk = chunk.map_err(|_| ApiError::BadRequest("upload interrupted"))?;
        size += chunk.len() as u64;
        check(size)?;
        file.write_all(&chunk).await.map_err(io_error)?;
    }
    if size == 0 {
        return Err(ApiError::BadRequest("empty attachment"));
    }
    file.flush().await.map_err(io_error)?;
    drop(file);
    tokio::fs::rename(&tmp, &path).await.map_err(io_error)?;
    partial.0 = None;
    state.db.insert_attachment(&id, user.id, size as i64, now_ms())?;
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
    let file = match tokio::fs::File::open(state.attachments.path(&id)).await {
        Ok(file) => file,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Err(ApiError::NotFound),
        Err(e) => return Err(io_error(e)),
    };
    let len = file.metadata().await.map_err(io_error)?.len();
    let stream = futures_util::stream::try_unfold(file, |mut file| async move {
        let mut buf = vec![0u8; READ_CHUNK];
        let n = file.read(&mut buf).await?;
        if n == 0 {
            return Ok::<_, std::io::Error>(None);
        }
        buf.truncate(n);
        Ok(Some((Bytes::from(buf), file)))
    });
    let headers = [
        (CONTENT_TYPE, HeaderValue::from_static("application/octet-stream")),
        (CONTENT_LENGTH, HeaderValue::from(len)),
    ];
    Ok((headers, Body::from_stream(stream)))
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
