use std::net::SocketAddr;
use std::time::Duration;

use kuantum_server::attachments::{self, AttachmentStore};
use kuantum_server::push::Push;
use kuantum_server::{AppState, Options, db::Db, now_ms, router};
use tracing_subscriber::EnvFilter;

/// Undelivered messages are dropped after this long.
const MESSAGE_RETENTION_MS: i64 = 30 * 24 * 60 * 60 * 1000;

#[tokio::main]
async fn main() {
    tracing_subscriber::fmt()
        .with_env_filter(EnvFilter::try_from_default_env().unwrap_or_else(|_| "info".into()))
        .init();

    let addr = std::env::var("KUANTUM_ADDR").unwrap_or_else(|_| "0.0.0.0:8080".into());
    let db_path = std::env::var("KUANTUM_DB").unwrap_or_else(|_| "kuantum.db".into());

    let push = Push::from_env();
    match &push {
        Some(p) => tracing::info!("push notifications enabled (Firebase project {})", p.project_id()),
        None => tracing::info!("push notifications disabled (set KUANTUM_FCM_CREDENTIALS to enable)"),
    }
    let attachment_dir = std::env::var("KUANTUM_ATTACHMENTS").unwrap_or_else(|_| "attachments".into());
    let store = AttachmentStore::open(&attachment_dir).expect("failed to open attachment directory");
    // Behind Caddy every connection comes from 127.0.0.1; the real client is in X-Forwarded-For.
    let trust_proxy = std::env::var("KUANTUM_TRUST_PROXY").is_ok_and(|v| v == "1");
    if trust_proxy {
        tracing::info!("trusting X-Forwarded-For from the reverse proxy for client addresses");
    }
    let options = Options { trust_proxy, ..Options::default() };
    let state = AppState::with_options(Db::open(&db_path).expect("failed to open database"), store, push, options);

    let purge_state = state.clone();
    tokio::spawn(async move {
        let mut interval = tokio::time::interval(Duration::from_secs(3600));
        loop {
            interval.tick().await;
            let cutoff = now_ms() - MESSAGE_RETENTION_MS;
            match purge_state.db().purge_messages_older_than(cutoff) {
                Ok(0) => {}
                Ok(n) => tracing::info!("purged {n} expired messages"),
                Err(e) => tracing::error!("purge failed: {e}"),
            }
            match attachments::purge(&purge_state, cutoff) {
                0 => {}
                n => tracing::info!("purged {n} expired attachments"),
            }
        }
    });

    let listener = tokio::net::TcpListener::bind(&addr).await.expect("failed to bind");
    tracing::info!("Kuantum server {} listening on {addr} (database: {db_path})", env!("CARGO_PKG_VERSION"));
    axum::serve(listener, router(state).into_make_service_with_connect_info::<SocketAddr>())
        .with_graceful_shutdown(async {
            let _ = tokio::signal::ctrl_c().await;
            tracing::info!("shutting down");
        })
        .await
        .expect("server error");
}
