//! Push wake-ups against a fake Google (OAuth token endpoint + FCM send endpoint).

use std::sync::{Arc, Mutex};
use std::time::Duration;

use axum::Json;
use axum::extract::State;
use axum::http::{HeaderMap, StatusCode};
use axum::routing::post;
use base64::Engine as _;
use futures_util::SinkExt as _;
use jsonwebtoken::{Algorithm, DecodingKey, Validation};
use kuantum_protocol::{Account, Session};
use kuantum_server::frames::ClientFrame;
use kuantum_server::push::Push;
use kuantum_server::{AppState, db::Db, router};
use serde_json::{Value, json};
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::tungstenite::client::IntoClientRequest as _;

/// A fresh RSA key pair for each run, standing in for a Google service-account key.
/// Generated at runtime so no private key is ever stored in the repository.
fn test_key_pair() -> &'static (String, String) {
    use rsa::pkcs8::{EncodePrivateKey, EncodePublicKey, LineEnding};
    static KEYS: std::sync::OnceLock<(String, String)> = std::sync::OnceLock::new();
    KEYS.get_or_init(|| {
        let private = rsa::RsaPrivateKey::new(&mut rsa::rand_core::OsRng, 2048).unwrap();
        let private_pem = private.to_pkcs8_pem(LineEnding::LF).unwrap().to_string();
        let public_pem = private.to_public_key().to_public_key_pem(LineEnding::LF).unwrap();
        (private_pem, public_pem)
    })
}

type Ws = tokio_tungstenite::WebSocketStream<tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>>;

#[derive(Default)]
struct FakeGoogle {
    /// The token endpoint URL, which signed assertions must name as their audience.
    audience: Mutex<String>,
    token_requests: Mutex<u32>,
    pushes: Mutex<Vec<Value>>,
}

