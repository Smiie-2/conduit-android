package app.conduit.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowCircleDown
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.conduit.android.data.GatewayRestartState
import app.conduit.android.data.GatewayStage
import app.conduit.android.data.HermesUpdateCheck
import app.conduit.android.data.HermesUpdateState
import app.conduit.android.data.HermesUpdateStep
import app.conduit.android.data.HostMaintenance
import app.conduit.android.data.UpdatedElsewhere
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConfirmationDialog
import app.conduit.android.ui.theme.SettingsInfoRow

/** Restart Gateway under Reconnect, with how the restart is going (iOS `GatewayRestartViews.swift`). */
@Composable
internal fun GatewayRestartControls(maintenance: HostMaintenance, server: String) {
    val state by maintenance.restart.collectAsState()
    val update by maintenance.update.collectAsState()
    var confirming by remember(server) { mutableStateOf(false) }
    ConduitAccentButton(
        label = tr("Restart Gateway"),
        icon = Icons.Rounded.RestartAlt,
        style = AccentButtonStyle.TONAL,
        enabled = server.isNotBlank() && !state.inProgress && update !is HermesUpdateState.Updating,
        onClick = { confirming = true },
        modifier = Modifier.fillMaxWidth(),
    )
    GatewayRestartRow(state, maintenance::dismissRestart)
    Footnote(tr("Reconnect only reconnects Conduit. Restart Gateway restarts Hermes' gateway on your host."))
    if (confirming) {
        ConfirmationDialog(
            title = tr("Restart the gateway?"),
            message = tr("Hermes restarts its gateway process. Messaging channels, running sessions and any profiles that share this gateway reconnect once it's back."),
            confirmLabel = tr("Restart Gateway"),
            isDestructive = true,
            onConfirm = { confirming = false; maintenance.restartGateway() },
            onDismiss = { confirming = false },
        )
    }
}

@Composable
private fun GatewayRestartRow(state: GatewayRestartState, dismiss: () -> Unit) {
    when (state) {
        GatewayRestartState.Idle -> {}
        GatewayRestartState.Requesting -> StatusRow(tr("Asking Hermes to restart the gateway…"))
        is GatewayRestartState.Restarting -> StatusRow(
            when (state.stage) {
                GatewayStage.Draining -> tr("Letting running tasks finish…")
                GatewayStage.Stopping -> tr("Stopping the gateway…")
                GatewayStage.Starting -> tr("Starting the gateway…")
            },
            state.detail,
            logDetail = true,
        )
        is GatewayRestartState.Restarted -> StatusRow(
            tr("Gateway restarted"),
            state.sharedProfiles.takeIf { it.isNotEmpty() }?.let { trf("Profiles on this gateway: %s", it.joinToString(", ")) },
            Icons.Rounded.CheckCircle,
            ConduitColors.Success,
            onDismiss = dismiss,
        )
        is GatewayRestartState.Failed -> StatusRow(
            tr("Couldn't restart the gateway"), state.detail, Icons.Rounded.Warning, ConduitColors.Destructive,
            logDetail = true, onDismiss = dismiss,
        )
        GatewayRestartState.FailedToStart -> StatusRow(
            tr("The gateway didn't start"), tr("Run hermes gateway status on the host to see why."),
            Icons.Rounded.Warning, ConduitColors.Destructive, onDismiss = dismiss,
        )
        GatewayRestartState.NotBackYet -> StatusRow(
            tr("The gateway isn't back yet"),
            tr("It may still be finishing running tasks. Run hermes gateway status on the host to check."),
            Icons.Rounded.Schedule, ConduitColors.Attention, onDismiss = dismiss,
        )
        GatewayRestartState.Unsupported -> StatusRow(
            tr("This Hermes can't restart its gateway from Conduit"),
            tr("Update Hermes, or run hermes gateway restart on the host."),
            Icons.Rounded.Error, ConduitColors.Attention, onDismiss = dismiss,
        )
    }
}

