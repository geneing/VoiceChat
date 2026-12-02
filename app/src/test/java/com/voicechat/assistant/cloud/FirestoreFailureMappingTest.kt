package com.voicechat.assistant.cloud

import com.voicechat.assistant.sync.SyncRemoteFailure
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * How each Firestore code is handled. The default matters: treating an unknown or
 * cancelled code as a rejected document would skip the entry and retry it forever
 * on a failure that is not about the document at all.
 */
class FirestoreFailureMappingTest {

    private fun failure(code: String) = FirestoreSyncRemote.failureFor(code)

    @Test
    fun `permission and auth failures are about the account`() {
        assertEquals(SyncRemoteFailure.ACCOUNT_DENIED, failure("PERMISSION_DENIED"))
        assertEquals(SyncRemoteFailure.ACCOUNT_DENIED, failure("UNAUTHENTICATED"))
    }

    @Test
    fun `document-shaped codes are rejected documents`() {
        listOf(
            "INVALID_ARGUMENT",
            "NOT_FOUND",
            "FAILED_PRECONDITION",
            "ALREADY_EXISTS",
            "OUT_OF_RANGE",
            "DATA_LOSS",
        ).forEach { code ->
            assertEquals("$code is about the document", SyncRemoteFailure.DOCUMENT_REJECTED, failure(code))
        }
    }

    @Test
    fun `everything else is transient, including cancelled and unknown`() {
        listOf(
            "UNAVAILABLE",
            "DEADLINE_EXCEEDED",
            "INTERNAL",
            "ABORTED",
            "RESOURCE_EXHAUSTED",
            "CANCELLED",
            "UNKNOWN",
            "SOMETHING_ADDED_LATER",
        ).forEach { code ->
            assertEquals("$code must be retried, not burned", SyncRemoteFailure.TRANSIENT, failure(code))
        }
    }
}
