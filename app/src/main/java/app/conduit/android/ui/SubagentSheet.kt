package app.conduit.android.ui

import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.People
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.conduit.android.data.formattingLocale
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.proto.Subagent
import app.conduit.android.proto.SubagentLine
import app.conduit.android.proto.SubagentStatus
import app.conduit.android.proto.SubagentTail
import app.conduit.android.ui.theme.ConduitChatCard
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitDropdownMenu
import app.conduit.android.ui.theme.ConduitEmptyState
import app.conduit.android.ui.theme.ConduitSheetHeader
import app.conduit.android.ui.theme.conduitMenuItemColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val ROSTER_POLL_MS = 15_000L
private const val TAIL_POLL_MS = 2_000L

/**
 * The delegate agents' place above the composer: the waiting line once the chat's own turn has
 * ended, their sheet, and the roster read while the chat is on screen ([visible]).
 */
@Composable
fun SubagentDock(
    controls: Subagents,
    busy: Boolean,
    visible: Boolean,
    open: Boolean,
    onOpenChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val agents by controls.agents.collectAsStateWithLifecycle()
    val active = agents.count { it.status.active }
    // Read at each turn edge, then now and then while a turn may start agents or the chat waits on them.
    LaunchedEffect(controls, visible, busy, active > 0) {
        if (!visible) return@LaunchedEffect
        controls.refresh()
        while (busy || active > 0) {
            delay(ROSTER_POLL_MS)
            controls.refresh()
        }
    }
    if (!busy && active > 0) WaitingLine(active, { onOpenChange(true) }, modifier)
    if (open) SubagentSheet(controls, agents) { onOpenChange(false) }
}

/** The composer's count of queued and running agents, which opens their sheet. */
@Composable
fun ComposerAgentsButton(count: Int, onClick: () -> Unit) {
    val label = trf("Delegate agents, %s active", count)
    Row(
        modifier = Modifier
            .clickable(onClick = onClick)
            .defaultMinSize(44.dp, 44.dp)
            .padding(horizontal = 4.dp)
            .semantics(mergeDescendants = true) { contentDescription = label },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(Icons.Rounded.People, contentDescription = null, tint = ConduitColors.Accent, modifier = Modifier.size(18.dp))
        Text(" $count", style = MaterialTheme.typography.labelMedium.tabularNumbers(), color = ConduitColors.Accent)
    }
}

@Composable
private fun WaitingLine(count: Int, onClick: () -> Unit, modifier: Modifier) {
    ConduitChatCard(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClickLabel = tr("Shows the delegate agents"), onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    trf("Waiting for %s background agents", count),
                    style = MaterialTheme.typography.bodyMedium,
                    color = ConduitColors.TextPrimary,
                )
                Note(tr("Will resume when that work finishes"))
            }
            Icon(Icons.Rounded.People, contentDescription = null, tint = ConduitColors.Accent, modifier = Modifier.size(18.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SubagentSheet(controls: Subagents, agents: List<Subagent>, onDismiss: () -> Unit) {
    var output by rememberSaveable { mutableStateOf<String?>(null) }
    var refreshing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(controls) { controls.refresh() }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ConduitColors.Background,
        dragHandle = null,
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = 640.dp).navigationBarsPadding()) {
            val shown = agents.firstOrNull { it.id == output }
            if (shown != null) {
                LiveOutput(controls, shown) { output = null }
                return@Column
            }
            val active = agents.count { it.status.active }
            ConduitSheetHeader(
                title = tr("Delegate agents"),
                subtitle = if (active == 0) tr("Latest delegation activity") else trf("%s working now", active),
                onDismiss = onDismiss,
            )
            PullToRefreshBox(
                isRefreshing = refreshing,
                onRefresh = {
                    scope.launch {
                        refreshing = true
                        controls.refresh()
                        refreshing = false
                    }
                },
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (agents.isEmpty()) {
                        item {
                            ConduitEmptyState(
                                icon = Icons.Rounded.People,
                                title = tr("No delegate agents"),
                                description = tr("Delegate activity for this conversation will appear here."),
                                modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                            )
                        }
                    }
                    items(agents, key = { it.id }) { agent -> AgentCard(controls, agent) { output = agent.id } }
                }
            }
        }
    }
}

