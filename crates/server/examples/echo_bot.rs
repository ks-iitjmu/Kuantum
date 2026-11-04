//! A test contact for the Android app: registers a user, then replies to every message.
//! It sends delivered/read receipts and a typing indicator, so every UI state can be exercised.
//!
//!   cargo run -p kuantum-server --example echo_bot -- [username] [server]
//!   cargo run -p kuantum-server --example echo_bot -- imogen http://127.0.0.1:8080 --greet kunal
//!
//! Test tool only: its account lives in memory, and it re-uploads fresh keys on every start.

use std::collections::HashMap;
use std::time::Duration;

use futures_util::{SinkExt as _, StreamExt as _};
use kuantum_protocol::{Account, Envelope, PreKeyBundle, Session};
use kuantum_server::frames::{ClientFrame, ServerFrame};
use serde_json::{Value, json};
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::tungstenite::client::IntoClientRequest as _;

type Ws = tokio_tungstenite::WebSocketStream<tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>>;

struct Bot {
    name: String,
    account: Account,
    sessions: HashMap<String, Session>,
    seq: u64,
}

#[tokio::main]
async fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let name = args.first().cloned().unwrap_or_else(|| "imogen".into());
    let server =
        args.get(1).filter(|a| !a.starts_with("--")).cloned().unwrap_or_else(|| "http://127.0.0.1:8080".into());
    let greet = args.iter().position(|a| a == "--greet").and_then(|i| args.get(i + 1)).cloned();
    let password = format!("echo-bot-{name}-not-a-real-secret-0123456789");

    let http = reqwest::Client::new();
    let res = http
        .post(format!("{server}/v1/register"))
        .json(&json!({ "username": name, "password": password }))
        .send()
        .await;
    match res.map(|r| r.status().as_u16()) {
        Ok(201) => println!("registered @{name}"),
        Ok(409) => println!("@{name} exists, reusing it"),
        other => panic!("register failed: {other:?}"),
    }
    let account = Account::create(20);
    let status = http
        .put(format!("{server}/v1/keys"))
        .basic_auth(&name, Some(&password))
        .body(account.pre_key_upload().encode())
        .send()
        .await
        .unwrap()
        .status();
    assert!(status.is_success(), "key upload failed: {status}");

    let mut req = format!("{}/v1/ws", server.replacen("http", "ws", 1)).into_client_request().unwrap();
    let token = base64::Engine::encode(&base64::engine::general_purpose::STANDARD, format!("{name}:{password}"));
    req.headers_mut().insert("Authorization", format!("Basic {token}").parse().unwrap());
    let (mut ws, _) = tokio_tungstenite::connect_async(req).await.expect("websocket");
    println!("@{name} is online, waiting for messages…");

    let mut bot = Bot { name, account, sessions: HashMap::new(), seq: 0 };

    if let Some(to) = greet {
        let bundle = http
            .get(format!("{server}/v1/users/{to}/keys"))
            .basic_auth(&bot.name, Some(&password))
            .send()
            .await
            .unwrap()
            .bytes()
            .await
            .unwrap();
        let session = Session::initiate(&bot.account, &PreKeyBundle::decode(&bundle).unwrap()).unwrap();
        bot.sessions.insert(to.clone(), session);
        for text in
            ["Hi! 👋", "I'm an echo bot. Message me and I'll reply.", "Everything here is post-quantum encrypted 🔐"]
        {
            bot.send(&mut ws, &to, &text_payload(text), false).await;
        }
    }

    while let Some(Ok(msg)) = ws.next().await {
        let Message::Binary(frame) = msg else { continue };
        let Some(ServerFrame::Message { server_id, from, envelope, .. }) = ServerFrame::decode(&frame) else {
            continue;
        };
        let from = from.to_owned();
        let payload = bot.decrypt(&from, envelope);
        if server_id != 0 {
            ws.send(Message::Binary(ClientFrame::Ack { ids: vec![server_id] }.encode().into())).await.unwrap();
        }
        let Some(payload) = payload else { continue };
        if payload["type"] != "text" {
            continue;
        }
        let body = payload["body"].as_str().unwrap_or_default().to_owned();
        let id = payload["id"].as_str().unwrap_or_default().to_owned();
        println!("@{from}: {body}");

        bot.send(&mut ws, &from, &json!({ "type": "receipt", "status": 2, "ids": [id] }), false).await;
        tokio::time::sleep(Duration::from_millis(600)).await;
        bot.send(&mut ws, &from, &json!({ "type": "receipt", "status": 3, "ids": [id] }), false).await;
        bot.send(&mut ws, &from, &json!({ "type": "typing" }), true).await;
        tokio::time::sleep(Duration::from_millis(1500)).await;

        if let Some(attachment) = payload.get("attachment") {
            // Fetch the encrypted blob and decrypt it with the key from the (E2E-encrypted) message.
            let reply = match fetch_and_decrypt(&http, &server, &bot.name, &password, attachment).await {
                Ok(plaintext) => format!(
                    "Got your {} ({} bytes) and decrypted it ✓ Sending it back.",
                    attachment["name"].as_str().unwrap_or("file"),
                    plaintext.len()
                ),
                Err(e) => format!("Couldn't decrypt your attachment: {e}"),
            };
            println!("  attachment: {reply}");
            bot.send(&mut ws, &from, &text_payload(&reply), false).await;
            let mut echo = text_payload("");
            echo["attachment"] = attachment.clone();
            bot.send(&mut ws, &from, &echo, false).await;
            continue;
        }
        bot.send(&mut ws, &from, &text_payload(&format!("You said: {body}")), false).await;
    }
}

