//! End-to-end: real server on a random port, real HTTP + WebSocket clients,
//! real protocol sessions encrypting on both ends.

use std::time::Duration;

use base64::Engine as _;
use futures_util::{SinkExt as _, StreamExt as _};
use kuantum_protocol::{Account, Envelope, PreKeyBundle, PreKeyUpload, Session};
use kuantum_server::attachments::AttachmentStore;
use kuantum_server::frames::{ClientFrame, ErrorCode, ServerFrame};
use kuantum_server::{AppState, Limit, Options, RateLimits, db::Db, router};
use reqwest::StatusCode;
use serde_json::Value;
use tokio::io::AsyncWriteExt as _;
use tokio::net::TcpStream;
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::tungstenite::client::IntoClientRequest as _;
use tokio_tungstenite::{MaybeTlsStream, WebSocketStream};

async fn start_server() -> String {
    start_server_with_state().await.0
}

async fn start_server_with_state() -> (String, std::sync::Arc<AppState>) {
    start_server_with_options(Options::default()).await
}

async fn start_server_with_options(options: Options) -> (String, std::sync::Arc<AppState>) {
    static NEXT: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);
    let dir = std::env::temp_dir().join(format!(
        "kuantum-test-{}-{}",
        std::process::id(),
        NEXT.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
    ));
    let state =
        AppState::with_options(Db::open(":memory:").unwrap(), AttachmentStore::open(dir).unwrap(), None, options);
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let app = router(state.clone()).into_make_service_with_connect_info::<std::net::SocketAddr>();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    (format!("127.0.0.1:{}", addr.port()), state)
}

struct Client {
    http: reqwest::Client,
    host: String,
    username: String,
    password: String,
}

impl Client {
    /// A client for an account registered earlier (passwords are derived from the username).
    fn existing(host: &str, username: &str) -> Self {
        Self {
            http: reqwest::Client::new(),
            host: host.to_owned(),
            username: username.to_owned(),
            password: format!("{username}-{}", "x".repeat(40)),
        }
    }

    async fn register(host: &str, username: &str) -> Self {
        let client = Self::existing(host, username);
        let res = client
            .http
            .post(client.url("/v1/register"))
            .json(&serde_json::json!({ "username": username, "password": client.password }))
            .send()
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::CREATED);
        client
    }

    fn url(&self, path: &str) -> String {
        format!("http://{}{path}", self.host)
    }

    fn auth(&self, req: reqwest::RequestBuilder) -> reqwest::RequestBuilder {
        req.basic_auth(&self.username, Some(&self.password))
    }

    async fn upload_keys(&self, account: &Account) {
        let res = self
            .auth(self.http.put(self.url("/v1/keys")))
            .body(account.pre_key_upload().encode())
            .send()
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::NO_CONTENT);
    }

    async fn fetch_bundle(&self, username: &str) -> PreKeyBundle {
        let res = self.auth(self.http.get(self.url(&format!("/v1/users/{username}/keys")))).send().await.unwrap();
        assert_eq!(res.status(), StatusCode::OK);
        PreKeyBundle::decode(&res.bytes().await.unwrap()).unwrap()
    }

    async fn key_counts(&self) -> (u64, u64) {
        let res = self.auth(self.http.get(self.url("/v1/keys/count"))).send().await.unwrap();
        let v: serde_json::Value = res.json().await.unwrap();
        (v["one_time"].as_u64().unwrap(), v["kem_one_time"].as_u64().unwrap())
    }

    async fn connect(&self) -> Ws {
        let mut req = format!("ws://{}/v1/ws", self.host).into_client_request().unwrap();
        let token = base64::engine::general_purpose::STANDARD.encode(format!("{}:{}", self.username, self.password));
        req.headers_mut().insert("Authorization", format!("Basic {token}").parse().unwrap());
        let (socket, _) = tokio_tungstenite::connect_async(req).await.unwrap();
        Ws(socket)
    }
}

struct Ws(WebSocketStream<MaybeTlsStream<TcpStream>>);

impl Ws {
    async fn send(&mut self, frame: ClientFrame<'_>) {
        self.0.send(Message::Binary(frame.encode().into())).await.unwrap();
    }

    async fn send_envelope(&mut self, seq: u64, to: &str, envelope: &Envelope, ephemeral: bool) {
        self.send(ClientFrame::Send { client_seq: seq, ephemeral, to, envelope: &envelope.encode() }).await;
    }

    async fn recv(&mut self) -> Vec<u8> {
        loop {
            let msg =
                tokio::time::timeout(Duration::from_secs(5), self.0.next()).await.expect("timed out").unwrap().unwrap();
            if let Message::Binary(b) = msg {
                return b.to_vec();
            }
        }
    }

