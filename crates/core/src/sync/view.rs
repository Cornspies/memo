//! Read models for UI views (memo list, detail, tags, statistics, contact trust).

use std::{
    cell::OnceCell,
    collections::{BTreeMap, BTreeSet},
};

use serde::{Deserialize, Serialize};
use uuid::Uuid;

use super::{
    ops,
    store::{MemoRecord, PushError, Store, UndecodedReason},
};
use crate::{
    Error, Result,
    api::{Permission, Revision, UserInfo},
    content::{MemoContext, open_memo},
    keys::PublicKey,
    payload::{MemoPayload, ThumbRef, VaultPayload},
    share::fingerprint,
    text,
};

#[derive(Clone, Debug, Default, PartialEq, Eq, Deserialize)]
pub struct MemoFilter {
    #[serde(default)]
    pub query: String,
    #[serde(default)]
    pub tag: Option<String>,
    #[serde(default)]
    pub archived: bool,
    #[serde(default)]
    pub has: Vec<Has>,
    #[serde(default)]
    pub created_from: Option<i64>,
    #[serde(default)]
    pub created_before: Option<i64>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Has {
    Tasks,
    OpenTasks,
    Links,
    Images,
    Code,
}

impl Has {
    fn matches(self, contents: &text::Contents, images: usize) -> bool {
        match self {
            Has::Tasks => contents.open_tasks + contents.done_tasks > 0,
            Has::OpenTasks => contents.open_tasks > 0,
            Has::Links => contents.links,
            Has::Images => images > 0,
            Has::Code => contents.code,
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct SavedFilter {
    #[serde(skip_deserializing)]
    pub id: Uuid,
    pub name: String,
    #[serde(default)]
    pub query: String,
    #[serde(default)]
    pub tag: Option<String>,
    #[serde(default)]
    pub has: Vec<Has>,
}

pub(crate) const FILTER_PREFIX: &str = "filter/";

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize)]
pub struct Stats {
    pub memos: usize,
    pub archived: usize,
    pub words: usize,
    pub tags: usize,
    pub images: usize,
    pub open_tasks: usize,
    pub done_tasks: usize,
    pub shared: usize,
    pub since: Option<i64>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct MemoLink {
    pub id: Uuid,
    pub title: String,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct MemoSummary {
    pub id: Uuid,
    pub owner_id: Uuid,
    pub title: String,
    pub preview: String,
    pub tags: Vec<String>,
    pub pinned: bool,
    pub archived: bool,
    pub shared: bool,
    pub writable: bool,
    pub created_at: i64,
    pub updated_at: i64,
    pub dirty: bool,
    pub conflict: bool,
    pub undecoded: Option<UndecodedReason>,
    pub push_error: Option<PushError>,
    pub images: usize,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct MemoDetail {
    #[serde(flatten)]
    pub summary: MemoSummary,
    pub body: String,
    pub edited_at: i64,
    pub server_version: u64,
    pub updated_by: Option<Uuid>,
    pub own: bool,
    pub members: Vec<MemberView>,
    /// Attachments referenced by this memo or the conflicting server version.
    pub attachments: Vec<AttachmentView>,
    pub conflict_with: Option<ConflictView>,
    pub linked_from: Vec<MemoLink>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct MemberView {
    pub user_id: Uuid,
    pub username: String,
    pub permission: Permission,
    pub trust: Trust,
    pub fingerprint: String,
    /// Server-listed member missing from the owner's vault share record.
    pub unconfirmed: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Trust {
    Me,
    Verified,
    Pinned,
    NotPinned,
    Changed,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct AttachmentView {
    pub id: Uuid,
    pub mime: String,
    pub size: u64,
    pub width: u32,
    pub height: u32,
    pub thumb: Option<ThumbRef>,
    pub available: bool,
    pub thumb_available: bool,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct ConflictView {
    pub body: String,
    pub version: u64,
    pub edited_at: i64,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct TagCount {
    pub tag: String,
    pub count: usize,
}

struct Entry {
    summary: MemoSummary,
    body: String,
    contents: OnceCell<text::Contents>,
    links: OnceCell<BTreeSet<Uuid>>,
}

impl Entry {
    fn contents(&self) -> &text::Contents {
        self.contents.get_or_init(|| text::contents(&self.body))
    }

    fn links(&self) -> &BTreeSet<Uuid> {
        self.links.get_or_init(|| text::linked_memos(&self.body))
    }
}

/// Cached read models, updated for the memos in [`Store::changes`].
#[derive(Default)]
pub struct Views {
    /// The generation `entries` is from.
    generation: Option<u64>,
    entries: BTreeMap<Uuid, Entry>,
}

impl Views {
    pub fn new() -> Self {
        Self::default()
    }

    fn entries<S: Store>(&mut self, store: &S) -> Result<impl Iterator<Item = &Entry>> {
        let changes = store.changes();
        let changed: Vec<Uuid> = match self.generation.take().and_then(|g| changes.since(g)) {
            Some(changed) => changed.collect(),
            None => {
                self.entries.clear();
                store.memo_ids()?
            }
        };
        for id in changed {
            match store.memo(id)?.filter(|m| !m.pending_delete) {
                Some(memo) => {
                    let entry = Entry {
                        summary: summarize(store, &memo)?,
                        body: shown(&memo).map(|p| p.body.clone()).unwrap_or_default(),
                        contents: OnceCell::new(),
                        links: OnceCell::new(),
                    };
                    self.entries.insert(id, entry);
                }
                None => drop(self.entries.remove(&id)),
            }
        }
        self.generation = Some(changes.generation());
        Ok(self.entries.values())
    }

    pub fn memo_list<S: Store>(&mut self, store: &S, filter: &MemoFilter) -> Result<Vec<MemoSummary>> {
        let terms: Vec<String> = filter.query.split_whitespace().map(str::to_lowercase).collect();
        let tag = filter.tag.as_deref().map(str::to_lowercase);
        let mut list = Vec::new();
        for entry in self.entries(store)? {
            let summary = &entry.summary;
            if summary.archived != filter.archived
                || tag.as_ref().is_some_and(|t| !summary.tags.contains(t))
                || filter.created_from.is_some_and(|from| summary.created_at < from)
                || filter.created_before.is_some_and(|before| summary.created_at >= before)
            {
                continue;
            }
            if !terms.is_empty() {
                let body = entry.body.to_lowercase();
                if !terms.iter().all(|t| body.contains(t.as_str())) {
                    continue;
                }
            }
            if !filter.has.iter().all(|has| has.matches(entry.contents(), summary.images)) {
                continue;
            }
            list.push(summary.clone());
        }
        list.sort_by(|a, b| b.pinned.cmp(&a.pinned).then(b.updated_at.cmp(&a.updated_at)).then(b.id.cmp(&a.id)));
        Ok(list)
    }

    pub fn activity<S: Store>(&mut self, store: &S) -> Result<Vec<i64>> {
        let mut times: Vec<i64> =
            self.entries(store)?.filter(|e| !e.summary.archived).map(|e| e.summary.created_at).collect();
        times.sort_unstable();
        Ok(times)
    }

    pub fn stats<S: Store>(&mut self, store: &S) -> Result<Stats> {
        let mut stats = Stats::default();
        let mut tags = BTreeSet::new();
        for entry in self.entries(store)? {
            let summary = &entry.summary;
            if summary.archived {
                stats.archived += 1;
                continue;
            }
            let contents = entry.contents();
            stats.memos += 1;
            stats.words += contents.words;
            stats.images += summary.images;
            stats.open_tasks += contents.open_tasks;
            stats.done_tasks += contents.done_tasks;
            stats.shared += usize::from(summary.shared);
            stats.since = Some(stats.since.map_or(summary.created_at, |s| s.min(summary.created_at)));
            tags.extend(&summary.tags);
        }
        stats.tags = tags.len();
        Ok(stats)
    }

    pub fn tag_counts<S: Store>(&mut self, store: &S) -> Result<Vec<TagCount>> {
        let mut counts: BTreeMap<&str, usize> = BTreeMap::new();
        for entry in self.entries(store)?.filter(|e| !e.summary.archived) {
            for tag in &entry.summary.tags {
                *counts.entry(tag).or_default() += 1;
            }
        }
        let mut tags: Vec<TagCount> =
            counts.into_iter().map(|(tag, count)| TagCount { tag: tag.to_owned(), count }).collect();
        tags.sort_by(|a, b| b.count.cmp(&a.count).then(a.tag.cmp(&b.tag)));
        Ok(tags)
    }

    pub fn memo_detail<S: Store>(&mut self, store: &S, user_id: Uuid, id: Uuid) -> Result<MemoDetail> {
        let memo = store.memo(id)?.filter(|m| !m.pending_delete).ok_or(Error::NotFound)?;
        let summary = summarize(store, &memo)?;
        let payload = shown(&memo);
        let own = summary.owner_id == user_id;
        let vault = store.vault()?;
        let vault = vault.as_ref().map(|v| v.current());
        let shared_with = vault.and_then(|v| v.shares.get(&id));
        let mut members = Vec::new();
        for member in store.access(id)?.iter().flat_map(|a| &a.members) {
            let (trust, key) = trust(vault, user_id, member.user_id, &member.username, member.public_key);
            let pinned_name = vault.and_then(|v| v.contacts.get(&member.user_id)).map(|c| &c.username);
            members.push(MemberView {
                user_id: member.user_id,
                username: pinned_name.filter(|name| !name.is_empty()).unwrap_or(&member.username).clone(),
                permission: member.permission,
                trust,
                fingerprint: fingerprint(member.user_id, &key),
                unconfirmed: own
                    && member.user_id != user_id
                    && !shared_with.is_some_and(|users| users.contains(&member.user_id)),
            });
        }
        let mut attachments: Vec<AttachmentView> = Vec::new();
        // The other side of a conflict may have images this side does not.
        let theirs = memo.conflict.iter().flat_map(|c| &c.theirs.attachments);
        for attachment in payload.iter().flat_map(|p| &p.attachments).chain(theirs) {
            if attachments.iter().any(|a| a.id == attachment.id) {
                continue;
            }
            let record = store.attachment(attachment.id)?;
            let cached = |kind| store.has_blob(attachment.id, kind);
            attachments.push(AttachmentView {
                id: attachment.id,
                mime: attachment.mime.clone(),
                size: attachment.size,
                width: attachment.width,
                height: attachment.height,
                thumb: attachment.thumb.clone(),
                available: record.as_ref().is_some_and(|r| r.uploaded) || cached(crate::AttachmentKind::Original)?,
                thumb_available: record.as_ref().is_some_and(|r| r.thumb_uploaded)
                    || cached(crate::AttachmentKind::Thumbnail)?,
            });
        }
        let mut linked_from: Vec<MemoLink> = self
            .entries(store)?
            .filter(|e| e.summary.id != id && e.links().contains(&id))
            .map(|e| MemoLink { id: e.summary.id, title: e.summary.title.clone() })
            .collect();
        linked_from.sort_by(|a, b| a.title.to_lowercase().cmp(&b.title.to_lowercase()).then(a.id.cmp(&b.id)));
        Ok(MemoDetail {
            linked_from,
            body: payload.map(|p| p.body.clone()).unwrap_or_default(),
            edited_at: payload.map_or(0, |p| p.edited_at),
            server_version: memo.server_version,
            updated_by: memo.updated_by,
            own,
            members,
            attachments,
            conflict_with: memo.conflict.as_ref().map(|c| ConflictView {
                body: c.theirs.body.clone(),
                version: c.theirs_version,
                edited_at: c.theirs.edited_at,
            }),
            summary,
        })
    }
}

pub fn memo_list<S: Store>(store: &S, filter: &MemoFilter) -> Result<Vec<MemoSummary>> {
    Views::new().memo_list(store, filter)
}

pub fn activity<S: Store>(store: &S) -> Result<Vec<i64>> {
    Views::new().activity(store)
}

pub fn stats<S: Store>(store: &S) -> Result<Stats> {
    Views::new().stats(store)
}

pub fn saved_filters<S: Store>(store: &S) -> Result<Vec<SavedFilter>> {
    let Some(vault) = store.vault()? else { return Ok(Vec::new()) };
    let mut filters: Vec<SavedFilter> = vault
        .current()
        .settings
        .iter()
        .filter_map(|(key, value)| {
            let id = Uuid::try_parse(key.strip_prefix(FILTER_PREFIX)?).ok()?;
            let filter: SavedFilter = serde_json::from_value(value.clone()).ok()?;
            Some(SavedFilter { id, ..filter })
        })
        .collect();
    filters.sort_by(|a, b| a.name.to_lowercase().cmp(&b.name.to_lowercase()).then(a.id.cmp(&b.id)));
    Ok(filters)
}

pub fn tag_counts<S: Store>(store: &S) -> Result<Vec<TagCount>> {
    Views::new().tag_counts(store)
}

pub fn memo_detail<S: Store>(store: &S, user_id: Uuid, id: Uuid) -> Result<MemoDetail> {
    Views::new().memo_detail(store, user_id, id)
}

/// Trust in the `user` the server returned for a lookup of `username`.
pub fn contact_trust<S: Store>(store: &S, user_id: Uuid, username: &str, user: &UserInfo) -> Result<(Trust, String)> {
    if user.username != username.trim().to_lowercase() {
        return Err(Error::NotFound);
    }
    let vault = store.vault()?;
    let vault = vault.as_ref().map(|v| v.current());
    let (trust, key) = trust(vault, user_id, user.user_id, &user.username, user.public_key);
    Ok((trust, fingerprint(user.user_id, &key)))
}

fn trust(
    vault: Option<&VaultPayload>,
    me: Uuid,
    user_id: Uuid,
    username: &str,
    presented: PublicKey,
) -> (Trust, PublicKey) {
    if user_id == me {
        return (Trust::Me, presented);
    }
    match vault.and_then(|v| v.contacts.get(&user_id)) {
        Some(c) if c.public_key != presented => (Trust::Changed, c.public_key),
        Some(c) if c.verified => (Trust::Verified, c.public_key),
        Some(c) => (Trust::Pinned, c.public_key),
        // A pinned name under another user id is not the account that was pinned.
        None if ops::name_refused(vault.unwrap_or(&VaultPayload::default()), user_id, username) => {
            (Trust::Changed, presented)
        }
        None => (Trust::NotPinned, presented),
    }
}

pub fn open_revision<S: Store>(store: &S, memo_id: Uuid, revision: &Revision) -> Result<MemoPayload> {
    let access = store.access(memo_id)?.ok_or(Error::NotFound)?;
    let key = access.keys.get(&revision.key_version).ok_or(Error::Decrypt)?;
    let ctx = MemoContext { memo_id, version: revision.version, key_version: revision.key_version };
    open_memo(key, &ctx, &revision.ciphertext)
}

fn shown(memo: &MemoRecord) -> Option<&MemoPayload> {
    memo.current().or_else(|| memo.undecoded.as_ref().and_then(|u| u.view.as_ref()))
}

fn summarize<S: Store>(store: &S, memo: &MemoRecord) -> Result<MemoSummary> {
    let payload = shown(memo);
    let body = payload.map_or("", |p| p.body.as_str());
    let state = store.state(memo.id)?;
    let access = store.access(memo.id)?;
    let writable = access.as_ref().is_some_and(|a| a.permission == Permission::Write)
        && memo.push_error != Some(PushError::Forbidden)
        && memo.undecoded.as_ref().is_none_or(|u| u.reason != UndecodedReason::NewerFormat);
    let outdated = memo.local.is_some() && access.as_ref().is_some_and(|a| a.outdated(memo.key_version));
    Ok(MemoSummary {
        id: memo.id,
        // The access record's owner is the one the wrapped keys verify.
        owner_id: access.as_ref().map_or(memo.owner_id, |a| a.owner_id),
        title: text::title(body),
        preview: text::preview(body),
        tags: text::tags(body),
        pinned: state.as_ref().is_some_and(|s| s.pinned),
        archived: state.as_ref().is_some_and(|s| s.archived),
        // Someone besides the owner is listed, or the list leaves the owner out.
        shared: access.as_ref().is_some_and(|a| {
            a.members.iter().any(|m| m.user_id != a.owner_id) || a.members.iter().all(|m| m.user_id != a.owner_id)
        }),
        writable,
        created_at: memo.created_at,
        updated_at: memo.updated_at.max(memo.local.as_ref().map_or(0, |p| p.edited_at)),
        dirty: memo.is_dirty(),
        conflict: memo.conflict.is_some(),
        undecoded: memo.undecoded.as_ref().map(|u| u.reason),
        push_error: memo.push_error.or(outdated.then_some(PushError::OlderKey)),
        images: payload.map_or(0, |p| p.attachments.len()),
    })
}