/** The host's Hermes version, whether it's behind, and Update Hermes (iOS `HermesUpdateViews.swift`). */
@Composable
internal fun HermesUpdateCard(maintenance: HostMaintenance, server: String) {
    val state by maintenance.update.collectAsState()
    val restart by maintenance.restart.collectAsState()
    var confirming by remember(server) { mutableStateOf(false) }
    // The last check's answer, so the version stays shown while an update runs.
    var lastCheck by remember(server) { mutableStateOf<HermesUpdateCheck?>(null) }
    LaunchedEffect(server, state) {
        when (val now = state) {
            is HermesUpdateState.Checked -> lastCheck = now.check
            is HermesUpdateState.Updated -> lastCheck = now.version?.let { lastCheck?.copy(currentVersion = it) }
            else -> {}
        }
    }
    // Hermes answers from its cache, so opening the page is cheap; an update's outcome stays.
    LaunchedEffect(server) {
        when (maintenance.update.value) {
            HermesUpdateState.Idle, is HermesUpdateState.Checked, is HermesUpdateState.CheckFailed -> maintenance.checkUpdate(force = false)
            else -> {}
        }
    }
    val free = !state.inProgress && !restart.inProgress
    val check = (state as? HermesUpdateState.Checked)?.check
    val elsewhere = (check ?: lastCheck.takeIf { state is HermesUpdateState.Checking })?.updatedElsewhere != null

    ConduitSectionHeader(title = tr("Hermes"), horizontalPadding = 0.dp)
    ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            lastCheck?.currentVersion?.takeIf { it.isNotEmpty() }?.let { SettingsInfoRow(label = tr("Version"), value = it) }
            HermesUpdateRow(state)
            if (check?.canUpdateHere == true) {
                if (check.commits.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Footnote(tr("What's new"))
                        check.commits.take(6).forEach {
                            Text(
                                "• $it",
                                style = MaterialTheme.typography.bodySmall,
                                color = ConduitColors.TextSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                ConduitAccentButton(
                    label = tr("Update Hermes"),
                    icon = Icons.Rounded.ArrowCircleDown,
                    style = AccentButtonStyle.TONAL,
                    enabled = free,
                    onClick = { confirming = true },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            // An install updated outside the dashboard has nothing to check or run from here.
            if (!elsewhere) {
                ConduitAccentButton(
                    label = tr("Check for Updates"),
                    icon = Icons.Rounded.Refresh,
                    style = AccentButtonStyle.TONAL,
                    enabled = free,
                    onClick = { maintenance.checkUpdate(force = true) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Footnote(tr("Update Hermes runs hermes update on your host. Hermes restarts on the new version, and Conduit reconnects when it's back."))
            }
        }
    }
    if (confirming) {
        ConfirmationDialog(
            title = tr("Update Hermes on your host?"),
            message = listOfNotNull(
                tr("Hermes pulls the new version and restarts. Chats and messaging channels pause until it's back."),
                check?.rollbackTo?.let { trf("This host is newer than the %s release; updating moves it back to that release.", it) },
            ).joinToString("\n\n"),
            confirmLabel = tr("Update Hermes"),
            onConfirm = { confirming = false; maintenance.updateHermes() },
            onDismiss = { confirming = false },
        )
    }
}

@Composable
private fun HermesUpdateRow(state: HermesUpdateState) {
    when (state) {
        HermesUpdateState.Idle -> {}
        HermesUpdateState.Checking -> StatusRow(tr("Checking for updates…"))
        is HermesUpdateState.Checked -> CheckRow(state.check)
        is HermesUpdateState.Updating -> StatusRow(
            when (state.step) {
                HermesUpdateStep.Starting -> tr("Asking Hermes to update…")
                HermesUpdateStep.Updating -> tr("Updating Hermes…")
                HermesUpdateStep.Restarting -> tr("Hermes is restarting on the new version…")
            },
            state.detail,
            logDetail = true,
        )
        is HermesUpdateState.Updated -> StatusRow(
            state.version?.let { trf("Hermes updated to %s", it) } ?: tr("Hermes updated"),
            icon = Icons.Rounded.CheckCircle, tint = ConduitColors.Success,
        )
        is HermesUpdateState.Failed ->
            StatusRow(tr("Couldn't update Hermes"), state.detail, Icons.Rounded.Warning, ConduitColors.Destructive)
        is HermesUpdateState.CheckFailed ->
            StatusRow(tr("Couldn't check for updates"), state.detail, Icons.Rounded.Error, ConduitColors.Attention)
        is HermesUpdateState.Manual -> StatusRow(
            tr("Update Hermes on the host"), state.message, Icons.Rounded.Info, ConduitColors.Attention, command = state.command,
        )
        HermesUpdateState.NotBackYet -> StatusRow(
            tr("Hermes isn't back yet"),
            tr("The update may still be running. Check for updates again in a few minutes."),
            Icons.Rounded.Schedule, ConduitColors.Attention,
        )
        HermesUpdateState.Unsupported -> StatusRow(
            tr("This Hermes can't update from Conduit"), tr("Run hermes update on the host."),
            Icons.Rounded.Error, ConduitColors.Attention,
        )
    }
}

@Composable
private fun CheckRow(check: HermesUpdateCheck) {
    val elsewhere = check.updatedElsewhere
    val available = check.sourceVersion?.let { trf("Hermes %s is available", it) } ?: tr("An update is available")
    when {
        elsewhere is UpdatedElsewhere.Container -> StatusRow(
            tr("Updates are managed by the container"),
            if (elsewhere.example) tr("Update the container where it runs, for example with Docker Compose:")
            else tr("Pull the new image, then restart the container where it runs:"),
            Icons.Rounded.Info,
            command = elsewhere.command,
            copyable = true,
        )
        elsewhere == UpdatedElsewhere.Build -> StatusRow(
            tr("This build doesn't get updates"), tr("Ask whoever made it for a new build."), Icons.Rounded.Info,
        )
        check.canUpdateHere -> StatusRow(available, icon = Icons.Rounded.ArrowCircleDown, tint = ConduitColors.Accent)
        // An install this dashboard can't update in place.
        check.updateAvailable ->
            StatusRow(available, check.message, Icons.Rounded.Info, ConduitColors.Attention, command = check.updateCommand)
        check.behind == null && !check.canApply && check.updateCommand != null -> StatusRow(
            tr("Update Hermes on the host"), check.message, Icons.Rounded.Info, ConduitColors.Attention,
            command = check.updateCommand,
        )
        check.behind == null ->
            StatusRow(tr("Couldn't check for updates"), check.message, Icons.Rounded.Error, ConduitColors.Attention)
        else -> StatusRow(tr("Hermes is up to date"), check.message, Icons.Rounded.CheckCircle, ConduitColors.Success)
    }
}

/** One step or outcome. No [icon] means it's still going, and a spinner shows. */
@Composable
private fun StatusRow(
    title: String,
    detail: String? = null,
    icon: ImageVector? = null,
    tint: Color = ConduitColors.TextSecondary,
    logDetail: Boolean = false,
    command: String? = null,
    copyable: Boolean = false,
    onDismiss: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
        if (icon == null) {
            CircularProgressIndicator(Modifier.padding(top = 2.dp).size(16.dp), strokeWidth = 2.dp)
        } else {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = ConduitColors.TextPrimary,
                // TalkBack hears each step and outcome, not each new log line under it.
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (!detail.isNullOrEmpty()) {
                SelectionContainer {
                    Text(
                        detail,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = if (logDetail) FontFamily.Monospace else null,
                        color = ConduitColors.TextSecondary,
                    )
                }
            }
            if (command != null) {
                SelectionContainer {
                    Text(command, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = ConduitColors.TextPrimary)
                }
                if (copyable) {
                    TextButton(onClick = {
                        context.getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText("command", command))
                    }) { Text(tr("Copy")) }
                }
            }
        }
        if (onDismiss != null) {
            IconButton(onClick = onDismiss) {
                Icon(Icons.Rounded.Close, contentDescription = tr("Dismiss"), tint = ConduitColors.TextSecondary)
            }
        }
    }
}
