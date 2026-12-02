package com.voicechat.assistant.cloud

import com.voicechat.assistant.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The three states a build can be in, and the rule that none of them may throw:
 * no project, a project without a registered OAuth client, and a working setup.
 */
class CloudSyncAvailabilityTest {

    @Test
    fun `a build without the google services file reports it and offers nothing`() {
        val status = CloudSyncAvailability(configured = false, signInReady = false).status()
        assertEquals(CloudSyncState.NOT_CONFIGURED, status.state)
        assertFalse(status.configured)
        assertFalse(status.canSync)
        assertFalse(status.signInAvailable)
        assertEquals(CloudSyncMessages.NOT_CONFIGURED, status.message)
    }

    @Test
    fun `a project without an oauth client says sign-in is not registered`() {
        val availability = CloudSyncAvailability(configured = true, signInReady = false)
        val status = availability.status()

        assertTrue(availability.isConfigured())
        assertFalse("a project alone cannot sign a user in", availability.isSignInReady())
        assertEquals(CloudSyncState.SIGN_IN_NOT_REGISTERED, status.state)
        assertEquals(CloudSyncMessages.SIGN_IN_NOT_REGISTERED, status.message)
        assertTrue("the message must tell the user what to do", status.message!!.contains("SHA-1"))
        assertFalse(status.canSync)
        assertFalse(status.signInAvailable)
    }

    @Test
    fun `a fully configured build can offer sign-in but is not signed in`() {
        val availability = CloudSyncAvailability(configured = true, signInReady = true)
        val status = availability.status()

        assertTrue(availability.isSignInReady())
        assertEquals(CloudSyncState.SIGNED_OUT, status.state)
        assertTrue(status.configured)
        assertTrue(status.signInAvailable)
        assertNull(status.message)
        assertFalse("signing in is a user action", status.canSync)
    }

    @Test
    fun `a sign-in ready flag without a project is still not configured`() {
        // Defensive: the flags come from the same file, but a stale build must not
        // advertise sign-in from nothing.
        val status = CloudSyncAvailability(configured = false, signInReady = true).status()
        assertEquals(CloudSyncState.NOT_CONFIGURED, status.state)
    }

    @Test
    fun `developer error becomes the actionable message, never a raw API exception`() {
        val message = CloudSyncMessages.forSignInError(10)
        assertEquals(CloudSyncMessages.SIGN_IN_NOT_REGISTERED, message)
        assertEquals(CloudSyncMessages.SIGN_IN_NOT_REGISTERED, CloudSyncMessages.forSignInError(12500))
        assertFalse(message.contains("ApiException"))
        assertFalse(message.contains("10"))
    }

    @Test
    fun `other sign-in failures stay friendly and keep the code for support`() {
        assertTrue(CloudSyncMessages.forSignInError(7).contains("code 7"))
        assertTrue(CloudSyncMessages.forSignInError(8).contains("temporarily unavailable"))
        assertTrue(CloudSyncMessages.forSignInError(null).contains("did not complete"))
    }

    @Test
    fun `a sync failure reads like a sentence`() {
        assertTrue(CloudSyncMessages.forSyncError(null).startsWith("Cloud sync could not reach"))
        assertTrue(CloudSyncMessages.forSyncError("offline").endsWith("offline"))
    }

    @Test
    fun `the flags come from the build, not from a runtime probe`() {
        // This checkout has no secrets/google-services.json, so both generated
        // constants are false and nothing here touches FirebaseApp.
        val availability = CloudSyncAvailability()
        assertEquals(BuildConfig.FIREBASE_CONFIGURED, availability.isConfigured())
        assertEquals(
            BuildConfig.FIREBASE_CONFIGURED && BuildConfig.FIREBASE_SIGN_IN_READY,
            availability.isSignInReady(),
        )
    }
}