    /// (server id, sender, envelope)
    async fn expect_message(&mut self) -> (i64, String, Envelope) {
        let frame = self.recv().await;
        match ServerFrame::decode(&frame).unwrap() {
            ServerFrame::Message { server_id, from, envelope, .. } => {
                (server_id, from.to_owned(), Envelope::decode(envelope).unwrap())
            }
            other => panic!("expected MESSAGE, got {other:?}"),
        }
    }

    async fn expect(&mut self, expected: ServerFrame<'_>) {
        let frame = self.recv().await;
        assert_eq!(ServerFrame::decode(&frame).unwrap(), expected);
    }

    async fn expect_sent(&mut self, seq: u64) -> i64 {
        let frame = self.recv().await;
        match ServerFrame::decode(&frame).unwrap() {
            ServerFrame::Sent { client_seq, server_id, .. } if client_seq == seq => server_id,
            other => panic!("expected SENT {seq}, got {other:?}"),
        }
    }

    async fn expect_silence(&mut self) {
        let next = tokio::time::timeout(Duration::from_millis(200), self.0.next()).await;
        assert!(next.is_err(), "unexpected frame: {next:?}");
    }

    async fn expect_closed(&mut self) {
        let next = tokio::time::timeout(Duration::from_secs(5), self.0.next()).await.expect("timed out");
        assert!(matches!(next, None | Some(Ok(Message::Close(_))) | Some(Err(_))), "{next:?}");
    }
}

#[tokio::test]
async fn full_conversation_offline_then_online() {
    let host = start_server().await;
    let (alice_http, bob_http) = (Client::register(&host, "alice").await, Client::register(&host, "bob").await);
    let alice = Account::create(10);
    let mut bob = Account::create(10);
    alice_http.upload_keys(&alice).await;
    bob_http.upload_keys(&bob).await;

    // Alice starts a session while Bob is offline.
    let bundle = alice_http.fetch_bundle("bob").await;
    assert_eq!(bob_http.key_counts().await, (9, 9)); // one of each consumed
    let mut alice_session = Session::initiate(&alice, &bundle).unwrap();

    let mut alice_ws = alice_http.connect().await;
    alice_ws.expect(ServerFrame::QueueEmpty).await;
    for (seq, text) in [(1, "hello bob"), (2, "are you there?")] {
        alice_ws.send_envelope(seq, "bob", &alice_session.encrypt(text.as_bytes()).unwrap(), false).await;
        assert!(alice_ws.expect_sent(seq).await > 0);
    }

    // Bob comes online and receives the queue in order.
    let mut bob_ws = bob_http.connect().await;
    let (id1, from, first) = bob_ws.expect_message().await;
    assert_eq!(from, "alice");
    let (mut bob_session, plaintext) = Session::respond(&mut bob, &first).unwrap();
    assert_eq!(plaintext, b"hello bob");
    let (id2, _, second) = bob_ws.expect_message().await;
    assert_eq!(bob_session.decrypt(&second).unwrap(), b"are you there?");
    bob_ws.expect(ServerFrame::QueueEmpty).await;
    bob_ws.send(ClientFrame::Ack { ids: vec![id1, id2] }).await;

    // Both online: live delivery in both directions.
    bob_ws.send_envelope(1, "alice", &bob_session.encrypt(b"hi alice!").unwrap(), false).await;
    bob_ws.expect_sent(1).await;
    let (id, from, reply) = alice_ws.expect_message().await;
    assert_eq!(from, "bob");
    assert_eq!(alice_session.decrypt(&reply).unwrap(), b"hi alice!");
    alice_ws.send(ClientFrame::Ack { ids: vec![id] }).await;

    alice_ws.send_envelope(3, "bob", &alice_session.encrypt(b"great").unwrap(), false).await;
    alice_ws.expect_sent(3).await;
    let (_, _, m) = bob_ws.expect_message().await;
    assert!(!m.is_prekey()); // Alice switched to normal messages after Bob's reply
    assert_eq!(bob_session.decrypt(&m).unwrap(), b"great");
}

#[tokio::test]
async fn unacked_messages_are_redelivered_acked_ones_are_not() {
    let host = start_server().await;
    let alice = Client::register(&host, "alice").await;
    let bob = Client::register(&host, "bob").await;
    let (alice_acc, bob_acc) = (Account::create(1), Account::create(1));
    bob.upload_keys(&bob_acc).await;
    let mut session = Session::initiate(&alice_acc, &alice.fetch_bundle("bob").await).unwrap();

    let mut a = alice.connect().await;
    a.expect(ServerFrame::QueueEmpty).await;
    for seq in 1..=3 {
        a.send_envelope(seq, "bob", &session.encrypt(b"m").unwrap(), false).await;
        a.expect_sent(seq).await;
    }

    let mut b = bob.connect().await;
    let ids: Vec<_> = [b.expect_message().await.0, b.expect_message().await.0, b.expect_message().await.0].into();
    b.expect(ServerFrame::QueueEmpty).await;
    b.send(ClientFrame::Ack { ids: vec![ids[0]] }).await;
    drop(b);

    let mut b = bob.connect().await;
    assert_eq!(b.expect_message().await.0, ids[1]);
    assert_eq!(b.expect_message().await.0, ids[2]);
    b.expect(ServerFrame::QueueEmpty).await;
    b.send(ClientFrame::Ack { ids: ids[1..].to_vec() }).await;
    drop(b);

    let mut b = bob.connect().await;
    b.expect(ServerFrame::QueueEmpty).await;
    b.expect_silence().await;
}

