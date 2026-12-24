//! Local sync state types and [`Store`] trait (`docs/sync.md#client-local-state`).

use std::collections::{BTreeMap, BTreeSet};

use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::{
    Result,
    api::{Member, Permission},
    envelope::AttachmentKind,
    keys::MemoKey,
    payload::{MemoPayload, VaultPayload},
};

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct SyncMeta {
    pub cursor: u64,
    pub epoch: Option<String>,
    /// Full resync in progress; restarts from cursor 0 if interrupted.
    pub resetting: bool,
    /// Resync triggered by an epoch change (server restored from backup).
    pub server_restored: bool,
    /// Memos that got an [`AccessRecord::lost_key`].
    #[serde(default)]
    pub lost_keys: BTreeSet<Uuid>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct MemoRecord {
    pub id: Uuid,
    pub owner_id: Uuid,
    /// Version `base` came from (0 if unsynced).
    pub server_version: u64,
    pub key_version: u32,
    pub base: Option<MemoPayload>,
    pub local: Option<MemoPayload>,
    pub highest_seen_version: u64,
    pub pending_delete: bool,
    pub conflict: Option<Conflict>,
    pub undecoded: Option<Undecoded>,
    pub push_error: Option<PushError>,
    /// Unacknowledged `memo.put` payloads used to detect our own write if a response was lost.
    pub in_flight: Option<InFlight>,
    pub created_at: i64,
    pub updated_at: i64,
    pub updated_by: Option<Uuid>,
}

impl MemoRecord {
    pub fn is_dirty(&self) -> bool {
        self.local.is_some() || self.pending_delete
    }

    pub fn current(&self) -> Option<&MemoPayload> {
        self.local.as_ref().or(self.base.as_ref())
    }

    /// Records what the server has. An open conflict is always with that version.
    pub(crate) fn set_base(&mut self, version: u64, key_version: u32, payload: MemoPayload) {
        if self.conflict.is_some() {
            let theirs = payload.clone();
            let conflict = Conflict { theirs, theirs_version: version, theirs_key_version: key_version };
            self.conflict = self.local.is_some().then_some(conflict);
        }
        self.base = Some(payload);
        self.server_version = version;
        self.key_version = key_version;
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Conflict {
    pub theirs: MemoPayload,
    pub theirs_version: u64,
    pub theirs_key_version: u32,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Undecoded {
    pub version: u64,
    pub key_version: u32,
    #[serde(with = "crate::encoding::b64")]
    pub ciphertext: Vec<u8>,
    pub reason: UndecodedReason,
    /// Read-only view when `reason == NewerFormat` and compatible fields still parse.
    pub view: Option<MemoPayload>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum UndecodedReason {
    MissingKey,
    Undecryptable,
    NewerFormat,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum PushError {
    Forbidden,
    Invalid,
    QuotaExceeded,
    /// See [`AccessRecord::outdated`]. Views derive it; it is never stored.
    OlderKey,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct InFlight {
    pub version: u64,
    pub payloads: Vec<MemoPayload>,
}

impl InFlight {
    const MAX_PAYLOADS: usize = 8;

    pub(crate) fn record(previous: Option<InFlight>, version: u64, payload: MemoPayload) -> InFlight {
        let mut payloads = previous.filter(|p| p.version == version).map(|p| p.payloads).unwrap_or_default();
        if !payloads.contains(&payload) {
            payloads.push(payload);
        }
        if payloads.len() > Self::MAX_PAYLOADS {
            payloads.remove(0);
        }
        InFlight { version, payloads }
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct AccessRecord {
    pub memo_id: Uuid,
    pub owner_id: Uuid,
    pub permission: Permission,
    pub members: Vec<Member>,
    pub keys: BTreeMap<u32, MemoKey>,
    /// The newest key and its version, if the server went back to older ones (`docs/sync.md#reset`).
    /// Set until the owner rotates the key again.
    #[serde(default)]
    pub lost_key: Option<(u32, MemoKey)>,
}

impl AccessRecord {
    /// The newest key this device has seen, and its version.
    pub(crate) fn newest_key(&self) -> Option<(u32, &MemoKey)> {
        let lost = self.lost_key.as_ref().map(|(version, key)| (*version, key));
        lost.or_else(|| self.keys.last_key_value().map(|(version, key)| (*version, key)))
    }

    /// Whether the key of `key_version` was replaced: someone removed since may know it, so nothing
    /// new is sealed with it.
    pub(crate) fn outdated(&self, key_version: u32) -> bool {
        self.newest_key().map(|(_, key)| key) != self.keys.get(&key_version)
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct StateRecord {
    pub memo_id: Uuid,
    pub pinned: bool,
    pub archived: bool,
    pub dirty: bool,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct AttachmentRecord {
    pub id: Uuid,
    pub memo_id: Uuid,
    pub on_server: bool,
    pub uploaded: bool,
    pub thumb_uploaded: bool,
    pub upload_original: bool,
    pub upload_thumbnail: bool,
    pub pending_delete: bool,
}

impl AttachmentRecord {
    pub(crate) fn pending_upload(&self, kind: AttachmentKind) -> bool {
        match kind {
            AttachmentKind::Original => self.upload_original,
            AttachmentKind::Thumbnail => self.upload_thumbnail,
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct VaultRecord {
    pub server_version: u64,
    pub base: VaultPayload,
    pub local: Option<VaultPayload>,
    pub newer_format: bool,
}

impl VaultRecord {
    pub fn current(&self) -> &VaultPayload {
        self.local.as_ref().unwrap_or(&self.base)
    }
}

/// Which memos changed when (their memo, access or state records), for [`Views`](super::Views).
#[derive(Clone, Debug, Default)]
pub struct Changes {
    generation: u64,
    all: u64,
    memos: BTreeMap<Uuid, u64>,
}

impl Changes {
    pub fn touch(&mut self, memo_id: Uuid) {
        self.generation += 1;
        self.memos.insert(memo_id, self.generation);
    }

    /// Anything may have changed (a rollback).
    pub fn touch_all(&mut self) {
        self.generation += 1;
        self.all = self.generation;
        self.memos.clear();
    }

    pub fn generation(&self) -> u64 {
        self.generation
    }

    /// The memos changed after `generation`, or `None` if all may have.
    pub(crate) fn since(&self, generation: u64) -> Option<impl Iterator<Item = Uuid>> {
        (generation >= self.all).then(|| self.memos.iter().filter(move |(_, g)| **g > generation).map(|(id, _)| *id))
    }
}

/// Local store interface; reads inside a transaction must observe uncommitted writes.
pub trait Store {
    fn begin(&mut self) -> Result<()>;
    fn commit(&mut self) -> Result<()>;
    fn rollback(&mut self);

    fn changes(&self) -> &Changes;

    fn meta(&self) -> Result<SyncMeta>;
    fn set_meta(&mut self, meta: &SyncMeta) -> Result<()>;

    fn memo(&self, id: Uuid) -> Result<Option<MemoRecord>>;
    fn memo_ids(&self) -> Result<Vec<Uuid>>;
    fn put_memo(&mut self, memo: &MemoRecord) -> Result<()>;
    fn delete_memo(&mut self, id: Uuid) -> Result<()>;

    fn access(&self, memo_id: Uuid) -> Result<Option<AccessRecord>>;
    fn put_access(&mut self, access: &AccessRecord) -> Result<()>;
    fn delete_access(&mut self, memo_id: Uuid) -> Result<()>;

    fn state(&self, memo_id: Uuid) -> Result<Option<StateRecord>>;
    fn state_ids(&self) -> Result<Vec<Uuid>>;
    fn put_state(&mut self, state: &StateRecord) -> Result<()>;
    fn delete_state(&mut self, memo_id: Uuid) -> Result<()>;

    fn attachment(&self, id: Uuid) -> Result<Option<AttachmentRecord>>;
    fn attachment_ids(&self) -> Result<Vec<Uuid>>;
    fn put_attachment(&mut self, attachment: &AttachmentRecord) -> Result<()>;
    fn delete_attachment(&mut self, id: Uuid) -> Result<()>;

    fn vault(&self) -> Result<Option<VaultRecord>>;
    fn put_vault(&mut self, vault: &VaultRecord) -> Result<()>;

    fn blob(&self, id: Uuid, kind: AttachmentKind) -> Result<Option<Vec<u8>>>;
    fn has_blob(&self, id: Uuid, kind: AttachmentKind) -> Result<bool>;
    fn put_blob(&mut self, id: Uuid, kind: AttachmentKind, envelope: &[u8]) -> Result<()>;

    fn dirty_memo_ids(&self) -> Result<Vec<Uuid>> {
        filter_memos(self, MemoRecord::is_dirty)
    }

    fn undecoded_memo_ids(&self) -> Result<Vec<Uuid>> {
        filter_memos(self, |m| m.undecoded.is_some())
    }

    fn dirty_state_ids(&self) -> Result<Vec<Uuid>> {
        let mut ids = Vec::new();
        for id in self.state_ids()? {
            if self.state(id)?.is_some_and(|s| s.dirty) {
                ids.push(id);
            }
        }
        Ok(ids)
    }

    fn attachments_of(&self, memo_id: Uuid) -> Result<Vec<AttachmentRecord>> {
        filter_attachments(self, |a| a.memo_id == memo_id)
    }

    fn pending_attachments(&self) -> Result<Vec<AttachmentRecord>> {
        filter_attachments(self, |a| a.upload_original || a.upload_thumbnail || a.pending_delete)
    }
}

fn filter_memos<S: Store + ?Sized>(store: &S, keep: impl Fn(&MemoRecord) -> bool) -> Result<Vec<Uuid>> {
    let mut ids = Vec::new();
    for id in store.memo_ids()? {
        if store.memo(id)?.is_some_and(|m| keep(&m)) {
            ids.push(id);
        }
    }
    Ok(ids)
}

fn filter_attachments<S: Store + ?Sized>(
    store: &S,
    keep: impl Fn(&AttachmentRecord) -> bool,
) -> Result<Vec<AttachmentRecord>> {
    let mut found = Vec::new();
    for id in store.attachment_ids()? {
        if let Some(a) = store.attachment(id)?.filter(|a| keep(a)) {
            found.push(a);
        }
    }
    Ok(found)
}
