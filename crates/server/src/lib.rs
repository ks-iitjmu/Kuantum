//! Kuantum server: a prekey directory plus a store-and-forward relay for encrypted envelopes.
//! It never sees plaintext or private keys, and for sealed-sender messages not even the sender.

mod api;
pub mod attachments;
mod auth;
pub mod db;
mod error;
pub mod frames;
mod hub;
pub mod push;
pub mod ratelimit;
mod sealed;
mod ws;

use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};

use axum::Router;
use axum::extract::DefaultBodyLimit;
use axum::routing::{get, post, put};

pub use ratelimit::{Limit, RateLimits};
pub use ws::MAX_ENVELOPE_LEN;

/// Server settings beyond storage.
#[derive(Debug, Clone, Default)]
pub struct Options {
    pub limits: RateLimits,
    /// Take the client IP from the last `X-Forwarded-For` entry (only behind our own proxy).
    pub trust_proxy: bool,
}

pub struct AppState {
    db: db::Db,
    attachments: attachments::AttachmentStore,
    hub: hub::Hub,
    push: Option<Arc<push::Push>>,
    limits: ratelimit::Limiters,
    trust_proxy: bool,
}

impl AppState {
    pub fn new(db: db::Db, attachments: attachments::AttachmentStore) -> Arc<Self> {
        Self::with_push(db, attachments, None)
    }

    pub fn with_push(db: db::Db, attachments: attachments::AttachmentStore, push: Option<push::Push>) -> Arc<Self> {
        Self::with_options(db, attachments, push, Options::default())
    }

    pub fn with_options(
        db: db::Db,
        attachments: attachments::AttachmentStore,
        push: Option<push::Push>,
        options: Options,
    ) -> Arc<Self> {
        Arc::new(Self {
            db,
            attachments,
            hub: hub::Hub::default(),
            push: push.map(Arc::new),
            limits: ratelimit::Limiters::new(options.limits),
            trust_proxy: options.trust_proxy,
        })
    }

    pub fn db(&self) -> &db::Db {
        &self.db
    }

    pub fn attachments(&self) -> &attachments::AttachmentStore {
        &self.attachments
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

/// Serve with `into_make_service_with_connect_info::<SocketAddr>()` so per-IP limits see the
/// client address.
pub fn router(state: Arc<AppState>) -> Router {
    Router::new()
        .route("/health", get(|| async { "ok" }))
        .route("/v1/register", post(api::register))
        .route("/v1/keys", put(api::replace_keys).post(api::add_keys))
        .route("/v1/keys/count", get(api::key_counts))
        .route("/v1/users/{username}/keys", get(api::fetch_bundle))
        .route("/v1/push-token", put(api::set_push_token).delete(api::delete_push_token))
        .route("/v1/access-key", put(api::set_access_key))
        .route("/v1/presence/active", put(api::set_presence_active).get(api::presence_of_active))
        .route("/v1/presence/settings", put(api::set_presence_settings).get(api::presence_of_settings))
        .route("/v1/presence/{username}", get(api::presence))
        .route("/v1/account", axum::routing::delete(api::delete_account))
        .route("/v1/ws", get(ws::upgrade))
        .layer(DefaultBodyLimit::max(2 * 1024 * 1024)) // ~1000 ML-KEM keys
        .merge(
            Router::new()
                .route("/v1/sealed/{username}", post(sealed::send))
                .layer(DefaultBodyLimit::max(sealed::MAX_SEALED_BODY)),
        )
        .merge(
            Router::new()
                .route("/v1/attachments", post(attachments::upload))
                .route("/v1/attachments/{id}", get(attachments::download))
                .layer(DefaultBodyLimit::disable()), // uploads are streamed and limited as they arrive
        )
        .with_state(state)
}

pub fn now_ms() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_millis() as i64)
}
