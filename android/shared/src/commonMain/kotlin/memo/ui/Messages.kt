package memo.ui

enum class Tone { Info, Warning, Danger }

data class Notice(val tone: Tone, val text: String, val memoId: String? = null)

fun describe(event: SyncEvent): Notice? =
    when (event.type) {
        "reset" -> Notice(Tone.Info, "Full resync completed.")
        "conflict" -> Notice(Tone.Warning, "Conflicting edits on a memo.", event.memoId)
        "restored_copy" ->
            Notice(
                Tone.Warning,
                if (event.reason == "deleted") {
                    "A memo you edited was deleted elsewhere; your edit was saved as a new memo."
                } else {
                    "Access to an edited memo was revoked; your edit was saved as a private copy."
                },
                event.copy,
            )
        "delete_rejected" -> Notice(Tone.Info, "Memo was not deleted because it changed elsewhere.", event.memoId)
        "push_rejected" ->
            Notice(
                Tone.Danger,
                when (event.reason) {
                    "quota_exceeded" -> "Storage quota full. Some changes remain local."
                    "forbidden" -> "Edit access lost. Save your local changes as a copy."
                    else -> "Server rejected a change."
                },
                event.memoId,
            )
        "server_lost_data" ->
            Notice(
                Tone.Info,
                "Server had older data for a memo; local copy was re-uploaded.",
                event.memoId,
            )
        "older_key" ->
            Notice(Tone.Warning, "Server lost a shared memo's newest key. Its owner has to sync first.", event.memoId)
        "cannot_decrypt" -> Notice(Tone.Danger, "Cannot decrypt a memo.", event.memoId)
        "newer_format" -> Notice(Tone.Warning, "Memo requires a newer app version to edit.", event.memoId)
        "key_rejected" -> Notice(Tone.Danger, "Shared memo key failed verification.", event.memoId)
        "key_changed" -> Notice(Tone.Danger, "A contact's key changed on the server. Verify before sharing.")
        "pin_conflict" -> Notice(Tone.Danger, "Conflicting keys pinned for a contact across devices.")
        "vault_newer_format" -> Notice(Tone.Warning, "Contact list requires a newer app version.")
        "vault_undecryptable" -> Notice(Tone.Danger, "Cannot decrypt contact list.")
        "signed_out" -> Notice(Tone.Warning, "This device was signed out remotely. Local data was removed.")
        else -> null
    }

private val MESSAGES =
    mapOf(
        "network" to "Cannot reach the server.",
        "bad_url" to "Invalid server address.",
        "bad_server" to "Invalid server address.",
        "invalid_credentials" to "Wrong username or password.",
        "invite_invalid" to "Invalid or expired invite code.",
        "rate_limited" to "Too many attempts. Try again later.",
        "recovery_key_invalid" to "Invalid recovery key. Check for typos.",
        "key_changed" to "This user's key changed. Verify their fingerprint before sharing.",
        "not_pinned" to "Contact key not synced yet. Sync and try again.",
        "unknown_member" to "Server lists an unconfirmed member. Remove them first.",
        "read_only" to "This memo is read-only.",
        "in_conflict" to "Resolve the conflict first.",
        "not_owner" to "Only the owner can do this.",
        "quota_exceeded" to "Storage quota full.",
        "too_large" to "File is too large.",
        "malformed" to "Unsupported image format (use JPEG, PNG, WebP, or GIF).",
        "bad_image" to "Unsupported image format (use JPEG, PNG, WebP, or GIF).",
        "decrypt" to "Decryption failed.",
        "kdf_params" to "Server sent invalid key derivation parameters.",
    )

fun errorText(error: Throwable, overrides: Map<String, String> = emptyMap()): String =
    if (error is BackendException) {
        overrides[error.code] ?: MESSAGES[error.code] ?: error.message ?: error.code
    } else {
        error.message ?: error.toString()
    }

fun errorCode(error: Throwable): String? = (error as? BackendException)?.code