#[tokio::test]
async fn ephemeral_messages_are_live_only() {
    let host = start_server().await;
    let alice = Client::register(&host, "alice").await;
    let bob = Client::register(&host, "bob").await;
    let bob_acc = Account::create(2);
    bob.upload_keys(&bob_acc).await;
    let mut session = Session::initiate(&Account::create(0), &alice.fetch_bundle("bob").await).unwrap();
    let mut a = alice.connect().await;
    a.expect(ServerFrame::QueueEmpty).await;

    // Bob offline: typing indicator is dropped, not queued.
    a.send_envelope(1, "bob", &session.encrypt(b"typing").unwrap(), true).await;
    assert_eq!(a.expect_sent(1).await, 0);
    let mut b = bob.connect().await;
    b.expect(ServerFrame::QueueEmpty).await;

    // Bob online: delivered live with server id 0.
    a.send_envelope(2, "bob", &session.encrypt(b"typing").unwrap(), true).await;
    a.expect_sent(2).await;
    let (id, from, _) = b.expect_message().await;
    assert_eq!((id, from.as_str()), (0, "alice"));
}

#[tokio::test]
async fn send_errors() {
    let host = start_server().await;
    let alice = Client::register(&host, "alice").await;
    Client::register(&host, "bob").await;
    let bob_acc = Account::create(1);
    let mut session = Session::initiate(
        &Account::create(0),
        &PreKeyBundle::decode(&{
            let up = bob_acc.pre_key_upload();
            PreKeyBundle {
                identity_key: up.identity_key,
                signed_pre_key: up.signed_pre_key,
                kem_pre_key: up.last_resort_kem_pre_key,
                one_time_pre_key: None,
            }
            .encode()
        })
        .unwrap(),
    )
    .unwrap();
    let mut a = alice.connect().await;
    a.expect(ServerFrame::QueueEmpty).await;

    a.send_envelope(1, "nobody", &session.encrypt(b"x").unwrap(), false).await;
    a.expect(ServerFrame::Error { client_seq: 1, code: ErrorCode::UnknownRecipient as u8 }).await;

    a.send(ClientFrame::Send { client_seq: 2, ephemeral: false, to: "bob", envelope: b"not an envelope" }).await;
    a.expect(ServerFrame::Error { client_seq: 2, code: ErrorCode::Malformed as u8 }).await;

    a.0.send(Message::Binary(vec![0xff, 1, 2].into())).await.unwrap();
    a.expect(ServerFrame::Error { client_seq: 0, code: ErrorCode::Malformed as u8 }).await;
}

#[tokio::test]
async fn new_connection_replaces_old_one() {
    let host = start_server().await;
    let alice = Client::register(&host, "alice").await;
    let mut first = alice.connect().await;
    first.expect(ServerFrame::QueueEmpty).await;
    let mut second = alice.connect().await;
    second.expect(ServerFrame::QueueEmpty).await;
    first.expect_closed().await;
}