async fn fake_token(
    State(google): State<Arc<FakeGoogle>>,
    form: axum::Form<Vec<(String, String)>>,
) -> (StatusCode, Json<Value>) {
    let grant = form.iter().find(|(k, _)| k == "grant_type").map(|(_, v)| v.as_str());
    let assertion = form.iter().find(|(k, _)| k == "assertion").map(|(_, v)| v.clone()).unwrap_or_default();
    let mut validation = Validation::new(Algorithm::RS256);
    validation.set_audience(&[google.audience.lock().unwrap().clone()]);
    let key = DecodingKey::from_rsa_pem(test_key_pair().1.as_bytes()).unwrap();
    let claims = jsonwebtoken::decode::<Value>(&assertion, &key, &validation).map(|d| d.claims);
    match (grant, claims) {
        (Some("urn:ietf:params:oauth:grant-type:jwt-bearer"), Ok(c))
            if c["iss"] == "kuantum@test.iam.gserviceaccount.com"
                && c["scope"] == "https://www.googleapis.com/auth/firebase.messaging" =>
        {
            *google.token_requests.lock().unwrap() += 1;
            (StatusCode::OK, Json(json!({ "access_token": "test-access", "expires_in": 3600, "token_type": "Bearer" })))
        }
        _ => (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid_grant" }))),
    }
}

async fn fake_send(
    State(google): State<Arc<FakeGoogle>>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> (StatusCode, Json<Value>) {
    if headers.get("authorization").and_then(|v| v.to_str().ok()) != Some("Bearer test-access") {
        return (StatusCode::UNAUTHORIZED, Json(json!({})));
    }
    let unregistered = body["message"]["token"] == "dead-device";
    google.pushes.lock().unwrap().push(body);
    if unregistered {
        let error =
            json!({ "error": { "code": 404, "status": "NOT_FOUND", "details": [{ "errorCode": "UNREGISTERED" }] } });
        return (StatusCode::NOT_FOUND, Json(error));
    }
    (StatusCode::OK, Json(json!({ "name": "projects/kuantum-test/messages/1" })))
}

async fn listen(app: axum::Router) -> String {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let app = app.into_make_service_with_connect_info::<std::net::SocketAddr>();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    format!("127.0.0.1:{}", addr.port())
}

struct User {
    name: &'static str,
    password: String,
    account: Account,
}

impl User {
    async fn register(host: &str, name: &'static str) -> Self {
        let user = Self { name, password: format!("{name}-{}", "p".repeat(40)), account: Account::create(3) };
        let http = reqwest::Client::new();
        http.post(format!("http://{host}/v1/register"))
            .json(&json!({ "username": name, "password": user.password }))
            .send()
            .await
            .unwrap();
        let status = http
            .put(format!("http://{host}/v1/keys"))
            .basic_auth(name, Some(&user.password))
            .body(user.account.pre_key_upload().encode())
            .send()
            .await
            .unwrap()
            .status();
        assert!(status.is_success());
        user
    }

    async fn set_push_token(&self, host: &str, token: &str) {
        let status = reqwest::Client::new()
            .put(format!("http://{host}/v1/push-token"))
            .basic_auth(self.name, Some(&self.password))
            .json(&json!({ "token": token }))
            .send()
            .await
            .unwrap()
            .status();
        assert_eq!(status, StatusCode::NO_CONTENT);
    }

    async fn connect(&self, host: &str) -> Ws {
        let mut req = format!("ws://{host}/v1/ws").into_client_request().unwrap();
        let token = base64::engine::general_purpose::STANDARD.encode(format!("{}:{}", self.name, self.password));
        req.headers_mut().insert("Authorization", format!("Basic {token}").parse().unwrap());
        tokio_tungstenite::connect_async(req).await.unwrap().0
    }

    fn session_with(&self, other: &User) -> Session {
        let up = other.account.pre_key_upload();
        let bundle = kuantum_protocol::PreKeyBundle {
            identity_key: up.identity_key,
            signed_pre_key: up.signed_pre_key,
            kem_pre_key: up.last_resort_kem_pre_key,
            one_time_pre_key: None,
        };
        Session::initiate(&self.account, &bundle).unwrap()
    }
}

async fn send(ws: &mut Ws, seq: &mut u64, session: &mut Session, to: &str) {
    *seq += 1;
    let envelope = session.encrypt(b"secret text").unwrap().encode();
    let frame = ClientFrame::Send { client_seq: *seq, ephemeral: false, to, envelope: &envelope };
    ws.send(Message::Binary(frame.encode().into())).await.unwrap();
}

async fn wait_for_pushes(google: &FakeGoogle, n: usize) {
    for _ in 0..100 {
        if google.pushes.lock().unwrap().len() >= n {
            return;
        }
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    panic!("expected {n} pushes, got {}", google.pushes.lock().unwrap().len());
}

#[tokio::test]
async fn offline_recipients_get_content_free_wake_ups() {
    let google = Arc::new(FakeGoogle::default());
    let google_host = listen(
        axum::Router::new()
            .route("/token", post(fake_token))
            .route("/v1/projects/kuantum-test/messages:send", post(fake_send))
            .with_state(google.clone()),
    )
    .await;

    *google.audience.lock().unwrap() = format!("http://{google_host}/token");
    let service_account = json!({
        "type": "service_account",
        "project_id": "kuantum-test",
        "client_email": "kuantum@test.iam.gserviceaccount.com",
        "private_key": test_key_pair().0,
        "token_uri": format!("http://{google_host}/token"),
    });
    let push = Push::new(&service_account.to_string(), &format!("http://{google_host}")).unwrap();
    let store = kuantum_server::attachments::AttachmentStore::open(
        std::env::temp_dir().join(format!("kuantum-push-{}", std::process::id())),
    )
    .unwrap();
    let state = AppState::with_push(Db::open(":memory:").unwrap(), store, Some(push));
    let host = listen(router(state.clone())).await;

    let alice = User::register(&host, "alice").await;
    let bob = User::register(&host, "bob").await;
    let carol = User::register(&host, "carol").await;
    bob.set_push_token(&host, "bob-device").await;
    carol.set_push_token(&host, "dead-device").await;

    let mut to_bob = alice.session_with(&bob);
    let mut to_carol = alice.session_with(&carol);
    let mut ws = alice.connect(&host).await;
    let mut seq = 0;

    // Bob is offline: one wake-up, carrying nothing about the message.
    send(&mut ws, &mut seq, &mut to_bob, "bob").await;
    wait_for_pushes(&google, 1).await;
    let first = google.pushes.lock().unwrap()[0].clone();
    assert_eq!(first["message"]["token"], "bob-device");
    assert_eq!(first["message"]["data"], json!({ "type": "wake" }));
    assert_eq!(first["message"]["android"]["priority"], "HIGH");
    let text = first.to_string();
    assert!(!text.contains("alice") && !text.contains("secret"), "push leaked metadata: {text}");

    // More messages right away are coalesced into that one wake-up.
    send(&mut ws, &mut seq, &mut to_bob, "bob").await;
    send(&mut ws, &mut seq, &mut to_bob, "bob").await;
    tokio::time::sleep(Duration::from_millis(300)).await;
    assert_eq!(google.pushes.lock().unwrap().len(), 1);

    // Bob online: live delivery, no push.
    let bob_ws = bob.connect(&host).await;
    tokio::time::sleep(Duration::from_millis(100)).await;
    send(&mut ws, &mut seq, &mut to_bob, "bob").await;
    tokio::time::sleep(Duration::from_millis(300)).await;
    assert_eq!(google.pushes.lock().unwrap().len(), 1);

    // Bob leaves again: the next message pushes (connecting reset the coalescing window).
    drop(bob_ws);
    tokio::time::sleep(Duration::from_millis(200)).await;
    send(&mut ws, &mut seq, &mut to_bob, "bob").await;
    wait_for_pushes(&google, 2).await;

    // Carol uninstalled the app: FCM says UNREGISTERED and the server forgets her token.
    let carol_id = state.db().user_id("carol").unwrap().unwrap();
    send(&mut ws, &mut seq, &mut to_carol, "carol").await;
    wait_for_pushes(&google, 3).await;
    for _ in 0..50 {
        if state.db().push_token(carol_id).unwrap().is_none() {
            break;
        }
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    assert_eq!(state.db().push_token(carol_id).unwrap(), None);

    // The OAuth access token was fetched once and cached.
    assert_eq!(*google.token_requests.lock().unwrap(), 1);
}
