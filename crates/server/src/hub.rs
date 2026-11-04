//! Tracks which users are online (one connection per user) and nudges their connection task.

use std::collections::HashMap;
use std::sync::Mutex;
use std::sync::atomic::{AtomicU64, Ordering};

use tokio::sync::mpsc;

const CHANNEL_CAPACITY: usize = 64;

pub(crate) enum Event {
    /// New messages are queued in the database: read and deliver them.
    Wake,
    /// An already-encoded frame that is delivered live and never stored (e.g. typing indicators).
    Ephemeral(Vec<u8>),
}

#[derive(Default)]
pub(crate) struct Hub {
    online: Mutex<HashMap<i64, (u64, mpsc::Sender<Event>)>>,
    next_connection_id: AtomicU64,
}

impl Hub {
    /// Registers a connection. A previous connection for the same user is dropped,
    /// which closes its event channel and makes that task disconnect.
    pub fn register(&self, user_id: i64) -> (u64, mpsc::Receiver<Event>) {
        let id = self.next_connection_id.fetch_add(1, Ordering::Relaxed);
        let (tx, rx) = mpsc::channel(CHANNEL_CAPACITY);
        self.online.lock().unwrap().insert(user_id, (id, tx));
        (id, rx)
    }

    pub fn unregister(&self, user_id: i64, connection_id: u64) {
        let mut online = self.online.lock().unwrap();
        if online.get(&user_id).is_some_and(|(id, _)| *id == connection_id) {
            online.remove(&user_id);
        }
    }

    /// Returns false if the user has no live connection (so they need a push).
    pub fn wake(&self, user_id: i64) -> bool {
        let mut online = self.online.lock().unwrap();
        let Some((_, tx)) = online.get(&user_id) else { return false };
        if tx.try_send(Event::Wake).is_err() {
            // Slow or dead consumer: disconnect it. It resyncs from the queue on reconnect.
            online.remove(&user_id);
            return false;
        }
        true
    }

    /// Best effort: dropped if the user is offline or their connection is backed up.
    pub fn send_ephemeral(&self, user_id: i64, frame: Vec<u8>) {
        if let Some((_, tx)) = self.online.lock().unwrap().get(&user_id) {
            let _ = tx.try_send(Event::Ephemeral(frame));
        }
    }
}
