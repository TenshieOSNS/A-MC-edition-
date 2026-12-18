package com.clouddesk.android.core

/**
 * Plain-language texts for protocol reasons and error codes. Unknown codes get a generic sentence (never a raw code dump,
 * never a host path or server stack trace).
 */
object ErrorText {
    /** `session_denied.reason`: sent by the host, or by the server when the viewer cancels. */
    fun denied(reason: String?): String = when (reason) {
        "busy" -> "This computer is already being controlled by another session. Try again when that session has ended."
        "host_unavailable" -> "This computer is not accepting remote connections right now."
        "cancelled_by_viewer", "cancelled" -> "You cancelled the request."
        "denied", null, "" -> "The person at the computer said no."
        else -> "The computer refused the connection."
    }

    fun expired(reason: String?): String = when (reason) {
        "no_response" -> "Nobody answered on the computer within a minute, so the request timed out."
        "peer_lost" -> "The computer went offline before it answered."
        else -> "The request timed out."
    }

    /** `session_ended.reason` / local end reasons. */
    fun ended(reason: String?, by: String?): String = when (reason) {
        "host_disconnected" -> "The computer ended the session."
        "access_revoked" -> "This phone's access to the computer was removed."
        "device_removed" -> "A device in this session was removed from the account."
        "device_disabled" -> "A device in this session was disabled on the account."
        "superseded" -> "Another connection from this phone replaced this one."
        "peer_lost" -> "The connection was lost and did not come back in time."
        "backgrounded" -> "The session was ended because the app stayed in the background."
        "version" -> "The app and the computer use incompatible protocol versions."
        "user", "viewer_disconnected" -> "You disconnected."
        else -> if (by == "host") "The computer ended the session." else "The session ended."
    }

    /** Signaling `error.code`. */
    fun signal(code: String?): String = when (code) {
        "host_offline" -> "That computer is offline."
        "host_not_found" -> "That computer is no longer on your account."
        "host_disabled" -> "That computer is disabled on your account."
        "not_allowed" -> "That action is not allowed."
        "auto_not_permitted" -> "Automatic acceptance is not enabled on that computer."
        "peer_offline" -> "The other side is not connected."
        "files_not_permitted" -> "File transfer is not permitted for this session."
        "too_many_transfers" -> "Too many transfers are running at once (the limit is 4)."
        "session_not_found", "bad_session_state" -> "That session is no longer active."
        "auth_failed", "unauthenticated" -> "You need to sign in again."
        else -> "The server reported a problem."
    }

    /** Host file-protocol `err.code`. */
    fun file(code: String?): String = when (code) {
        "files_not_permitted" -> "File transfer is not permitted for this session or is switched off on the computer."
        "bad_path", "bad_xid", "bad_size" -> "That path or name is not valid."
        "no_such_root" -> "That shared folder is not available."
        "root_unavailable" -> "The shared folder is not available on the computer right now."
        "not_found" -> "That file or folder no longer exists."
        "exists" -> "A file or folder with that name already exists."
        "is_directory" -> "That name belongs to a folder."
        "no_space" -> "The computer does not have enough free disk space."
        "delete_disabled" -> "Deleting is turned off on the computer."
        "too_many_transfers" -> "Too many transfers are running at once (the limit is 4)."
        "duplicate_transfer" -> "That transfer is already running."
        "invalid_offset" -> "The file changed on the computer; start the transfer again."
        "size_mismatch", "incomplete", "bad_chunk", "overloaded" -> "The transfer was interrupted. You can resume it."
        "integrity_mismatch" -> "The file arrived damaged (checksum mismatch) and was discarded."
        "reparse_point" -> "Links and junctions are not followed."
        "io_error", "internal_error" -> "The computer could not read or write that file."
        "no_such_transfer" -> "The transfer is no longer known to the computer."
        else -> "The computer could not complete that request."
    }

    /** REST `error.code` / HTTP status. */
    fun api(status: Int, code: String?, serverMessage: String?): String = when {
        status == 0 -> "Cannot reach the server. Check the address and your connection."
        status == 429 -> "Too many attempts. Wait a bit and try again."
        code == "email_taken" -> "An account with this email already exists."
        code == "weak_password" || code == "invalid_password" -> serverMessage ?: "That password is not acceptable."
        code == "invalid_email" -> "That email address is not valid."
        code == "invalid_token" -> "That reset code is invalid or has expired."
        status == 401 -> "Wrong email or password, or you were signed out."
        status == 403 -> "That action is not allowed."
        status == 404 -> "Not found."
        status in 500..599 -> "The server had a problem. Try again later."
        else -> serverMessage ?: "Something went wrong."
    }
}
