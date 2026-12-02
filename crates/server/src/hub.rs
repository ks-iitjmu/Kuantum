//! Tracks which users are connected (one connection per user) and nudges their connection task.
//! Also holds the in-memory half of presence: whether each user's app is in the foreground.

use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Mutex, MutexGuard};

use tokio::sync::mpsc;

const CHANNEL_CAPACITY: usize = 64;

pub(crate) enum Event {
    /// New messages are queued in the database: read and deliver them.
    Wake,
    /// An already-encoded frame that is delivered live and never stored (e.g. typing indicators).
    Ephemeral(Vec<u8>),
}

#[derive(Default)]
struct State {
    connections: HashMap<i64, (u64, mpsc::Sender<Event>)>,
    /// Users whose app reported being in the foreground. Online = connected and active.
    active: HashSet<i64>,
}

#[derive(Default)]
pub(crate) struct Hub {
    state: Mutex<State>,
    next_connection_id: AtomicU64,
}

impl Hub {
    fn state(&self) -> MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    /// Registers a connection. A previous connection for the same user is dropped,
    /// which closes its event channel and makes that task disconnect.
    pub fn register(&self, user_id: i64) -> (u64, mpsc::Receiver<Event>) {
        let id = self.next_connection_id.fetch_add(1, Ordering::Relaxed);
        let (tx, rx) = mpsc::channel(CHANNEL_CAPACITY);
        self.state().connections.insert(user_id, (id, tx));
        (id, rx)
    }

    /// Returns true if the user was online and no longer is (their last connection closed while
    /// the app was active), so the caller records "last seen".
    pub fn unregister(&self, user_id: i64, connection_id: u64) -> bool {
        let mut state = self.state();
        if state.connections.get(&user_id).is_some_and(|(id, _)| *id == connection_id) {
            state.connections.remove(&user_id);
        }
        !state.connections.contains_key(&user_id) && state.active.remove(&user_id)
    }

    /// Returns false if the user has no live connection (so they need a push).
    pub fn wake(&self, user_id: i64) -> bool {
        let mut state = self.state();
        let Some((_, tx)) = state.connections.get(&user_id) else { return false };
        if tx.try_send(Event::Wake).is_err() {
            // Slow or dead consumer: disconnect it. It resyncs from the queue on reconnect.
            state.connections.remove(&user_id);
            return false;
        }
        true
    }

    /// Best effort: dropped if the user is offline or their connection is backed up.
    pub fn send_ephemeral(&self, user_id: i64, frame: Vec<u8>) {
        if let Some((_, tx)) = self.state().connections.get(&user_id) {
            let _ = tx.try_send(Event::Ephemeral(frame));
        }
    }

    /// Records whether the app is in the foreground. Returns true if this took the user from
    /// active to inactive, so the caller records "last seen".
    pub fn set_active(&self, user_id: i64, active: bool) -> bool {
        let mut state = self.state();
        if active {
            state.active.insert(user_id);
            false
        } else {
            state.active.remove(&user_id)
        }
    }

    pub fn is_online(&self, user_id: i64) -> bool {
        let state = self.state();
        state.connections.contains_key(&user_id) && state.active.contains(&user_id)
    }

    /// Account deleted: forget everything about the user.
    pub fn forget(&self, user_id: i64) {
        let mut state = self.state();
        state.connections.remove(&user_id);
        state.active.remove(&user_id);
    }
}
