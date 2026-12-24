//! Client sync state, engine, local operations, and sharing (`docs/sync.md`).

mod engine;
mod local;
mod memory;
mod ops;
mod sharing;
mod store;
#[cfg(test)]
mod tests;
mod view;

pub use engine::{
    CopyReason, MAX_ROUNDS, Step, SyncEvent, SyncReport, SyncSession, Upload, pending_uploads, upload_done,
};
pub use local::{
    NewAttachment, NewThumbnail, add_attachment, cached_attachment, create_memo, delete_filter, delete_memo, edit_body,
    edit_memo, has_unsynced, memo_attachment, resolve_conflict, resolve_with_body, restore_revision, save_as_copy,
    save_filter, set_memo_state, toggle_task, verify_contact,
};
pub use memory::MemoryStore;
pub use sharing::{PreparedRevoke, Rotation, apply_revoke, pending_rotations, prepare_revoke, prepare_share};
pub use store::{
    AccessRecord, AttachmentRecord, Changes, Conflict, InFlight, MemoRecord, PushError, StateRecord, Store, SyncMeta,
    Undecoded, UndecodedReason, VaultRecord,
};
pub use view::{
    AttachmentView, ConflictView, Has, MemberView, MemoDetail, MemoFilter, MemoLink, MemoSummary, SavedFilter, Stats,
    TagCount, Trust, Views, activity, contact_trust, memo_detail, memo_list, open_revision, saved_filters, stats,
    tag_counts,
};