@Composable
private fun AgentCard(controls: Subagents, agent: Subagent, onOutput: () -> Unit) {
    val cards by controls.cards.collectAsStateWithLifecycle()
    val card = cards[agent.id] ?: Subagents.Card()
    var expanded by rememberSaveable { mutableStateOf(true) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    if (agent.status == SubagentStatus.Running && agent.startedAt != null) {
        LaunchedEffect(agent.id) {
            while (true) {
                now = System.currentTimeMillis()
                delay(1_000)
            }
        }
    }
    fun subtitle(spoken: Boolean) = listOfNotNull(
        agent.model,
        agent.tool,
        statusLabel(agent.status),
        elapsedText(agent.elapsed(now), spoken),
    ).joinToString(" · ")
    val color = statusColor(agent.status)
    val state = if (expanded) tr("Expanded") else tr("Collapsed")

    ConduitChatCard(tint = color) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 44.dp)
                        .clickable { expanded = !expanded }
                        .semantics { stateDescription = state },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(Modifier.size(9.dp).background(color, CircleShape))
                    Column(Modifier.weight(1f)) {
                        Text(
                            agent.goal.ifEmpty { tr("Delegate agent") },
                            style = MaterialTheme.typography.titleSmall,
                            color = ConduitColors.TextPrimary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val spoken = subtitle(spoken = true)
                        Text(
                            subtitle(spoken = false),
                            style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                            color = ConduitColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.semantics { contentDescription = spoken },
                        )
                    }
                    Icon(
                        if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                        contentDescription = null,
                        tint = ConduitColors.TextSecondary,
                    )
                }
                // Always composed: an open dialog and its text outlast the agent.
                AgentActions(controls, agent, card, onOutput)
            }
            card.note?.let { Note(it, if (card.failed) ConduitColors.Destructive else ConduitColors.TextSecondary) }
            if (expanded) {
                if (agent.lines.isEmpty()) {
                    Note(
                        agent.summary
                            ?: if (agent.status.active) tr("Waiting for activity…") else tr("No stream output returned."),
                    )
                } else {
                    StreamLines(agent.lines.takeLast(10))
                }
            }
        }
    }
}

@Composable
private fun AgentActions(controls: Subagents, agent: Subagent, card: Subagents.Card, onOutput: () -> Unit) {
    val id = agent.id
    var menu by remember { mutableStateOf(false) }
    var steering by rememberSaveable { mutableStateOf(false) }
    var stopping by rememberSaveable { mutableStateOf(false) }
    Box {
        if (card.working) {
            CircularProgressIndicator(Modifier.padding(12.dp).size(20.dp), color = ConduitColors.Accent, strokeWidth = 2.dp)
        } else if (agent.controllable) {
            IconButton(onClick = { menu = true }) {
                Icon(Icons.Rounded.MoreHoriz, contentDescription = tr("Agent actions"), tint = ConduitColors.TextSecondary)
            }
        }
        ConduitDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            fun pick(then: () -> Unit) = { menu = false; then() }
            DropdownMenuItem(text = { Text(tr("Steer…")) }, colors = conduitMenuItemColors(), onClick = pick { steering = true })
            DropdownMenuItem(text = { Text(tr("Live output")) }, colors = conduitMenuItemColors(), onClick = pick(onOutput))
            DropdownMenuItem(
                text = { Text(tr("Stop agent")) },
                colors = conduitMenuItemColors(destructive = true),
                onClick = pick { stopping = true },
            )
        }
    }
    if (steering) {
        var text by rememberSaveable { mutableStateOf(card.draft) }
        fun cancel() {
            steering = false
            controls.dropDraft(id)
        }
        AlertDialog(
            onDismissRequest = ::cancel,
            title = { Text(tr("Steer this agent")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(tr("The agent reads this at its next step."))
                    OutlinedTextField(text, { text = it }, placeholder = { Text(tr("What should it do differently?")) })
                }
            },
            confirmButton = {
                TextButton(enabled = text.isNotBlank(), onClick = { steering = false; controls.steer(id, text) }) {
                    Text(tr("Send"))
                }
            },
            dismissButton = { TextButton(onClick = ::cancel) { Text(tr("Cancel")) } },
        )
    }
    if (stopping) {
        AlertDialog(
            onDismissRequest = { stopping = false },
            title = { Text(tr("Stop this agent?")) },
            text = { Text(tr("The agent stops where it is. The chat carries on without its result.")) },
            confirmButton = {
                TextButton(onClick = { stopping = false; controls.stop(id) }) {
                    Text(tr("Stop agent"), color = ConduitColors.Destructive)
                }
            },
            dismissButton = { TextButton(onClick = { stopping = false }) { Text(tr("Cancel")) } },
        )
    }
}

