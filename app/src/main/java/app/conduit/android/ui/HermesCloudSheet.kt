package app.conduit.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.BrowserSignInRejectedException
import app.conduit.android.net.HermesCloud
import app.conduit.android.net.HermesCloudAgent
import app.conduit.android.net.HermesCloudError
import app.conduit.android.net.HermesCloudListing
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitSheetHeader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class HermesCloudSheetState(
    val listing: HermesCloudListing? = null,
    val loading: Boolean = false,
    val problem: String? = null,
    /** Set while the browser is open. */
    val authorizeUrl: String? = null,
)

/** What the Hermes Cloud sheet does; held by the sign-in view model, so it outlives the trip to the browser. */
class HermesCloudSheetModel(val cloud: HermesCloud, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow(HermesCloudSheetState())
    val state: StateFlow<HermesCloudSheetState> = mutable.asStateFlow()

    private var signIn: Job? = null
    private var codeReceived = false
    var browserLaunched = false
        private set

    fun signIn() {
        signIn?.cancel()
        codeReceived = false
        browserLaunched = false
        mutable.update { it.copy(problem = null) }
        signIn = scope.launch {
            try {
                val listing = cloud.signInWithBrowser(
                    open = { url -> mutable.update { it.copy(authorizeUrl = url) } },
                    onCode = {
                        codeReceived = true
                        mutable.update { it.copy(authorizeUrl = null, loading = true) }
                    },
                )
                mutable.update {
                    it.copy(listing = listing, problem = if (listing == null) tr("Browser sign-in timed out. Try again.") else null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                show(e)
            }
            mutable.update { it.copy(authorizeUrl = null, loading = false) }
        }
    }

    fun onBrowserLaunched() {
        browserLaunched = true
    }

    fun onBrowserLaunchFailed() {
        cancelSignIn()
        mutable.update { it.copy(problem = tr("No browser is available to sign in with.")) }
    }

    /** Back in the app with no code: the browser was closed. */
    fun onHostResumed() {
        if (browserLaunched && !codeReceived) cancelSignIn()
    }

    private fun cancelSignIn() {
        signIn?.cancel()
        signIn = null
        browserLaunched = false
        mutable.update { it.copy(authorizeUrl = null, loading = false) }
    }

    /** Lists the agents, when signed in. */
    fun load() {
        if (!cloud.signedIn.value || state.value.loading) return
        mutable.update { it.copy(loading = true) }
        scope.launch {
            try {
                val listing = cloud.listAgents()
                mutable.update { it.copy(listing = listing, problem = null) }
            } catch (e: HermesCloudError) {
                if (e == HermesCloudError.SignInEnded) mutable.update { it.copy(listing = null) }
                show(e)
            }
            mutable.update { it.copy(loading = false) }
        }
    }

    /** An answer that a sign-out overtook is shown as nothing. */
    private fun show(e: Exception) {
        if (e == HermesCloudError.Cancelled) return
        val problem = when (e) {
            is HermesCloudError -> e.message
            is BrowserSignInRejectedException -> tr("The identity provider did not complete sign-in.")
            else -> tr("Please try again.")
        }
        mutable.update { it.copy(problem = problem) }
    }

    fun signOut() {
        cloud.signOut()
        close()
    }

    /** The sheet closed: a sign-in under way ends with it. */
    fun close() {
        cancelSignIn()
        mutable.value = HermesCloudSheetState()
    }
}

/** The portal sign-in, then this account's agents (iOS `HermesCloudSheet`). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HermesCloudSheet(model: HermesCloudSheetModel, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val state by model.state.collectAsStateWithLifecycle()
    val signedIn by model.cloud.signedIn.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { model.load() }

    val context = LocalContext.current
    LaunchedEffect(state.authorizeUrl) {
        val url = state.authorizeUrl ?: return@LaunchedEffect
        if (model.browserLaunched) return@LaunchedEffect
        if (openInBrowserTab(context, url)) model.onBrowserLaunched() else model.onBrowserLaunchFailed()
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) model.onHostResumed()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ConduitColors.Background,
    ) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            ConduitSheetHeader(title = tr("Hermes Cloud"), onDismiss = onDismiss)
            HermesCloudSheetContent(signedIn, state, model::signIn, model::load, model::signOut, onPick)
        }
    }
}

@Composable
internal fun HermesCloudSheetContent(
    signedIn: Boolean,
    state: HermesCloudSheetState,
    onSignIn: () -> Unit,
    onCheckAgain: () -> Unit,
    onSignOut: () -> Unit,
    onPick: (String) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (signedIn) {
            val team = state.listing?.team
            Secondary(
                if (team != null) trf("Your agents on Hermes Cloud, in %s.", team) else tr("Your agents on Hermes Cloud."),
            )
            val agents = state.listing?.agents
            if (agents?.isEmpty() == true) {
                Secondary(tr("This account has no agents on Hermes Cloud yet. Make one in Nous Portal, then check again."))
            }
            agents?.forEach { AgentRow(it, onPick) }
        } else {
            Secondary(
                tr("Sign in with your Nous account once, and Conduit lists the agents Hermes Cloud runs for you. Pick one to connect, with no address to type."),
            )
        }
        if (state.loading) CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally), color = ConduitColors.Accent)
        if (signedIn) {
            ConduitAccentButton(
                label = tr("Check again"),
                onClick = onCheckAgain,
                enabled = !state.loading,
                style = AccentButtonStyle.TONAL,
                modifier = Modifier.fillMaxWidth(),
            )
            ConduitAccentButton(
                label = tr("Sign out of Hermes Cloud"),
                onClick = onSignOut,
                style = AccentButtonStyle.DESTRUCTIVE,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            ConduitAccentButton(
                label = tr("Sign in with Nous Portal"),
                onClick = onSignIn,
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        state.problem?.let { Text(it, color = ConduitColors.Destructive, style = MaterialTheme.typography.bodyMedium) }
    }
}

@Composable
private fun Secondary(text: String) {
    Text(text, color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun AgentRow(agent: HermesCloudAgent, onPick: (String) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = agent.url != null, role = Role.Button) { agent.url?.let(onPick) }
            .heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.Cloud, contentDescription = null, tint = ConduitColors.Accent)
        Column(Modifier.weight(1f)) {
            Text(agent.name, color = ConduitColors.TextPrimary, style = MaterialTheme.typography.bodyLarge)
            agent.stateText?.let { Secondary(it) }
        }
        if (agent.url != null) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = ConduitColors.TextSecondary)
        }
    }
}
