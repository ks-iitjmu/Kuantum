//! Kuantum server: a prekey directory plus a store-and-forward relay for encrypted envelopes.
//! It never sees plaintext or private keys.

mod api;
pub mod attachments;
mod auth;
pub mod db;
mod error;
pub mod frames;
mod hub;
pub mod push;
mod ws;

use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};

use axum::Router;
use axum::extract::DefaultBodyLimit;
use axum::routing::{get, post, put};

pub use ws::MAX_ENVELOPE_LEN;

pub struct AppState {
    db: db::Db,
    attachments: attachments::AttachmentStore,
    hub: hub::Hub,
    push: Option<Arc<push::Push>>,
}

impl AppState {
    pub fn new(db: db::Db, attachments: attachments::AttachmentStore) -> Arc<Self> {
        Self::with_push(db, attachments, None)
    }

    pub fn with_push(db: db::Db, attachments: attachments::AttachmentStore, push: Option<push::Push>) -> Arc<Self> {
        Arc::new(Self { db, attachments, hub: hub::Hub::default(), push: push.map(Arc::new) })
    }

    pub fn db(&self) -> &db::Db {
        &self.db
    }
}

/// A message was queued for [user_id]: deliver it live, or push a wake-up if they're offline.
pub(crate) fn notify(state: &Arc<AppState>, user_id: i64) {
    if state.hub.wake(user_id) {
        return;
    }
    let Some(push) = state.push.clone() else { return };
    if !push.should_wake(user_id) {
        return;
    }
    let Ok(Some(token)) = state.db.push_token(user_id) else { return };
    let state = state.clone();
    tokio::spawn(async move {
        if push.wake(&token).await == push::PushOutcome::Unregistered {
            let _ = state.db.clear_push_token(user_id, &token);
        }
    });
}

pub fn router(state: Arc<AppState>) -> Router {
    Router::new()
        .route("/health", get(|| async { "ok" }))
        .route("/v1/register", post(api::register))
        .route("/v1/keys", put(api::replace_keys).post(api::add_keys))
        .route("/v1/keys/count", get(api::key_counts))
        .route("/v1/users/{username}/keys", get(api::fetch_bundle))
        .route("/v1/push-token", put(api::set_push_token).delete(api::delete_push_token))
        .route("/v1/account", axum::routing::delete(api::delete_account))
        .route("/v1/ws", get(ws::upgrade))
        .layer(DefaultBodyLimit::max(2 * 1024 * 1024)) // ~1000 ML-KEM keys
        .merge(
            Router::new()
                .route("/v1/attachments", post(attachments::upload))
                .route("/v1/attachments/{id}", get(attachments::download))
                .layer(DefaultBodyLimit::max(attachments::MAX_ATTACHMENT_BYTES)),
        )
        .with_state(state)
}

pub fn now_ms() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_millis() as i64)
}
