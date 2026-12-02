//! Embedded SQLite in WAL mode. Queries take microseconds, so a single connection behind a
//! mutex is both the simplest and the fastest option for a single-server deployment.

use std::path::Path;
use std::sync::{Mutex, MutexGuard};

use kuantum_protocol::{KemPreKeyPublic, OneTimePreKeyPublic, PreKeyBundle, PreKeyUpload, SignedPreKeyPublic};
use rusqlite::{Connection, OptionalExtension as _, params};

pub type DbResult<T> = rusqlite::Result<T>;

/// Per-user cap on stored one-time keys of each kind (bounds storage per account).
pub const MAX_ONE_TIME_KEYS: u32 = 1000;
/// Per-user cap on queued messages.
pub const MAX_QUEUED_MESSAGES: u32 = 10_000;

const SCHEMA: &str = "
CREATE TABLE IF NOT EXISTS users (
    id          INTEGER PRIMARY KEY,
    username    TEXT    NOT NULL UNIQUE,
    token_hash  BLOB    NOT NULL,
    created_at  INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS identity_keys (
    user_id       INTEGER PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    identity_key  BLOB    NOT NULL,
    spk_id        INTEGER NOT NULL,
    spk_public    BLOB    NOT NULL,
    spk_signature BLOB    NOT NULL,
    lr_id         INTEGER NOT NULL,
    lr_public     BLOB    NOT NULL,
    lr_signature  BLOB    NOT NULL
);
CREATE TABLE IF NOT EXISTS one_time_keys (
    user_id    INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    key_id     INTEGER NOT NULL,
    public_key BLOB    NOT NULL,
    PRIMARY KEY (user_id, key_id)
) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS kem_one_time_keys (
    user_id    INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    key_id     INTEGER NOT NULL,
    public_key BLOB    NOT NULL,
    signature  BLOB    NOT NULL,
    PRIMARY KEY (user_id, key_id)
) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS messages (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    recipient_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    sender       TEXT    NOT NULL,
    created_at   INTEGER NOT NULL,
    envelope     BLOB    NOT NULL
);
CREATE INDEX IF NOT EXISTS messages_by_recipient ON messages (recipient_id, id);
CREATE INDEX IF NOT EXISTS messages_by_age ON messages (created_at);
-- Encrypted attachment blobs live on disk; this tracks them for quotas and expiry.
-- No foreign key: recipients may still need a blob after the uploader deletes their account.
CREATE TABLE IF NOT EXISTS attachments (
    id          TEXT    PRIMARY KEY,
    uploader_id INTEGER NOT NULL,
    size        INTEGER NOT NULL,
    created_at  INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS attachments_by_uploader ON attachments (uploader_id);
CREATE INDEX IF NOT EXISTS attachments_by_age ON attachments (created_at);
";

pub struct StoredMessage {
    pub id: i64,
    pub sender: String,
    pub created_at: i64,
    pub envelope: Vec<u8>,
}

pub struct AccessInfo {
    pub user_id: i64,
    pub access_key_hash: Option<[u8; 32]>,
    pub presence_visible: bool,
    pub last_seen_ms: Option<i64>,
}

#[derive(Debug, PartialEq, Eq)]
pub enum AddKeysOutcome {
    Added,
    NoKeysRegistered,
    IdentityMismatch,
    TooManyKeys,
}

pub struct Db(Mutex<Connection>);

impl Db {
    /// `path` may be ":memory:" for tests.
    pub fn open(path: impl AsRef<Path>) -> DbResult<Self> {
        let conn = Connection::open(path)?;
        conn.pragma_update(None, "journal_mode", "WAL")?;
        conn.pragma_update(None, "synchronous", "NORMAL")?; // durable across app crashes, fast commits
        conn.pragma_update(None, "foreign_keys", "ON")?;
        conn.pragma_update(None, "busy_timeout", 5000)?;
        conn.execute_batch(SCHEMA)?;
        migrate(&conn)?;
        Ok(Self(Mutex::new(conn)))
    }

    fn conn(&self) -> MutexGuard<'_, Connection> {
        self.0.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    // ---- Users ----

    /// Returns `None` if the username is taken.
    pub fn create_user(&self, username: &str, token_hash: &[u8; 32], now: i64) -> DbResult<Option<i64>> {
        let conn = self.conn();
        let inserted = conn.execute(
            "INSERT INTO users (username, token_hash, created_at) VALUES (?1, ?2, ?3) ON CONFLICT DO NOTHING",
            params![username, &token_hash[..], now],
        )?;
        Ok((inserted == 1).then(|| conn.last_insert_rowid()))
    }

    /// (user id, token hash)
    pub fn credentials(&self, username: &str) -> DbResult<Option<(i64, [u8; 32])>> {
        self.conn()
            .prepare_cached("SELECT id, token_hash FROM users WHERE username = ?1")?
            .query_row([username], |r| Ok((r.get(0)?, r.get(1)?)))
            .optional()
    }

    pub fn user_id(&self, username: &str) -> DbResult<Option<i64>> {
        self.conn()
            .prepare_cached("SELECT id FROM users WHERE username = ?1")?
            .query_row([username], |r| r.get(0))
            .optional()
    }

    pub fn delete_user(&self, user_id: i64) -> DbResult<()> {
        self.conn().execute("DELETE FROM users WHERE id = ?1", [user_id])?;
        Ok(())
    }

    // ---- Access keys and presence ----

    pub fn set_access_key_hash(&self, user_id: i64, hash: &[u8; 32]) -> DbResult<()> {
        self.conn().execute("UPDATE users SET access_key_hash = ?1 WHERE id = ?2", params![&hash[..], user_id])?;
        Ok(())
    }

    /// For unauthenticated requests addressed to `username`; `None` if there is no such user.
    pub fn access_info(&self, username: &str) -> DbResult<Option<AccessInfo>> {
        self.conn()
            .prepare_cached(
                "SELECT id, access_key_hash, presence_visible, last_seen_ms FROM users WHERE username = ?1",
            )?
            .query_row([username], |r| {
                Ok(AccessInfo {
                    user_id: r.get(0)?,
                    access_key_hash: r.get(1)?,
                    presence_visible: r.get(2)?,
                    last_seen_ms: r.get(3)?,
                })
            })
            .optional()
    }

    pub fn set_last_seen(&self, user_id: i64, now: i64) -> DbResult<()> {
        self.conn().execute("UPDATE users SET last_seen_ms = ?1 WHERE id = ?2", params![now, user_id])?;
        Ok(())
    }

    pub fn set_presence_visible(&self, user_id: i64, visible: bool) -> DbResult<()> {
        self.conn().execute("UPDATE users SET presence_visible = ?1 WHERE id = ?2", params![visible, user_id])?;
        Ok(())
    }

    // ---- Push tokens (FCM) ----

    pub fn set_push_token(&self, user_id: i64, token: Option<&str>) -> DbResult<()> {
        self.conn().execute("UPDATE users SET push_token = ?1 WHERE id = ?2", params![token, user_id])?;
        Ok(())
    }

    pub fn push_token(&self, user_id: i64) -> DbResult<Option<String>> {
        self.conn()
            .prepare_cached("SELECT push_token FROM users WHERE id = ?1")?
            .query_row([user_id], |r| r.get(0))
            .optional()
            .map(Option::flatten)
    }

    /// Forgets a token FCM rejected, unless the app has already replaced it.
    pub fn clear_push_token(&self, user_id: i64, token: &str) -> DbResult<()> {
        self.conn()
            .execute("UPDATE users SET push_token = NULL WHERE id = ?1 AND push_token = ?2", params![user_id, token])?;
        Ok(())
    }

    // ---- Prekeys ----

    /// Registration or reinstall: replaces every key the user had.
    pub fn replace_keys(&self, user_id: i64, upload: &PreKeyUpload) -> DbResult<()> {
        let mut conn = self.conn();
        let tx = conn.transaction()?;
        tx.execute("DELETE FROM one_time_keys WHERE user_id = ?1", [user_id])?;
        tx.execute("DELETE FROM kem_one_time_keys WHERE user_id = ?1", [user_id])?;
        upsert_identity(&tx, user_id, upload)?;
        insert_one_time_keys(&tx, user_id, upload)?;
        tx.commit()
    }

    /// Top-up: adds new one-time keys and updates the signed / last-resort prekeys.
    pub fn add_keys(&self, user_id: i64, upload: &PreKeyUpload) -> DbResult<AddKeysOutcome> {
        let mut conn = self.conn();
        let tx = conn.transaction()?;
        let stored: Option<[u8; 32]> = tx
            .query_row("SELECT identity_key FROM identity_keys WHERE user_id = ?1", [user_id], |r| r.get(0))
            .optional()?;
        match stored {
            None => return Ok(AddKeysOutcome::NoKeysRegistered),
            Some(ik) if ik != upload.identity_key => return Ok(AddKeysOutcome::IdentityMismatch),
            Some(_) => {}
        }
        let (otk, kem) = counts(&tx, user_id)?;
        if otk + upload.one_time_pre_keys.len() as u32 > MAX_ONE_TIME_KEYS
            || kem + upload.one_time_kem_pre_keys.len() as u32 > MAX_ONE_TIME_KEYS
        {
            return Ok(AddKeysOutcome::TooManyKeys);
        }
        upsert_identity(&tx, user_id, upload)?;
        insert_one_time_keys(&tx, user_id, upload)?;
        tx.commit()?;
        Ok(AddKeysOutcome::Added)
    }

    /// (one-time X25519 keys, one-time KEM keys) still on the server.
    pub fn key_counts(&self, user_id: i64) -> DbResult<(u32, u32)> {
        counts(&self.conn(), user_id)
    }

    /// Builds a bundle and atomically removes the one-time keys it contains,
    /// so each one-time key is handed out at most once.
    pub fn take_bundle(&self, user_id: i64) -> DbResult<Option<PreKeyBundle>> {
        let mut conn = self.conn();
        let tx = conn.transaction()?;
        let Some((identity_key, signed_pre_key, last_resort)) = tx
            .query_row(
                "SELECT identity_key, spk_id, spk_public, spk_signature, lr_id, lr_public, lr_signature
                 FROM identity_keys WHERE user_id = ?1",
                [user_id],
                |r| {
                    Ok((
                        r.get::<_, [u8; 32]>(0)?,
                        SignedPreKeyPublic { id: r.get(1)?, public_key: r.get(2)?, signature: r.get(3)? },
                        KemPreKeyPublic { id: r.get(4)?, public_key: r.get(5)?, signature: r.get(6)? },
                    ))
                },
            )
            .optional()?
        else {
            return Ok(None);
        };

        let one_time_pre_key = tx
            .query_row(
                "DELETE FROM one_time_keys
                 WHERE user_id = ?1 AND key_id = (SELECT MIN(key_id) FROM one_time_keys WHERE user_id = ?1)
                 RETURNING key_id, public_key",
                [user_id],
                |r| Ok(OneTimePreKeyPublic { id: r.get(0)?, public_key: r.get(1)? }),
            )
            .optional()?;
        let kem_pre_key = tx
            .query_row(
                "DELETE FROM kem_one_time_keys
                 WHERE user_id = ?1 AND key_id = (SELECT MIN(key_id) FROM kem_one_time_keys WHERE user_id = ?1)
                 RETURNING key_id, public_key, signature",
                [user_id],
                |r| Ok(KemPreKeyPublic { id: r.get(0)?, public_key: r.get(1)?, signature: r.get(2)? }),
            )
            .optional()?
            .unwrap_or(last_resort);
        tx.commit()?;

        Ok(Some(PreKeyBundle { identity_key, signed_pre_key, kem_pre_key, one_time_pre_key }))
    }

    // ---- Message queue ----

    /// Returns `None` if the recipient's queue is full.
    pub fn enqueue(&self, recipient_id: i64, sender: &str, envelope: &[u8], now: i64) -> DbResult<Option<i64>> {
        let conn = self.conn();
        let queued: u32 = conn
            .prepare_cached("SELECT COUNT(*) FROM messages WHERE recipient_id = ?1")?
            .query_row([recipient_id], |r| r.get(0))?;
        if queued >= MAX_QUEUED_MESSAGES {
            return Ok(None);
        }
        conn.prepare_cached(
            "INSERT INTO messages (recipient_id, sender, created_at, envelope) VALUES (?1, ?2, ?3, ?4)",
        )?
        .execute(params![recipient_id, sender, now, envelope])?;
        Ok(Some(conn.last_insert_rowid()))
    }

    /// Queued messages with id > `after`, oldest first.
    pub fn pending(&self, recipient_id: i64, after: i64, limit: u32) -> DbResult<Vec<StoredMessage>> {
        let conn = self.conn();
        let mut stmt = conn.prepare_cached(
            "SELECT id, sender, created_at, envelope FROM messages
             WHERE recipient_id = ?1 AND id > ?2 ORDER BY id LIMIT ?3",
        )?;
        stmt.query_map(params![recipient_id, after, limit], |r| {
            Ok(StoredMessage { id: r.get(0)?, sender: r.get(1)?, created_at: r.get(2)?, envelope: r.get(3)? })
        })?
        .collect()
    }

    /// The client has stored these messages; delete them.
    pub fn ack(&self, recipient_id: i64, ids: &[i64]) -> DbResult<()> {
        let mut conn = self.conn();
        let tx = conn.transaction()?;
        {
            let mut stmt = tx.prepare_cached("DELETE FROM messages WHERE id = ?1 AND recipient_id = ?2")?;
            for id in ids {
                stmt.execute(params![id, recipient_id])?;
            }
        }
        tx.commit()
    }

    // ---- Attachments ----

    pub fn insert_attachment(&self, id: &str, uploader_id: i64, size: i64, now: i64) -> DbResult<()> {
        self.conn().execute(
            "INSERT INTO attachments (id, uploader_id, size, created_at) VALUES (?1, ?2, ?3, ?4)",
            params![id, uploader_id, size, now],
        )?;
        Ok(())
    }

    /// Total bytes this user currently has stored.
    pub fn attachment_bytes(&self, uploader_id: i64) -> DbResult<i64> {
        self.conn().query_row(
            "SELECT COALESCE(SUM(size), 0) FROM attachments WHERE uploader_id = ?1",
            [uploader_id],
            |r| r.get(0),
        )
    }

    /// Removes and returns the ids of attachments created before `cutoff`.
    pub fn take_expired_attachments(&self, cutoff: i64) -> DbResult<Vec<String>> {
        self.conn()
            .prepare("DELETE FROM attachments WHERE created_at < ?1 RETURNING id")?
            .query_map([cutoff], |r| r.get(0))?
            .collect()
    }

    pub fn purge_messages_older_than(&self, cutoff: i64) -> DbResult<usize> {
        self.conn().execute("DELETE FROM messages WHERE created_at < ?1", [cutoff])
    }
}

/// Columns added after the first release.
/// Databases from earlier releases are upgraded in place.
fn migrate(conn: &Connection) -> DbResult<()> {
    const USER_COLUMNS: &[(&str, &str)] = &[
        ("push_token", "TEXT"),
        // SHA-256 of the 16-byte access key shared with contacts (sealed sender, presence).
        ("access_key_hash", "BLOB"),
        ("last_seen_ms", "INTEGER"),
        ("presence_visible", "INTEGER NOT NULL DEFAULT 1"),
    ];
    for (name, definition) in USER_COLUMNS {
        let exists: bool =
            conn.query_row("SELECT COUNT(*) > 0 FROM pragma_table_info('users') WHERE name = ?1", [name], |r| {
                r.get(0)
            })?;
        if !exists {
            conn.execute(&format!("ALTER TABLE users ADD COLUMN {name} {definition}"), [])?;
        }
    }
    Ok(())
}

fn counts(conn: &Connection, user_id: i64) -> DbResult<(u32, u32)> {
    let otk = conn.query_row("SELECT COUNT(*) FROM one_time_keys WHERE user_id = ?1", [user_id], |r| r.get(0))?;
    let kem = conn.query_row("SELECT COUNT(*) FROM kem_one_time_keys WHERE user_id = ?1", [user_id], |r| r.get(0))?;
    Ok((otk, kem))
}

fn upsert_identity(conn: &Connection, user_id: i64, u: &PreKeyUpload) -> DbResult<()> {
    conn.execute(
        "INSERT INTO identity_keys
             (user_id, identity_key, spk_id, spk_public, spk_signature, lr_id, lr_public, lr_signature)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
         ON CONFLICT (user_id) DO UPDATE SET
             identity_key = excluded.identity_key,
             spk_id = excluded.spk_id, spk_public = excluded.spk_public, spk_signature = excluded.spk_signature,
             lr_id = excluded.lr_id, lr_public = excluded.lr_public, lr_signature = excluded.lr_signature",
        params![
            user_id,
            &u.identity_key[..],
            u.signed_pre_key.id,
            &u.signed_pre_key.public_key[..],
            &u.signed_pre_key.signature[..],
            u.last_resort_kem_pre_key.id,
            &u.last_resort_kem_pre_key.public_key,
            &u.last_resort_kem_pre_key.signature[..],
        ],
    )?;
    Ok(())
}

fn insert_one_time_keys(conn: &Connection, user_id: i64, u: &PreKeyUpload) -> DbResult<()> {
    let mut stmt =
        conn.prepare_cached("INSERT OR IGNORE INTO one_time_keys (user_id, key_id, public_key) VALUES (?1, ?2, ?3)")?;
    for k in &u.one_time_pre_keys {
        stmt.execute(params![user_id, k.id, &k.public_key[..]])?;
    }
    let mut stmt = conn.prepare_cached(
        "INSERT OR IGNORE INTO kem_one_time_keys (user_id, key_id, public_key, signature) VALUES (?1, ?2, ?3, ?4)",
    )?;
    for k in &u.one_time_kem_pre_keys {
        stmt.execute(params![user_id, k.id, &k.public_key, &k.signature[..]])?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn first_release_database_is_upgraded_in_place() {
        let path = std::env::temp_dir().join(format!("kuantum-migrate-{}.db", std::process::id()));
        let _ = std::fs::remove_file(&path);
        {
            let conn = Connection::open(&path).unwrap();
            conn.execute_batch(
                "CREATE TABLE users (id INTEGER PRIMARY KEY, username TEXT NOT NULL UNIQUE,
                                     token_hash BLOB NOT NULL, created_at INTEGER NOT NULL);
                 INSERT INTO users (username, token_hash, created_at) VALUES ('old', x'00', 1);",
            )
            .unwrap();
        }
        {
            let db = Db::open(&path).unwrap();
            let info = db.access_info("old").unwrap().unwrap();
            assert!(info.access_key_hash.is_none() && info.presence_visible && info.last_seen_ms.is_none());
            assert_eq!(db.push_token(info.user_id).unwrap(), None);
            db.set_access_key_hash(info.user_id, &[1; 32]).unwrap();
            db.set_last_seen(info.user_id, 42).unwrap();
            db.set_presence_visible(info.user_id, false).unwrap();
        }
        // Reopening is a no-op and keeps the data.
        let info = Db::open(&path).unwrap().access_info("old").unwrap().unwrap();
        assert_eq!((info.access_key_hash, info.presence_visible, info.last_seen_ms), (Some([1; 32]), false, Some(42)));
        let _ = std::fs::remove_file(&path);
    }
}
