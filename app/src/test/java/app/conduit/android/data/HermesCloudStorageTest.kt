package app.conduit.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The Keystore isn't there in a unit test, so the wiring that keeps the portal's tokens safe is read. */
class HermesCloudStorageTest {
    @Test
    fun `the portal sign-in is kept in an encrypted file`() {
        val app = File("src/main/java/app/conduit/android/ConduitApp.kt").readText()
        assertTrue("""HermesCloud.shared = HermesCloud({ EncryptedRegistryStorage(this, "conduit_cloud") })""" in app)
    }

    @Test
    fun `that file is left out of backups and device transfers`() {
        val rules = File("src/main/res/xml/data_extraction_rules.xml").readText()
        assertEquals(2, Regex("""path="conduit_cloud\.xml"""").findAll(rules).count())
    }
}
