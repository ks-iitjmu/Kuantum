//! Firebase Cloud Messaging (HTTP v1) wake-ups for users who aren't connected.
//!
//! A push carries no message content and no sender, only `{"type": "wake"}`. On receiving it,
//! the app connects, downloads its queue and decrypts locally, so Google learns nothing beyond
//! "this device has mail".
//!
//! Configure with `KUANTUM_FCM_CREDENTIALS=/path/to/service-account.json` (Firebase console:
//! Project settings → Service accounts → Generate new private key). Without it, push is off.

use std::collections::HashMap;
use std::sync::Mutex;
use std::time::{Duration, Instant};

use jsonwebtoken::{Algorithm, EncodingKey, Header};
use serde::{Deserialize, Serialize};

const FCM_BASE: &str = "https://fcm.googleapis.com";
const SCOPE: &str = "https://www.googleapis.com/auth/firebase.messaging";
/// One push wakes the app, which then drains the whole queue, so don't send more than one
/// per user in this window.
const COALESCE: Duration = Duration::from_secs(10);

#[derive(Deserialize)]
struct ServiceAccount {
    project_id: String,
    client_email: String,
    private_key: String,
    token_uri: String,
}

#[derive(Debug, PartialEq, Eq)]
pub enum PushOutcome {
    Sent,
    /// The device token is no longer valid (app uninstalled or token rotated): forget it.
    Unregistered,
    Failed,
}

pub struct Push {
    http: reqwest::Client,
    account: ServiceAccount,
    key: EncodingKey,
    send_url: String,
    access_token: tokio::sync::Mutex<Option<(String, Instant)>>,
    last_wake: Mutex<HashMap<i64, Instant>>,
}

impl Push {
    /// `fcm_base` is the FCM origin; tests point it at a local fake.
    pub fn new(service_account_json: &str, fcm_base: &str) -> Result<Self, String> {
        let account: ServiceAccount =
            serde_json::from_str(service_account_json).map_err(|e| format!("invalid service account JSON: {e}"))?;
        let key = EncodingKey::from_rsa_pem(account.private_key.as_bytes())
            .map_err(|e| format!("invalid service account private key: {e}"))?;
        let send_url = format!("{}/v1/projects/{}/messages:send", fcm_base.trim_end_matches('/'), account.project_id);
        let http = reqwest::Client::builder().timeout(Duration::from_secs(10)).build().map_err(|e| e.to_string())?;
        Ok(Self {
            http,
            account,
            key,
            send_url,
            access_token: tokio::sync::Mutex::new(None),
            last_wake: Mutex::new(HashMap::new()),
        })
    }

    /// Reads `KUANTUM_FCM_CREDENTIALS` (and optionally `KUANTUM_FCM_ENDPOINT`).
    pub fn from_env() -> Option<Self> {
        let path = std::env::var("KUANTUM_FCM_CREDENTIALS").ok()?;
        let json = match std::fs::read_to_string(&path) {
            Ok(json) => json,
            Err(e) => {
                tracing::error!("can't read {path}: {e}; push notifications disabled");
                return None;
            }
        };
        let base = std::env::var("KUANTUM_FCM_ENDPOINT").unwrap_or_else(|_| FCM_BASE.into());
        Self::new(&json, &base).inspect_err(|e| tracing::error!("{e}; push notifications disabled")).ok()
    }

    pub fn project_id(&self) -> &str {
        &self.account.project_id
    }

    /// False if this user was woken moments ago.
    pub fn should_wake(&self, user_id: i64) -> bool {
        let now = Instant::now();
        let mut last = self.last_wake.lock().unwrap();
        if last.get(&user_id).is_some_and(|t| now.duration_since(*t) < COALESCE) {
            return false;
        }
        last.insert(user_id, now);
        if last.len() > 10_000 {
            last.retain(|_, t| now.duration_since(*t) < COALESCE);
        }
        true
    }

    /// The user connected, so the next message after they leave should push again.
    pub fn reset(&self, user_id: i64) {
        self.last_wake.lock().unwrap().remove(&user_id);
    }

    pub async fn wake(&self, device_token: &str) -> PushOutcome {
        let access_token = match self.access_token().await {
            Ok(token) => token,
            Err(e) => {
                tracing::error!("FCM auth failed: {e}");
                return PushOutcome::Failed;
            }
        };
        let body = serde_json::json!({
            "message": {
                "token": device_token,
                "data": { "type": "wake" },
                "android": { "priority": "HIGH", "ttl": "86400s", "collapse_key": "wake" }
            }
        });
        let response = match self.http.post(&self.send_url).bearer_auth(access_token).json(&body).send().await {
            Ok(r) => r,
            Err(e) => {
                tracing::warn!("FCM request failed: {e}");
                return PushOutcome::Failed;
            }
        };
        let status = response.status();
        if status.is_success() {
            return PushOutcome::Sent;
        }
        let text = response.text().await.unwrap_or_default();
        if status == reqwest::StatusCode::NOT_FOUND || text.contains("UNREGISTERED") {
            return PushOutcome::Unregistered;
        }
        if status == reqwest::StatusCode::UNAUTHORIZED {
            *self.access_token.lock().await = None;
        }
        tracing::warn!("FCM rejected push ({status}): {text}");
        PushOutcome::Failed
    }

    /// OAuth2 service-account flow: a JWT signed with the account's key, exchanged for an
    /// access token that is cached until shortly before it expires.
    async fn access_token(&self) -> Result<String, String> {
        let mut cached = self.access_token.lock().await;
        if let Some((token, expires)) = cached.as_ref()
            && Instant::now() + Duration::from_secs(60) < *expires
        {
            return Ok(token.clone());
        }

        #[derive(Serialize)]
        struct Claims<'a> {
            iss: &'a str,
            scope: &'a str,
            aud: &'a str,
            iat: u64,
            exp: u64,
        }
        #[derive(Deserialize)]
        struct TokenResponse {
            access_token: String,
            expires_in: u64,
        }

        let now = jsonwebtoken::get_current_timestamp();
        let claims = Claims {
            iss: &self.account.client_email,
            scope: SCOPE,
            aud: &self.account.token_uri,
            iat: now,
            exp: now + 3600,
        };
        let assertion =
            jsonwebtoken::encode(&Header::new(Algorithm::RS256), &claims, &self.key).map_err(|e| e.to_string())?;
        let response: TokenResponse = self
            .http
            .post(&self.account.token_uri)
            .form(&[("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer"), ("assertion", assertion.as_str())])
            .send()
            .await
            .and_then(|r| r.error_for_status())
            .map_err(|e| e.to_string())?
            .json()
            .await
            .map_err(|e| e.to_string())?;
        *cached = Some((response.access_token.clone(), Instant::now() + Duration::from_secs(response.expires_in)));
        Ok(response.access_token)
    }
}