/** An agent's live output as text, read every two seconds while it runs. */
@Composable
private fun LiveOutput(controls: Subagents, agent: Subagent, onDone: () -> Unit) {
    var tail by remember(agent.id) { mutableStateOf<SubagentTail?>(null) }
    var loaded by remember(agent.id) { mutableStateOf(false) }
    var failed by remember(agent.id) { mutableStateOf(false) }
    val running by rememberUpdatedState(agent.status.active)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(agent.id, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                // Asked before the read: an agent that ends during it gets one more.
                val again = running
                val next = controls.tail(agent.id)
                failed = next == null
                if (next != null) tail = next
                loaded = true
                if (!again) break
                delay(TAIL_POLL_MS)
            }
        }
    }
    val scroll = rememberScrollState()
    var following by remember { mutableStateOf(true) }
    val dragged by scroll.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(dragged) { if (dragged) following = false }
    LaunchedEffect(following, scroll.maxValue) { if (following) scroll.scrollTo(scroll.maxValue) }
    BackHandler(onBack = onDone)

    ConduitSheetHeader(title = agent.goal.ifEmpty { tr("Delegate agent") })
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        if (!following) {
            val latest = tr("Jump to latest activity")
            TextButton(onClick = { following = true }, modifier = Modifier.semantics { contentDescription = latest }) {
                Text(tr("Latest"))
            }
        }
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onDone) { Text(tr("Done")) }
    }
    val text = tail?.takeIf { it.available }?.text.orEmpty()
    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(scroll).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when {
            text.isNotEmpty() -> {
                if (tail?.truncated == true) Note(tr("Showing the latest output only."))
                SelectionContainer {
                    Text(
                        text,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = ConduitColors.TextPrimary,
                    )
                }
            }
            agent.lines.isNotEmpty() -> {
                if (loaded) Note(tr("Hermes didn't send this agent's full output, so this is its recent activity."))
                SelectionContainer { Column { StreamLines(agent.lines) } }
            }
            !loaded -> CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally), color = ConduitColors.Accent)
            else -> ConduitEmptyState(
                icon = Icons.Rounded.People,
                title = if (failed) tr("Couldn't load output") else tr("No output yet"),
                description = if (failed) {
                    tr("Hermes didn't send this agent's output.")
                } else {
                    tr("Output appears here once the agent writes some.")
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun StreamLines(lines: List<SubagentLine>) {
    lines.forEach { line ->
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (line.tool) "›" else "•", color = if (line.error) ConduitColors.Destructive else ConduitColors.Accent)
            Note(line.text, if (line.error) ConduitColors.Destructive else ConduitColors.TextSecondary)
        }
    }
}

@Composable
private fun Note(text: String, color: Color = ConduitColors.TextSecondary) =
    Text(text, style = MaterialTheme.typography.bodySmall, color = color)

private fun statusLabel(status: SubagentStatus) = when (status) {
    SubagentStatus.Queued -> tr("Queued")
    SubagentStatus.Running -> tr("Running")
    SubagentStatus.Completed -> tr("Completed")
    SubagentStatus.Failed -> tr("Failed")
    SubagentStatus.Interrupted -> tr("Interrupted")
}

@Composable
private fun statusColor(status: SubagentStatus) = when (status) {
    SubagentStatus.Queued -> ConduitColors.Attention
    SubagentStatus.Running -> ConduitColors.Accent
    SubagentStatus.Completed -> ConduitColors.Success
    SubagentStatus.Failed -> ConduitColors.Destructive
    SubagentStatus.Interrupted -> ConduitColors.TextSecondary
}

/** "1m 5s", or in words for TalkBack; null under a second. */
private fun elapsedText(seconds: Long?, spoken: Boolean): String? {
    if (seconds == null || seconds < 1) return null
    val units = listOf(
        Measure(seconds / 3600, MeasureUnit.HOUR),
        Measure(seconds / 60 % 60, MeasureUnit.MINUTE),
        Measure(seconds % 60, MeasureUnit.SECOND),
    ).filter { it.number.toLong() > 0 }
    val width = if (spoken) MeasureFormat.FormatWidth.WIDE else MeasureFormat.FormatWidth.NARROW
    return MeasureFormat.getInstance(formattingLocale(), width).formatMeasures(*units.toTypedArray())
}