#[tokio::test]
async fn http_auth_registration_and_key_rules() {
    let host = start_server().await;
    let http = reqwest::Client::new();
    let url = |p: &str| format!("http://{host}{p}");
    let register = |name: &str, pw: &str| {
        http.post(url("/v1/register")).json(&serde_json::json!({ "username": name, "password": pw })).send()
    };
    assert_eq!(register("Bad Name", &"x".repeat(40)).await.unwrap().status(), StatusCode::BAD_REQUEST);
    assert_eq!(register("carol", "short").await.unwrap().status(), StatusCode::BAD_REQUEST);

    let carol = Client::register(&host, "carol").await;
    assert_eq!(register("carol", &"y".repeat(40)).await.unwrap().status(), StatusCode::CONFLICT);

    // Wrong password / no auth.
    let res = http.get(url("/v1/keys/count")).basic_auth("carol", Some("wrong")).send().await.unwrap();
    assert_eq!(res.status(), StatusCode::UNAUTHORIZED);
    assert_eq!(http.get(url("/v1/keys/count")).send().await.unwrap().status(), StatusCode::UNAUTHORIZED);

    // No keys yet.
    let res = carol.auth(http.get(url("/v1/users/carol/keys"))).send().await.unwrap();
    assert_eq!(res.status(), StatusCode::NOT_FOUND);

    // Forged upload (bad signature) is rejected.
    let mut account = Account::create(2);
    let mut forged = account.pre_key_upload();
    forged.one_time_kem_pre_keys[0].public_key[0] ^= 1;
    let res = carol.auth(http.put(url("/v1/keys"))).body(forged.encode()).send().await.unwrap();
    assert_eq!(res.status(), StatusCode::BAD_REQUEST);

    // Top-up before registering keys is refused; after registering it works.
    let top_up = PreKeyUpload {
        one_time_pre_keys: account.generate_one_time_pre_keys(3),
        one_time_kem_pre_keys: account.generate_one_time_kem_pre_keys(3),
        ..account.pre_key_upload()
    };
    let res = carol.auth(http.post(url("/v1/keys"))).body(top_up.encode()).send().await.unwrap();
    assert_eq!(res.status(), StatusCode::CONFLICT);
    let fresh = Account::create(2);
    carol.upload_keys(&fresh).await;
    let res = carol.auth(http.post(url("/v1/keys"))).body(top_up.encode()).send().await.unwrap();
    assert_eq!(res.status(), StatusCode::CONFLICT); // different identity key
    let top_up = PreKeyUpload { one_time_pre_keys: vec![], one_time_kem_pre_keys: vec![], ..fresh.pre_key_upload() };
    let res = carol.auth(http.post(url("/v1/keys"))).body(top_up.encode()).send().await.unwrap();
    assert_eq!(res.status(), StatusCode::NO_CONTENT);
    assert_eq!(carol.key_counts().await, (2, 2));

    // Draining the one-time keys falls back to the last-resort KEM key and no X25519 one-time key.
    for _ in 0..2 {
        assert!(carol.fetch_bundle("carol").await.one_time_pre_key.is_some());
    }
    let bundle = carol.fetch_bundle("carol").await;
    assert!(bundle.one_time_pre_key.is_none());
    assert_eq!(bundle.kem_pre_key, fresh.pre_key_upload().last_resort_kem_pre_key);
    bundle.verify().unwrap();

    // Account deletion.
    let res = carol.auth(http.delete(url("/v1/account"))).send().await.unwrap();
    assert_eq!(res.status(), StatusCode::NO_CONTENT);
    let res = carol.auth(http.get(url("/v1/keys/count"))).send().await.unwrap();
    assert_eq!(res.status(), StatusCode::UNAUTHORIZED);
}

#[tokio::test]
async fn encrypted_attachments_round_trip() {
    let (host, state) = start_server_with_state().await;
    let alice = Client::register(&host, "alice").await;
    let bob = Client::register(&host, "bob").await;
    let url = |p: &str| format!("http://{host}{p}");

    // Alice encrypts on her device and uploads only the opaque blob.
    let photo: Vec<u8> = (0..200_000u32).map(|i| (i * 7 % 256) as u8).collect();
    let enc = kuantum_protocol::encrypt_attachment(&photo);
    let res = alice.auth(alice.http.post(url("/v1/attachments"))).body(enc.blob.clone()).send().await.unwrap();
    assert_eq!(res.status(), StatusCode::OK);
    let id = res.json::<serde_json::Value>().await.unwrap()["id"].as_str().unwrap().to_owned();
    assert_eq!(id.len(), 32);

    // Bob downloads it and decrypts with the key from Alice's (end-to-end encrypted) message.
    let res = bob.auth(bob.http.get(url(&format!("/v1/attachments/{id}")))).send().await.unwrap();
    assert_eq!(res.status(), StatusCode::OK);
    let blob = res.bytes().await.unwrap();
    assert_eq!(&blob[..], &enc.blob[..]);
    assert!(!blob.windows(64).any(|w| photo.windows(64).next() == Some(w)), "server holds plaintext");
    let decrypted = kuantum_protocol::decrypt_attachment(&blob, &enc.key, &enc.digest, photo.len() as u64).unwrap();
    assert_eq!(decrypted, photo);

    // Auth required; unknown and malformed ids are 404; oversized uploads are refused.
    let http = reqwest::Client::new();
    assert_eq!(
        http.get(url(&format!("/v1/attachments/{id}"))).send().await.unwrap().status(),
        StatusCode::UNAUTHORIZED
    );
    let missing = bob.auth(bob.http.get(url(&format!("/v1/attachments/{}", "0".repeat(32))))).send().await.unwrap();
    assert_eq!(missing.status(), StatusCode::NOT_FOUND);
    let traversal = bob.auth(bob.http.get(url("/v1/attachments/..%2F..%2Fetc%2Fpasswd"))).send().await.unwrap();
    assert_eq!(traversal.status(), StatusCode::NOT_FOUND);
    let huge = vec![0u8; kuantum_server::attachments::MAX_ATTACHMENT_BYTES + 1];
    let res = alice.auth(alice.http.post(url("/v1/attachments"))).body(huge).send().await.unwrap();
    assert_eq!(res.status(), StatusCode::PAYLOAD_TOO_LARGE);

    // Expiry removes the blob.
    assert_eq!(kuantum_server::attachments::purge(&state, kuantum_server::now_ms() + 1), 1);
    let gone = bob.auth(bob.http.get(url(&format!("/v1/attachments/{id}")))).send().await.unwrap();
    assert_eq!(gone.status(), StatusCode::NOT_FOUND);
}

