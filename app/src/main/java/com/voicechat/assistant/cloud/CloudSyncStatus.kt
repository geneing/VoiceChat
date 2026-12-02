package com.voicechat.assistant.cloud

import com.voicechat.assistant.BuildConfig

/**
 * What the account/sync surface can be in, as far as this build knows.
 *
 * The first two states are decided at build time, so nothing has to try
 * Firebase to find out and nothing can crash on a missing project:
 *
 * - [NOT_CONFIGURED]: no `secrets/google-services.json` for this variant. The
 *   google-services plugin was not applied and no Firebase identifiers exist.
 * - [SIGN_IN_NOT_REGISTERED]: the project exists and the plugin ran, but the
 *   JSON has no `oauth_client` for this package. Google Sign-In cannot complete
 *   until the app's SHA-1 is registered in the console and the file is
 *   downloaded again; saying so up front beats a raw `ApiException` (10
 *   DEVELOPER_ERROR) after the user taps "Sign in".
 */
enum class CloudSyncState {
    NOT_CONFIGURED,
    SIGN_IN_NOT_REGISTERED,

    /** Firebase is wired up and Google Sign-In is usable; nobody is signed in yet. */
    SIGNED_OUT,

    /** A different account than the last one is signed in; the local library waits for the user's OK. */
    AWAITING_CONFIRMATION,

    /** Signed in, idle. */
    READY,

    /** A push/pull is running. */
    SYNCING,

    /** The last attempt failed; [CloudSyncStatus.message] says why. */
    ERROR,
}

data class CloudSyncStatus(
    val state: CloudSyncState,
    val message: String? = null,
    val accountEmail: String? = null,
    val deviceName: String? = null,
    val lastSyncAt: Long = 0L,
) {
    /** Only a signed-in state may touch Firestore. */
    val canSync: Boolean get() = state == CloudSyncState.READY || state == CloudSyncState.SYNCING

    /** Whether this build has a Firebase project at all. */
    val configured: Boolean get() =
        state != CloudSyncState.NOT_CONFIGURED && state != CloudSyncState.SIGN_IN_NOT_REGISTERED

    /** Whether the user can sign in right now. */
    val signInAvailable: Boolean get() = state == CloudSyncState.SIGNED_OUT
}

/**
 * User-facing copy for every state that is not simply "it works", and for the
 * failures sign-in itself can return. One place, so a raw `ApiException` string
 * never reaches the chat or a snackbar.
 */
object CloudSyncMessages {

    const val NOT_CONFIGURED =
        "Cloud sync is not configured in this build."

    const val SIGN_IN_NOT_REGISTERED =
        "Google Sign-In is not registered for this app yet. Register the debug app's " +
            "package name and SHA-1 in the Firebase project, then download " +
            "google-services.json again. Cloud sync stays off until then."

    const val NO_GOOGLE_ACCOUNT =
        "No Google account is available on this device. Add one in Android Settings, " +
            "then try again."

    const val SIGN_IN_UNAVAILABLE =
        "Google Sign-In is not available on this device. Check that Google Play services " +
            "is installed and up to date."

    /** Firebase Auth `ApiException` codes that mean "the project or client is wrong", not "try again". */
    private const val ERROR_DEVELOPER_ERROR = 10
    private const val ERROR_INTERNAL_ERROR = 8
    private const val ERROR_SIGN_IN_FAILED = 12500

    /** Any failure that reaches the UI goes through here. [code] is the ApiException status code. */
    fun forSignInError(code: Int?): String = when (code) {
        ERROR_DEVELOPER_ERROR, ERROR_SIGN_IN_FAILED -> SIGN_IN_NOT_REGISTERED
        ERROR_INTERNAL_ERROR ->
            "Google Sign-In is temporarily unavailable. Check the connection and try again."
        null ->
            "Google Sign-In did not complete. Check the connection and try again."
        else ->
            "Google Sign-In failed (code $code). Check the connection and try again."
    }

    /** A sync failure that is not a sign-in problem. */
    /** Says exactly which account would receive this device's chats and memory. */
    fun confirmSeedMessage(email: String?, displayName: String?): String {
        val who = email ?: displayName ?: "this account"
        return "This will upload this device's chats and memory to $who. " +
            "Anything already in that account stays there and is merged in."
    }

    fun forSyncError(detail: String?): String = when {
        detail.isNullOrBlank() -> "Cloud sync could not reach the server."
        else -> "Cloud sync could not reach the server. $detail"
    }

    const val RULES_NOT_PUBLISHED =
        "The account is signed in, but Firestore refuses access. Publish the security " +
            "rules for this project (Firestore → Rules, paste docs/firestore.rules), then " +
            "sync again."

    const val SIGN_IN_EXPIRED =
        "Your Google sign-in is no longer valid. Sign out and sign in again."

    /**
     * Maps a Firestore failure code to a sentence and to whether a retry can help.
     * `PERMISSION_DENIED` means the rules are not published; `UNAUTHENTICATED`
     * means the token is gone. Neither is worth retrying in a loop.
     */
    data class SyncFailure(val message: String, val retryable: Boolean)

    fun forFirestoreCode(codeName: String?, detail: String?): SyncFailure = when (codeName) {
        "PERMISSION_DENIED" -> SyncFailure(RULES_NOT_PUBLISHED, retryable = false)
        "UNAUTHENTICATED" -> SyncFailure(SIGN_IN_EXPIRED, retryable = false)
        "INVALID_ARGUMENT", "NOT_FOUND", "FAILED_PRECONDITION" ->
            SyncFailure(forSyncError(detail), retryable = false)
        else -> SyncFailure(forSyncError(detail), retryable = true)
    }
}

/**
 * The one place that answers "can this build sign in and sync?".
 *
 * Reads only [BuildConfig] flags that the Gradle script derived from
 * `secrets/google-services.json`; Firebase itself is initialised in phase 2,
 * after this says yes. No Firebase identifier (project id, app id, API key)
 * lives in BuildConfig: the google-services plugin generates those resources at
 * build time.
 */
class CloudSyncAvailability(
    private val configured: Boolean = BuildConfig.FIREBASE_CONFIGURED,
    private val signInReady: Boolean = BuildConfig.FIREBASE_SIGN_IN_READY,
) {

    fun isConfigured(): Boolean = configured

    /** True when a Google Sign-In attempt can actually work. */
    fun isSignInReady(): Boolean = configured && signInReady

    fun status(): CloudSyncStatus = when {
        !configured -> CloudSyncStatus(
            state = CloudSyncState.NOT_CONFIGURED,
            message = CloudSyncMessages.NOT_CONFIGURED,
        )
        !signInReady -> CloudSyncStatus(
            state = CloudSyncState.SIGN_IN_NOT_REGISTERED,
            message = CloudSyncMessages.SIGN_IN_NOT_REGISTERED,
        )
        else -> CloudSyncStatus(CloudSyncState.SIGNED_OUT)
    }
}
