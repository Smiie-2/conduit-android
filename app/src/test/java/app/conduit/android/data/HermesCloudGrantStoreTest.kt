package app.conduit.android.data

import android.app.Application
import android.content.Context
import app.conduit.android.net.AuthMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The store that brings a sign-in back after a restart, over plain preferences. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HermesCloudGrantStoreTest {
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("credentials", Context.MODE_PRIVATE)

    @Test
    fun `an agent's grant survives a new store, and sign out removes its agent`() {
        val saved = Credentials(
            "https://furina.agents.test",
            AuthMode.Bearer("at", "", 4_100_000_000L, "hermes-cloud-agent", "agent-1", "agent-1"),
        )
        EncryptedCredentialStore(prefs).save(saved)

        assertEquals(saved, EncryptedCredentialStore(prefs).load())

        EncryptedCredentialStore(prefs).clear()
        assertFalse(prefs.contains("oauth_cloud_agent"))
    }
}