fn b64(bytes: &[u8]) -> String {
    base64::engine::general_purpose::STANDARD.encode(bytes)
}

impl Client {
    async fn set_access_key(&self, key: &[u8]) -> StatusCode {
        let req = self.auth(self.http.put(self.url("/v1/access-key"))).json(&serde_json::json!({ "key": b64(key) }));
        req.send().await.unwrap().status()
    }

    async fn put_json(&self, path: &str, body: serde_json::Value) -> StatusCode {
        self.auth(self.http.put(self.url(path))).json(&body).send().await.unwrap().status()
    }
}

/// Unauthenticated sealed send; returns (status, JSON body or Null).
async fn post_sealed(host: &str, to: &str, key: Option<&[u8]>, body: Vec<u8>, ephemeral: bool) -> (StatusCode, Value) {
    let query = if ephemeral { "?ephemeral=true" } else { "" };
    let mut req = reqwest::Client::new().post(format!("http://{host}/v1/sealed/{to}{query}")).body(body);
    if let Some(key) = key {
        req = req.header("X-Access-Key", b64(key));
    }
    let res = req.send().await.unwrap();
    let status = res.status();
    (status, res.json().await.unwrap_or(Value::Null))
}

async fn get_presence(host: &str, of: &str, key: Option<&[u8]>) -> (StatusCode, Value) {
    let mut req = reqwest::Client::new().get(format!("http://{host}/v1/presence/{of}"));
    if let Some(key) = key {
        req = req.header("X-Access-Key", b64(key));
    }
    let res = req.send().await.unwrap();
    let status = res.status();
    (status, res.json().await.unwrap_or(Value::Null))
}

#[tokio::test]
async fn sealed_sender_messages_hide_the_sender() {
    let host = start_server().await;
    let alice = Client::register(&host, "alice").await;
    let bob = Client::register(&host, "bob").await;
    let (alice_acc, mut bob_acc) = (Account::create(1), Account::create(1));
    bob.upload_keys(&bob_acc).await;
    let bob_key = [7u8; 16];
    assert_eq!(bob.set_access_key(&bob_key).await, StatusCode::NO_CONTENT);
    assert_eq!(bob.set_access_key(&[1u8; 15]).await, StatusCode::BAD_REQUEST);

    // Alice seals her first message; the server can't tell who it's from.
    let mut session = Session::initiate(&alice_acc, &alice.fetch_bundle("bob").await).unwrap();
    let envelope = session.encrypt(b"sealed hello").unwrap().encode();
    let sealed = kuantum_protocol::seal("alice", &bob_acc.identity_key(), &envelope).unwrap();
    let (status, body) = post_sealed(&host, "bob", Some(&bob_key), sealed.clone(), false).await;
    assert_eq!(status, StatusCode::OK);
    let server_id = body["serverId"].as_i64().unwrap();
    assert!(server_id > 0 && body["sentAtMs"].as_i64().unwrap() > 0);

    let mut b = bob.connect().await;
    let frame = b.recv().await;
    let ServerFrame::Message { server_id: id, from, envelope: payload, .. } = ServerFrame::decode(&frame).unwrap()
    else {
        panic!("expected MESSAGE");
    };
    assert_eq!((id, from, payload), (server_id, "", &sealed[..]));
    let (sender, inner) = kuantum_protocol::unseal(&bob_acc, payload).unwrap();
    assert_eq!(sender, "alice");
    let inner = Envelope::decode(&inner).unwrap();
    assert_eq!(inner.pqxdh.as_ref().unwrap().identity_key, alice_acc.identity_key()); // the app checks this
    let (_, plaintext) = Session::respond(&mut bob_acc, &inner).unwrap();
    assert_eq!(plaintext, b"sealed hello");
    b.expect(ServerFrame::QueueEmpty).await;

    // Ephemeral: delivered live with server id 0, never queued.
    let (status, body) = post_sealed(&host, "bob", Some(&bob_key), b"typing".to_vec(), true).await;
    assert_eq!((status, body["serverId"].as_i64()), (StatusCode::OK, Some(0)));
    let frame = b.recv().await;
    assert!(matches!(ServerFrame::decode(&frame), Some(ServerFrame::Message { server_id: 0, from: "", .. })));
    drop(b);
    post_sealed(&host, "bob", Some(&bob_key), b"typing".to_vec(), true).await;
    let mut b = bob.connect().await;
    assert_eq!(b.expect_message_id().await, server_id); // only the unacked queued message
    b.expect(ServerFrame::QueueEmpty).await;

    // Unknown user, no access key set, wrong key and missing key all look the same.
    let (unknown, e1) = post_sealed(&host, "nobody", Some(&bob_key), b"x".to_vec(), false).await;
    let (no_key, e2) = post_sealed(&host, "alice", Some(&bob_key), b"x".to_vec(), false).await;
    let (wrong, e3) = post_sealed(&host, "bob", Some(&[8u8; 16]), b"x".to_vec(), false).await;
    let (missing, e4) = post_sealed(&host, "bob", None, b"x".to_vec(), false).await;
    for (status, body) in [(unknown, e1), (no_key, e2), (wrong, e3), (missing, e4)] {
        assert_eq!((status, body), (StatusCode::UNAUTHORIZED, serde_json::json!({ "error": "unauthorized" })));
    }
    let too_big = vec![0u8; kuantum_server::MAX_ENVELOPE_LEN + 1024 + 1];
    assert_eq!(post_sealed(&host, "bob", Some(&bob_key), too_big, false).await.0, StatusCode::PAYLOAD_TOO_LARGE);
    let max = vec![0u8; kuantum_server::MAX_ENVELOPE_LEN + 1024];
    assert_eq!(post_sealed(&host, "bob", Some(&bob_key), max, false).await.0, StatusCode::OK);
}

