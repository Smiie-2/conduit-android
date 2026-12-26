package app.conduit.android.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.conduit.android.data.AppStrings
import app.conduit.android.net.HermesCloud
import app.conduit.android.net.HermesCloudAgent
import app.conduit.android.net.HermesCloudListing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException
import java.net.Socket
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class HermesCloudSheetUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Before
    @After
    fun resetStrings() {
        AppStrings.resolver = null
    }

    private val picked = mutableListOf<String>()
    private var signIns = 0

    private fun show(signedIn: Boolean, state: HermesCloudSheetState) = composeRule.setContent {
        MaterialTheme {
            HermesCloudSheetContent(signedIn, state, { signIns++ }, {}, {}, { picked += it })
        }
    }

    private fun text(text: String) = composeRule.onNodeWithText(text, substring = true)

    @Test
    fun `coming back from the browser with no code ends the sign-in and its listener`() {
        val model = HermesCloudSheetModel(HermesCloud(), CoroutineScope(Dispatchers.Unconfined))
        model.signIn()
        val redirect = model.state.value.authorizeUrl!!.toHttpUrl().queryParameter("redirect_uri")!!.toHttpUrl()
        model.onHostResumed()
        assertNotNull("not before the browser opened", model.state.value.authorizeUrl)

        model.onBrowserLaunched()
        model.onHostResumed()

        assertNull(model.state.value.authorizeUrl)
        assertNull(model.state.value.problem)
        assertThrows(IOException::class.java) { Socket("127.0.0.1", redirect.port).close() }
    }

    @Test
    fun `signed out, it offers the portal sign-in`() {
        show(signedIn = false, HermesCloudSheetState(problem = "Please try again."))

        text("Sign in with your Nous account once").assertIsDisplayed()
        text("Please try again.").assertIsDisplayed()
        text("Sign in with Nous Portal").performClick()
        assertEquals(1, signIns)
    }

    @Test
    fun `signed in, it lists the agents and only one with an address can be picked`() {
        val agents = listOf(
            HermesCloudAgent("a", "Furina", "RUNNING", "https://furina.agents.test", false),
            HermesCloudAgent("b", "Neuvillette", "PROVISIONING", null, false),
        )
        show(signedIn = true, HermesCloudSheetState(listing = HermesCloudListing("Teyvat", agents)))

        text("Your agents on Hermes Cloud, in Teyvat.").assertIsDisplayed()
        text("This agent has no dashboard to open yet.").assertIsDisplayed()
        text("Neuvillette").assertIsNotEnabled()
        text("Furina").assertIsEnabled().performClick()
        assertEquals(listOf("https://furina.agents.test"), picked)
        text("Check again").assertIsDisplayed()
        text("Sign out of Hermes Cloud").assertIsDisplayed()
    }

    @Test
    fun `an account with no agents says where to make one`() {
        show(signedIn = true, HermesCloudSheetState(listing = HermesCloudListing(null, emptyList())))

        text("Your agents on Hermes Cloud.").assertIsDisplayed()
        text("This account has no agents on Hermes Cloud yet.").assertIsDisplayed()
    }
}