impl Bot {
    fn decrypt(&mut self, from: &str, bytes: &[u8]) -> Option<Value> {
        let envelope = Envelope::decode(bytes).ok()?;
        let plaintext = match self.sessions.get_mut(from).map(|s| s.decrypt(&envelope)) {
            Some(Ok(p)) => p,
            _ if envelope.is_prekey() => {
                let (session, p) = Session::respond(&mut self.account, &envelope).ok()?;
                self.sessions.insert(from.to_owned(), session);
                p
            }
            _ => return None,
        };
        serde_json::from_slice(&plaintext).ok()
    }

    async fn send(&mut self, ws: &mut Ws, to: &str, payload: &Value, ephemeral: bool) {
        let Some(session) = self.sessions.get_mut(to) else { return };
        let envelope = session.encrypt(payload.to_string().as_bytes()).unwrap().encode();
        self.seq += 1;
        let frame = ClientFrame::Send { client_seq: self.seq, ephemeral, to, envelope: &envelope };
        ws.send(Message::Binary(frame.encode().into())).await.unwrap();
    }
}

async fn fetch_and_decrypt(
    http: &reqwest::Client,
    server: &str,
    name: &str,
    password: &str,
    a: &Value,
) -> Result<Vec<u8>, String> {
    use base64::Engine as _;
    let b64 = |v: &Value| {
        base64::engine::general_purpose::STANDARD.decode(v.as_str().unwrap_or_default()).map_err(|e| e.to_string())
    };
    let id = a["id"].as_str().ok_or("no id")?;
    let blob = http
        .get(format!("{server}/v1/attachments/{id}"))
        .basic_auth(name, Some(password))
        .send()
        .await
        .and_then(|r| r.error_for_status())
        .map_err(|e| e.to_string())?
        .bytes()
        .await
        .map_err(|e| e.to_string())?;
    let key: [u8; 32] = b64(&a["key"])?.try_into().map_err(|_| "bad key")?;
    let digest: [u8; 32] = b64(&a["digest"])?.try_into().map_err(|_| "bad digest")?;
    let size = a["size"].as_u64().ok_or("no size")?;
    kuantum_protocol::decrypt_attachment(&blob, &key, &digest, size).map_err(|e| e.to_string())
}

fn text_payload(body: &str) -> Value {
    let nanos = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos();
    json!({ "type": "text", "id": format!("bot-{nanos:x}"), "body": body })
}