impl Ws {
    async fn expect_message_id(&mut self) -> i64 {
        match ServerFrame::decode(&self.recv().await).unwrap() {
            ServerFrame::Message { server_id, .. } => server_id,
            other => panic!("expected MESSAGE, got {other:?}"),
        }
    }
}

#[tokio::test]
async fn sealed_send_to_a_full_queue_is_507() {
    let (host, state) = start_server_with_state().await;
    let bob = Client::register(&host, "bob").await;
    bob.set_access_key(&[3u8; 16]).await;
    let bob_id = state.db().user_id("bob").unwrap().unwrap();
    for _ in 0..kuantum_server::db::MAX_QUEUED_MESSAGES {
        state.db().enqueue(bob_id, "", b"x", 0).unwrap().unwrap();
    }
    assert_eq!(
        post_sealed(&host, "bob", Some(&[3u8; 16]), b"x".to_vec(), false).await.0,
        StatusCode::INSUFFICIENT_STORAGE
    );
}

#[tokio::test]
async fn presence_is_visible_to_contacts_only() {
    let host = start_server().await;
    let bob = Client::register(&host, "bob").await;
    let key = [9u8; 16];
    let not_found = (StatusCode::NOT_FOUND, serde_json::json!({ "error": "not found" }));

    // No access key yet, unknown user, wrong or missing key: identical 404s.
    assert_eq!(get_presence(&host, "bob", Some(&key)).await, not_found);
    bob.set_access_key(&key).await;
    assert_eq!(get_presence(&host, "nobody", Some(&key)).await, not_found);
    assert_eq!(get_presence(&host, "bob", Some(&[1u8; 16])).await, not_found);
    assert_eq!(get_presence(&host, "bob", None).await, not_found);

    let presence = || get_presence(&host, "bob", Some(&key));
    assert_eq!(presence().await, (StatusCode::OK, serde_json::json!({ "online": false, "lastSeenMs": null })));

    // Online = connected and in the foreground.
    let ws = bob.connect().await;
    assert_eq!(presence().await.1["online"], false);
    assert_eq!(
        bob.put_json("/v1/presence/active", serde_json::json!({ "active": true })).await,
        StatusCode::NO_CONTENT
    );
    assert_eq!(presence().await.1, serde_json::json!({ "online": true, "lastSeenMs": null }));

    // Backgrounded: offline, last seen now.
    let before = kuantum_server::now_ms();
    bob.put_json("/v1/presence/active", serde_json::json!({ "active": false })).await;
    let (_, p) = presence().await;
    assert_eq!(p["online"], false);
    let seen = p["lastSeenMs"].as_i64().unwrap();
    assert!(seen >= before);

    // Foreground again, then the connection drops: last seen is updated.
    bob.put_json("/v1/presence/active", serde_json::json!({ "active": true })).await;
    assert_eq!(presence().await.1["online"], true);
    tokio::time::sleep(Duration::from_millis(5)).await;
    drop(ws);
    let mut p = presence().await.1;
    for _ in 0..50 {
        if p["online"] == false {
            break;
        }
        tokio::time::sleep(Duration::from_millis(20)).await;
        p = presence().await.1;
    }
    assert_eq!(p["online"], false);
    assert!(p["lastSeenMs"].as_i64().unwrap() > seen);
    // Reconnecting alone doesn't make the user online: the app must report being active.
    let _ws = bob.connect().await;
    assert_eq!(presence().await.1["online"], false);

    // Hidden presence is a 404 like everything else.
    assert_eq!(
        bob.put_json("/v1/presence/settings", serde_json::json!({ "visible": false })).await,
        StatusCode::NO_CONTENT
    );
    assert_eq!(presence().await, not_found);
    bob.put_json("/v1/presence/settings", serde_json::json!({ "visible": true })).await;
    assert_eq!(presence().await.0, StatusCode::OK);

    // Users named like the static presence routes can still be looked up.
    let active_user = Client::register(&host, "active").await;
    active_user.set_access_key(&key).await;
    assert_eq!(get_presence(&host, "active", Some(&key)).await.0, StatusCode::OK);

    // Account deletion removes the access key and presence data.
    let res = bob.auth(bob.http.delete(bob.url("/v1/account"))).send().await.unwrap();
    assert_eq!(res.status(), StatusCode::NO_CONTENT);
    assert_eq!(presence().await, not_found);
    assert_eq!(post_sealed(&host, "bob", Some(&key), b"x".to_vec(), false).await.0, StatusCode::UNAUTHORIZED);
}

