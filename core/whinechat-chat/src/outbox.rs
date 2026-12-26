use rusqlite::{params, Connection};
use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use thiserror::Error;

#[derive(Debug, Error)]
pub enum OutboxError {
    #[error("sqlite error: {0}")]
    Db(#[from] rusqlite::Error),
    #[error("not found")]
    NotFound,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum DeliveryState {
    Queued,
    HandedToNetwork,
    StoredInMailbox,
    Delivered,
    Read,
    Failed,
}

impl DeliveryState {
    pub fn as_str(self) -> &'static str {
        match self {
            DeliveryState::Queued => "Queued",
            DeliveryState::HandedToNetwork => "HandedToNetwork",
            DeliveryState::StoredInMailbox => "StoredInMailbox",
            DeliveryState::Delivered => "Delivered",
            DeliveryState::Read => "Read",
            DeliveryState::Failed => "Failed",
        }
    }

    pub fn from_db(s: &str) -> Self {
        match s {
            "HandedToNetwork" => DeliveryState::HandedToNetwork,
            "StoredInMailbox" => DeliveryState::StoredInMailbox,
            "Delivered" => DeliveryState::Delivered,
            "Read" => DeliveryState::Read,
            "Failed" => DeliveryState::Failed,
            _ => DeliveryState::Queued,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct OutboxEntry {
    pub message_id: [u8; 32],
    pub conversation_id: String,
    pub sequence_number: u64,
    pub mailbox_topic: [u8; 32],
    pub sealed_payload: Vec<u8>,
    pub state: DeliveryState,
    pub attempts: u32,
    pub next_retry_epoch_sec: u64,
    pub expires_epoch_sec: u64,
    pub mailbox_copies: u32,
    pub created_epoch_sec: u64,
}

/// Persistent SQLite WAL outbox ensuring messages survive restarts and reboots
/// before any network attempt occurs.
pub struct PersistentOutbox {
    conn: Connection,
    dedup_cache: HashSet<[u8; 32]>,
}

impl PersistentOutbox {
    pub fn open_in_memory() -> Result<Self, OutboxError> {
        let conn = Connection::open_in_memory()?;
        Self::init(conn)
    }

    pub fn open_path(path: &str) -> Result<Self, OutboxError> {
        let conn = Connection::open(path)?;
        conn.pragma_update(None, "journal_mode", "WAL")?;
        conn.pragma_update(None, "synchronous", "NORMAL")?;
        Self::init(conn)
    }

    fn init(conn: Connection) -> Result<Self, OutboxError> {
        conn.execute_batch(
            "CREATE TABLE IF NOT EXISTS outbox (
                message_id BLOB PRIMARY KEY,
                conversation_id TEXT NOT NULL,
                sequence_number INTEGER NOT NULL,
                mailbox_topic BLOB NOT NULL,
                sealed_payload BLOB NOT NULL,
                state TEXT NOT NULL,
                attempts INTEGER NOT NULL,
                next_retry_epoch_sec INTEGER NOT NULL,
                expires_epoch_sec INTEGER NOT NULL,
                mailbox_copies INTEGER NOT NULL,
                created_epoch_sec INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS seen_incoming (
                message_id BLOB PRIMARY KEY,
                received_epoch_sec INTEGER NOT NULL
            );",
        )?;
        Ok(Self {
            conn,
            dedup_cache: HashSet::new(),
        })
    }

    pub fn enqueue(&self, entry: &OutboxEntry) -> Result<(), OutboxError> {
        self.conn.execute(
            "INSERT OR IGNORE INTO outbox
            (message_id, conversation_id, sequence_number, mailbox_topic, sealed_payload,
             state, attempts, next_retry_epoch_sec, expires_epoch_sec, mailbox_copies, created_epoch_sec)
            VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)",
            params![
                &entry.message_id[..],
                entry.conversation_id,
                entry.sequence_number as i64,
                &entry.mailbox_topic[..],
                entry.sealed_payload,
                entry.state.as_str(),
                entry.attempts as i64,
                entry.next_retry_epoch_sec as i64,
                entry.expires_epoch_sec as i64,
                entry.mailbox_copies as i64,
                entry.created_epoch_sec as i64,
            ],
        )?;
        Ok(())
    }

    pub fn due_entries(&self, now_sec: u64, limit: usize) -> Result<Vec<OutboxEntry>, OutboxError> {
        let mut stmt = self.conn.prepare(
            "SELECT message_id, conversation_id, sequence_number, mailbox_topic, sealed_payload,
                    state, attempts, next_retry_epoch_sec, expires_epoch_sec, mailbox_copies, created_epoch_sec
             FROM outbox
             WHERE state IN ('Queued', 'HandedToNetwork', 'StoredInMailbox', 'Failed')
               AND next_retry_epoch_sec <= ?1
               AND expires_epoch_sec > ?1
             ORDER BY created_epoch_sec ASC
             LIMIT ?2",
        )?;
        let rows = stmt.query_map(params![now_sec as i64, limit as i64], |r| {
            let id_vec: Vec<u8> = r.get(0)?;
            let topic_vec: Vec<u8> = r.get(3)?;
            let mut message_id = [0u8; 32];
            let mut mailbox_topic = [0u8; 32];
            message_id.copy_from_slice(&id_vec[..32]);
            mailbox_topic.copy_from_slice(&topic_vec[..32]);
            let st: String = r.get(5)?;
            Ok(OutboxEntry {
                message_id,
                conversation_id: r.get(1)?,
                sequence_number: r.get::<_, i64>(2)? as u64,
                mailbox_topic,
                sealed_payload: r.get(4)?,
                state: DeliveryState::from_db(&st),
                attempts: r.get::<_, i64>(6)? as u32,
                next_retry_epoch_sec: r.get::<_, i64>(7)? as u64,
                expires_epoch_sec: r.get::<_, i64>(8)? as u64,
                mailbox_copies: r.get::<_, i64>(9)? as u32,
                created_epoch_sec: r.get::<_, i64>(10)? as u64,
            })
        })?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row?);
        }
        Ok(out)
    }

    pub fn update_state(
        &self,
        message_id: &[u8; 32],
        state: DeliveryState,
        mailbox_copies: u32,
        attempts: u32,
        next_retry_epoch_sec: u64,
    ) -> Result<(), OutboxError> {
        self.conn.execute(
            "UPDATE outbox
             SET state = ?1, mailbox_copies = ?2, attempts = ?3, next_retry_epoch_sec = ?4
             WHERE message_id = ?5",
            params![
                state.as_str(),
                mailbox_copies as i64,
                attempts as i64,
                next_retry_epoch_sec as i64,
                &message_id[..]
            ],
        )?;
        Ok(())
    }

    /// Marks an incoming message ID as seen for idempotent deduplication.
    pub fn record_incoming_once(&mut self, message_id: [u8; 32], now_sec: u64) -> Result<bool, OutboxError> {
        if self.dedup_cache.contains(&message_id) {
            return Ok(false);
        }
        let inserted = self.conn.execute(
            "INSERT OR IGNORE INTO seen_incoming (message_id, received_epoch_sec) VALUES (?1, ?2)",
            params![&message_id[..], now_sec as i64],
        )?;
        self.dedup_cache.insert(message_id);
        Ok(inserted > 0)
    }

    pub fn get_state(&self, message_id: &[u8; 32]) -> Result<DeliveryState, OutboxError> {
        let s: String = self
            .conn
            .query_row(
                "SELECT state FROM outbox WHERE message_id = ?1",
                params![&message_id[..]],
                |r| r.get(0),
            )
            .map_err(|_| OutboxError::NotFound)?;
        Ok(DeliveryState::from_db(&s))
    }

    /// Computes exponential backoff with deterministic floor + bounded jitter.
    pub fn next_backoff_sec(attempts: u32, jitter_seed: u64) -> u64 {
        let base = 5u64.saturating_mul(2u64.saturating_pow(attempts.min(10))).min(3600);
        let jitter = jitter_seed % ((base / 4).max(1));
        base + jitter
    }
}
