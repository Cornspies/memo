//! Request builders for sharing and revoking (online-only REST calls, see `docs/api.md#sharing`).

use serde::Serialize;
use uuid::Uuid;

use super::{
    ops::{self, PinCheck, transaction},
    store::{MemoRecord, Store},
};
use crate::{
    Error, Result,
    account::UnlockedAccount,
    api::{AddMemberRequest, MemberKey, Permission, RevokeRequest, RevokeResponse, UserInfo, WrappedKey},
    content::{MemoContext, seal_memo},
    keys::MemoKey,
    share::{KeyGrant, wrap_memo_key},
};

/// Wraps every existing memo key version for `user`, pinning their key in the vault if new.
pub fn prepare_share<S: Store>(
    store: &mut S,
    account: &UnlockedAccount,
    memo_id: Uuid,
    user: &UserInfo,
    permission: Permission,
    now: i64,
) -> Result<AddMemberRequest> {
    transaction(store, |store| {
        let memo = owned_on_server(store, account, memo_id)?;
        let access = store.access(memo.id)?.ok_or(Error::NotFound)?;
        match ops::check_pin(store, user.user_id, &user.username, user.public_key, now)? {
            PinCheck::Matches | PinCheck::Pinned => {}
            PinCheck::Changed(_) | PinCheck::NameRefused => return Err(Error::KeyChanged(user.user_id)),
            PinCheck::Unavailable => return Err(Error::ReadOnly),
        }
        let keys = access
            .keys
            .iter()
            .map(|(&key_version, key)| {
                let grant = KeyGrant { memo_id, key_version, owner_id: account.user_id, member_id: user.user_id };
                let wrapped_key = wrap_memo_key(&account.keypair, &user.public_key, &grant, key)?;
                Ok(WrappedKey { key_version, wrapped_key })
            })
            .collect::<Result<_>>()?;
        ops::record_share(store, memo_id, user.user_id)?;
        Ok(AddMemberRequest { user_id: user.user_id, permission, keys })
    })
}

/// Pending key rotation to commit via [`apply_revoke`] after `POST /memos/{id}/revoke` succeeds.
#[derive(Debug)]
pub struct PreparedRevoke {
    pub memo_id: Uuid,
    pub request: RevokeRequest,
    new_key: MemoKey,
}

/// Rotates the memo key away from `user_ids`, verifying remaining members against vault shares and pins.
pub fn prepare_revoke<S: Store>(
    store: &S,
    account: &UnlockedAccount,
    memo_id: Uuid,
    user_ids: &[Uuid],
) -> Result<PreparedRevoke> {
    let memo = owned_on_server(store, account, memo_id)?;
    let base = memo.base.as_ref().filter(|_| memo.undecoded.is_none()).ok_or(Error::ReadOnly)?;
    let access = store.access(memo_id)?.ok_or(Error::NotFound)?;
    // Above every version seen: a restored server may have lost some.
    let new_key_version = access.newest_key().map_or(0, |(version, _)| version) + 1;
    let new_key = MemoKey::generate();
    let base_version = memo.server_version;
    let ctx = MemoContext { memo_id, version: base_version + 1, key_version: new_key_version };
    let ciphertext = seal_memo(&new_key, &ctx, base)?;

    let mut remaining: Vec<Uuid> = vec![account.user_id];
    remaining
        .extend(access.members.iter().map(|m| m.user_id).filter(|id| *id != account.user_id && !user_ids.contains(id)));
    let shared = ops::shared_with(store, memo_id)?;
    let mut keys = Vec::with_capacity(remaining.len());
    for user_id in remaining {
        let public_key = if user_id == account.user_id {
            *account.keypair.public_key()
        } else {
            if !shared.contains(&user_id) {
                return Err(Error::UnknownMember(user_id));
            }
            let pinned = ops::pinned_key(store, user_id)?.ok_or(Error::NotPinned(user_id))?;
            let presented = access.members.iter().find(|m| m.user_id == user_id).map(|m| m.public_key);
            if presented != Some(pinned) {
                return Err(Error::KeyChanged(user_id));
            }
            pinned
        };
        let grant = KeyGrant { memo_id, key_version: new_key_version, owner_id: account.user_id, member_id: user_id };
        keys.push(MemberKey { user_id, wrapped_key: wrap_memo_key(&account.keypair, &public_key, &grant, &new_key)? });
    }
    let request = RevokeRequest { user_ids: user_ids.to_vec(), base_version, new_key_version, ciphertext, keys };
    Ok(PreparedRevoke { memo_id, request, new_key })
}

pub fn apply_revoke<S: Store>(store: &mut S, prepared: PreparedRevoke, response: RevokeResponse) -> Result<()> {
    let PreparedRevoke { memo_id, request, new_key } = prepared;
    if response.version != request.base_version + 1 {
        return Err(Error::Malformed("revoke response version"));
    }
    transaction(store, |store| {
        let mut memo = store.memo(memo_id)?.ok_or(Error::NotFound)?;
        let mut access = store.access(memo_id)?.ok_or(Error::NotFound)?;
        access.keys.insert(request.new_key_version, new_key);
        access.lost_key = None;
        access.members.retain(|m| !request.user_ids.contains(&m.user_id));
        if let Some(base) = memo.base.take() {
            memo.set_base(response.version, request.new_key_version, base);
        }
        memo.highest_seen_version = memo.highest_seen_version.max(response.version);
        store.put_access(&access)?;
        store.put_memo(&memo)?;
        ops::forget_shares(store, memo_id, Some(&request.user_ids))?;
        Ok(())
    })
}

/// Replaces a key the server lost in a restore, with `POST /memos/{id}/revoke`.
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct Rotation {
    pub memo_id: Uuid,
    pub request: RevokeRequest,
}

/// Rotations for own memos (`docs/sync.md#reset`). The next sync brings the new keys.
pub fn pending_rotations<S: Store>(store: &S, account: &UnlockedAccount) -> Result<Vec<Rotation>> {
    let mut rotations = Vec::new();
    if store.vault()?.is_none_or(|v| v.newer_format) {
        return Ok(rotations);
    }
    for memo_id in store.meta()?.lost_keys {
        let (Some(memo), Some(access)) = (store.memo(memo_id)?, store.access(memo_id)?) else { continue };
        if access.lost_key.is_none() || memo.pending_delete || memo.conflict.is_some() {
            continue;
        }
        // Whoever the owner removed since the backup is a member again.
        let shared = ops::shared_with(store, memo_id)?;
        let members = access.members.iter().map(|m| m.user_id);
        let removed: Vec<Uuid> = members.filter(|id| *id != account.user_id && !shared.contains(id)).collect();
        if let Ok(PreparedRevoke { request, .. }) = prepare_revoke(store, account, memo_id, &removed) {
            rotations.push(Rotation { memo_id, request });
        }
    }
    Ok(rotations)
}

fn owned_on_server<S: Store>(store: &S, account: &UnlockedAccount, memo_id: Uuid) -> Result<MemoRecord> {
    let memo = store.memo(memo_id)?.ok_or(Error::NotFound)?;
    if ops::owner_of(store, &memo)? != account.user_id {
        return Err(Error::NotOwner);
    }
    if memo.server_version == 0 {
        return Err(Error::NotFound);
    }
    Ok(memo)
}