#[tokio::test]
async fn http_rate_limits_answer_429_with_retry_after() {
    let limits = RateLimits {
        bundle_fetch: Limit::new(2, Duration::from_secs(60)),
        attachment_upload: Limit::new(1, Duration::from_secs(60)),
        sealed_send: Limit::new(3, Duration::from_secs(60)),
        presence_lookup: Limit::new(2, Duration::from_secs(60)),
        ..RateLimits::default()
    };
    let (host, _) = start_server_with_options(Options { limits, trust_proxy: false }).await;
    let http = reqwest::Client::new();

    // Registration: 10 per hour per IP, bad requests included.
    for i in 0..9 {
        Client::register(&host, &format!("user{i}")).await;
    }
    let res = http
        .post(format!("http://{host}/v1/register"))
        .json(&serde_json::json!({ "username": "Bad Name", "password": "x".repeat(40) }))
        .send()
        .await
        .unwrap();
    assert_eq!(res.status(), StatusCode::BAD_REQUEST);
    let res = http
        .post(format!("http://{host}/v1/register"))
        .json(&serde_json::json!({ "username": "late", "password": "x".repeat(40) }))
        .send()
        .await
        .unwrap();
    assert_eq!(res.status(), StatusCode::TOO_MANY_REQUESTS);
    let retry: u64 = res.headers()["retry-after"].to_str().unwrap().parse().unwrap();
    assert!((300..=360).contains(&retry), "{retry}");

    // Per account: another account has its own budget.
    let (a, b) = (Client::existing(&host, "user0"), Client::existing(&host, "user1"));
    a.upload_keys(&Account::create(5)).await;
    let fetch = |c: &Client| c.auth(c.http.get(c.url("/v1/users/user0/keys"))).send();
    assert_eq!(fetch(&a).await.unwrap().status(), StatusCode::OK);
    assert_eq!(fetch(&a).await.unwrap().status(), StatusCode::OK);
    let limited = fetch(&a).await.unwrap();
    assert_eq!(limited.status(), StatusCode::TOO_MANY_REQUESTS);
    assert!(limited.headers().contains_key("retry-after"));
    assert_eq!(fetch(&b).await.unwrap().status(), StatusCode::OK);

    let upload = || a.auth(a.http.post(a.url("/v1/attachments"))).body(vec![1u8; 100]).send();
    assert_eq!(upload().await.unwrap().status(), StatusCode::OK);
    assert_eq!(upload().await.unwrap().status(), StatusCode::TOO_MANY_REQUESTS);

    // Per IP, counted even when the access key is wrong.
    for _ in 0..3 {
        assert_eq!(post_sealed(&host, "user0", None, b"x".to_vec(), false).await.0, StatusCode::UNAUTHORIZED);
    }
    assert_eq!(post_sealed(&host, "user0", None, b"x".to_vec(), false).await.0, StatusCode::TOO_MANY_REQUESTS);
    for _ in 0..2 {
        assert_eq!(get_presence(&host, "user0", None).await.0, StatusCode::NOT_FOUND);
    }
    assert_eq!(get_presence(&host, "user0", None).await.0, StatusCode::TOO_MANY_REQUESTS);
}

