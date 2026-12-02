//! One task per connected client.
//!
//! Delivery is at-least-once and in order: messages are read from the database (never from
//! memory), and are deleted only after the client ACKs them. A reconnecting client starts from the
//! beginning of its queue, so it must ignore server ids it has already processed.

use std::sync::Arc;

use axum::extract::State;
use axum::extract::ws::{Message, WebSocket, WebSocketUpgrade};
use axum::response::Response;
use kuantum_protocol::Envelope;

use crate::auth::AuthUser;
use crate::frames::{ClientFrame, ErrorCode, ServerFrame};
use crate::hub::Event;
use crate::{AppState, now_ms};

/// Largest envelope accepted (text messages; media goes through the attachment store).
pub const MAX_ENVELOPE_LEN: usize = 128 * 1024;
const MAX_FRAME_LEN: usize = MAX_ENVELOPE_LEN + 1024;
const BATCH: u32 = 100;

pub async fn upgrade(user: AuthUser, State(state): State<Arc<AppState>>, ws: WebSocketUpgrade) -> Response {
    ws.max_message_size(MAX_FRAME_LEN).on_upgrade(move |socket| async move { run(state, user, socket).await })
}

/// Marker error: the socket is gone, stop the task.
struct Closed;

async fn run(state: Arc<AppState>, user: AuthUser, socket: WebSocket) {
    let (connection_id, mut events) = state.hub.register(user.id);
    if let Some(push) = &state.push {
        push.reset(user.id);
    }
    tracing::debug!(user = %user.username, "connected");
    let mut conn = Connection { state: state.clone(), user, socket, cursor: 0 };
    let _ = conn.serve(&mut events).await;
    if state.hub.unregister(conn.user.id, connection_id) {
        let _ = state.db.set_last_seen(conn.user.id, now_ms()); // was online until now
    }
    tracing::debug!(user = %conn.user.username, "disconnected");
}

struct Connection {
    state: Arc<AppState>,
    user: AuthUser,
    socket: WebSocket,
    cursor: i64, // highest message id delivered on this connection
}

impl Connection {
    async fn serve(&mut self, events: &mut tokio::sync::mpsc::Receiver<Event>) -> Result<(), Closed> {
        self.flush_queue().await?;
        self.send(ServerFrame::QueueEmpty.encode()).await?;
        loop {
            tokio::select! {
                incoming = self.socket.recv() => match incoming {
                    Some(Ok(Message::Binary(frame))) => self.handle_frame(&frame).await?,
                    Some(Ok(Message::Close(_)) | Err(_)) | None => return Err(Closed),
                    Some(Ok(_)) => {} // ping/pong are answered automatically; text is ignored
                },
                event = events.recv() => match event {
                    Some(Event::Wake) => self.flush_queue().await?,
                    Some(Event::Ephemeral(frame)) => self.send(frame).await?,
                    None => return Err(Closed), // replaced by a newer connection, or too slow
                },
            }
        }
    }

    async fn handle_frame(&mut self, frame: &[u8]) -> Result<(), Closed> {
        match ClientFrame::decode(frame) {
            Some(ClientFrame::Send { client_seq, ephemeral, to, envelope }) => {
                let reply = self.handle_send(client_seq, ephemeral, to, envelope);
                self.send(reply.encode()).await
            }
            Some(ClientFrame::Ack { ids }) => {
                if self.state.db.ack(self.user.id, &ids).is_err() {
                    return Err(Closed);
                }
                Ok(())
            }
            None => self.send(ServerFrame::Error { client_seq: 0, code: ErrorCode::Malformed as u8 }.encode()).await,
        }
    }

    fn handle_send(&self, client_seq: u64, ephemeral: bool, to: &str, envelope: &[u8]) -> ServerFrame<'static> {
        let error = |code: ErrorCode| ServerFrame::Error { client_seq, code: code as u8 };
        if self.state.limits.ws_send.check(self.user.id).is_err() {
            return error(ErrorCode::RateLimited);
        }
        if envelope.len() > MAX_ENVELOPE_LEN {
            return error(ErrorCode::TooLarge);
        }
        if Envelope::decode(envelope).is_err() {
            return error(ErrorCode::Malformed);
        }
        let Ok(Some(recipient)) = self.state.db.user_id(to) else {
            return error(ErrorCode::UnknownRecipient);
        };
        let now = now_ms();

        if ephemeral {
            let frame = ServerFrame::Message { server_id: 0, sent_at_ms: now, from: &self.user.username, envelope };
            self.state.hub.send_ephemeral(recipient, frame.encode());
            return ServerFrame::Sent { client_seq, server_id: 0, sent_at_ms: now };
        }
        match self.state.db.enqueue(recipient, &self.user.username, envelope, now) {
            Ok(Some(server_id)) => {
                crate::notify(&self.state, recipient);
                ServerFrame::Sent { client_seq, server_id, sent_at_ms: now }
            }
            Ok(None) => error(ErrorCode::QueueFull),
            Err(e) => {
                tracing::error!("enqueue failed: {e}");
                error(ErrorCode::QueueFull)
            }
        }
    }

    /// Delivers every queued message newer than the cursor, oldest first.
    async fn flush_queue(&mut self) -> Result<(), Closed> {
        loop {
            let batch = self.state.db.pending(self.user.id, self.cursor, BATCH).map_err(|_| Closed)?;
            for m in &batch {
                let frame = ServerFrame::Message {
                    server_id: m.id,
                    sent_at_ms: m.created_at,
                    from: &m.sender,
                    envelope: &m.envelope,
                };
                self.send(frame.encode()).await?;
                self.cursor = m.id;
            }
            if (batch.len() as u32) < BATCH {
                return Ok(());
            }
        }
    }

    async fn send(&mut self, frame: Vec<u8>) -> Result<(), Closed> {
        self.socket.send(Message::Binary(frame.into())).await.map_err(|_| Closed)
    }
}