#[tokio::test]
async fn forwarded_client_ip_is_used_only_behind_a_trusted_proxy() {
    let limits = RateLimits { presence_lookup: Limit::new(1, Duration::from_secs(60)), ..RateLimits::default() };
    for trust_proxy in [false, true] {
        let (host, _) = start_server_with_options(Options { limits, trust_proxy }).await;
        let lookup = |forwarded: &str| {
            reqwest::Client::new()
                .get(format!("http://{host}/v1/presence/nobody"))
                .header("X-Forwarded-For", forwarded)
                .send()
        };
        assert_eq!(lookup("1.1.1.1, 10.0.0.1").await.unwrap().status(), StatusCode::NOT_FOUND);
        // Same last entry: same client. A spoofed first entry doesn't help.
        assert_eq!(lookup("9.9.9.9, 10.0.0.1").await.unwrap().status(), StatusCode::TOO_MANY_REQUESTS);
        // A different proxy-reported client only counts separately when the proxy is trusted.
        let expected = if trust_proxy { StatusCode::NOT_FOUND } else { StatusCode::TOO_MANY_REQUESTS };
        assert_eq!(lookup("1.1.1.1, 10.0.0.2").await.unwrap().status(), expected);
    }
}

#[tokio::test]
async fn websocket_sends_are_rate_limited() {
    let limits = RateLimits { ws_send: Limit::new(3, Duration::from_secs(60)), ..RateLimits::default() };
    let (host, _) = start_server_with_options(Options { limits, trust_proxy: false }).await;
    let alice = Client::register(&host, "alice").await;
    let bob = Client::register(&host, "bob").await;
    bob.upload_keys(&Account::create(1)).await;
    let mut session = Session::initiate(&Account::create(0), &alice.fetch_bundle("bob").await).unwrap();
    let mut a = alice.connect().await;
    a.expect(ServerFrame::QueueEmpty).await;
    for seq in 1..=3 {
        a.send_envelope(seq, "bob", &session.encrypt(b"m").unwrap(), false).await;
        a.expect_sent(seq).await;
    }
    a.send_envelope(4, "bob", &session.encrypt(b"m").unwrap(), true).await;
    a.expect(ServerFrame::Error { client_seq: 4, code: ErrorCode::RateLimited as u8 }).await;
    assert_eq!(ErrorCode::RateLimited as u8, 5);
}

#[tokio::test]
async fn attachment_uploads_stream_and_clean_up_partial_files() {
    let (host, state) = start_server_with_state().await;
    let alice = Client::register(&host, "alice").await;
    let url = |p: &str| format!("http://{host}{p}");

    // A format 2 (streamed) attachment of a few MiB, uploaded and downloaded.
    let file: Vec<u8> = (0..3_000_000u32).map(|i| (i % 249) as u8).collect();
    let mut enc = kuantum_protocol::AttachmentEncryptor::new();
    let mut blob = Vec::new();
    for piece in file.chunks(100_000) {
        blob.extend(enc.update(piece));
    }
    let done = enc.finish();
    blob.extend_from_slice(&done.tail);
    let res = alice.auth(alice.http.post(url("/v1/attachments"))).body(blob.clone()).send().await.unwrap();
    let id = res.json::<Value>().await.unwrap()["id"].as_str().unwrap().to_owned();
    let res = alice.auth(alice.http.get(url(&format!("/v1/attachments/{id}")))).send().await.unwrap();
    assert_eq!(res.headers()["content-length"], blob.len().to_string().as_str());
    let mut dec = kuantum_protocol::AttachmentDecryptor::new(&done.key, &done.digest, done.size).unwrap();
    let mut plaintext = Vec::new();
    let mut res = res;
    while let Some(piece) = res.chunk().await.unwrap() {
        plaintext.extend(dec.update(&piece).unwrap());
    }
    dec.finish().unwrap();
    assert_eq!(plaintext, file);

    // A chunked upload (no Content-Length) that the client abandons leaves nothing behind.
    let mut tcp = TcpStream::connect(&host).await.unwrap();
    let auth = b64(format!("alice:{}", alice.password).as_bytes());
    let head = format!(
        "POST /v1/attachments HTTP/1.1\r\nHost: {host}\r\nAuthorization: Basic {auth}\r\nTransfer-Encoding: chunked\r\n\r\n"
    );
    tcp.write_all(head.as_bytes()).await.unwrap();
    for _ in 0..16 {
        tcp.write_all(format!("{:x}\r\n", 65536).as_bytes()).await.unwrap();
        tcp.write_all(&[0u8; 65536]).await.unwrap();
        tcp.write_all(b"\r\n").await.unwrap();
    }
    tokio::time::sleep(Duration::from_millis(200)).await;
    let part_files = || {
        std::fs::read_dir(state_dir(&state))
            .unwrap()
            .filter(|e| e.as_ref().unwrap().path().extension().is_some_and(|x| x == "part"))
            .count()
    };
    assert_eq!(part_files(), 1); // being streamed to disk
    drop(tcp);
    for _ in 0..50 {
        if part_files() == 0 {
            break;
        }
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    assert_eq!(part_files(), 0);
    assert_eq!(std::fs::read_dir(state_dir(&state)).unwrap().count(), 1); // only the first blob
}

fn state_dir(state: &AppState) -> std::path::PathBuf {
    state.attachments().dir().to_owned()
}
