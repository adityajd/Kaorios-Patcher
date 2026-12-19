package com.kaorios.patcher.ui.screen.mode

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.automirrored.filled.Assignment
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Inventory2
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.kaorios.patcher.R
import com.kaorios.patcher.data.settings.EditorPrefs
import com.kaorios.patcher.domain.model.WorkMode
import com.kaorios.patcher.mcp.McpServerController
import com.kaorios.patcher.mcp.McpSetupHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun ModeSelectScreen(
    onPickMode: (WorkMode) -> Unit,
    onOpenLog: () -> Unit,
    onOpenSettings: () -> Unit
) {
    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Text(
                        stringResource(R.string.mode_select_top_title),
                        fontWeight = FontWeight.SemiBold
                    )
                },
                actions = {
                    IconButton(onClick = onOpenLog) {
                        Icon(Icons.AutoMirrored.Filled.Article, contentDescription = stringResource(R.string.cd_log))
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Filled.Settings, contentDescription = stringResource(R.string.cd_settings))
                    }
                },
                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner)
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = stringResource(R.string.mode_select_heading),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = stringResource(R.string.mode_select_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(4.dp))

            val ctx = LocalContext.current
            val scope = rememberCoroutineScope()
            val clipboard = LocalClipboardManager.current
            val prefs by remember { EditorPrefs.flow(ctx) }.collectAsState(initial = EditorPrefs.Snapshot())
            val mcpState by McpServerController.state.collectAsState()

            ModeCard(
                title = stringResource(R.string.mode_kaorios_title),
                desc = stringResource(R.string.mode_kaorios_desc),
                icon = Icons.Filled.Memory,
                tint = MaterialTheme.colorScheme.primary,
                onClick = { onPickMode(WorkMode.KAORIOS_PATCHER) }
            )
            ModeCard(
                title = stringResource(R.string.mode_other_title),
                desc = stringResource(R.string.mode_other_desc),
                icon = Icons.Filled.Inventory2,
                tint = MaterialTheme.colorScheme.secondary,
                onClick = { onPickMode(WorkMode.OTHER_JAR) }
            )

            ElevatedCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onOpenSettings() }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.16f),
                        shape = CircleShape,
                        modifier = Modifier.size(40.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Filled.Hub, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary)
                        }
                    }
                    Spacer(Modifier.size(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.mcp_title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        val endpoint = mcpState.lanUrl ?: mcpState.localUrl
                        Text(
                            text = if (mcpState.running) stringResource(R.string.mcp_subtitle_running_fmt, endpoint)
                            else stringResource(R.string.mcp_subtitle_stopped),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (mcpState.running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    val localEndpoint = "http://127.0.0.1:${prefs.mcpPort}/mcp"
                    val lanEndpoint by produceState<String?>(
                        initialValue = null,
                        key1 = prefs.mcpLanAccess,
                        key2 = prefs.mcpPort
                    ) {
                        value = if (prefs.mcpLanAccess) {
                            withContext(Dispatchers.IO) {
                                McpServerController.detectLanIp()?.let { "http://$it:${prefs.mcpPort}/mcp" }
                            }
                        } else {
                            null
                        }
                    }
                    val activeEndpoint = mcpState.lanUrl ?: lanEndpoint ?: localEndpoint
                    IconButton(onClick = {
                        clipboard.setText(
                            AnnotatedString(
                                McpSetupHelper.buildAgentPrompt(activeEndpoint, localEndpoint, prefs.mcpToken)
                            )
                        )
                        Toast.makeText(ctx, ctx.getString(R.string.mcp_copied_cli_toast), Toast.LENGTH_SHORT).show()
                    }) {
                        Icon(
                            Icons.Filled.ContentCopy,
                            contentDescription = stringResource(R.string.cd_copy_mcp_setup),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                    Switch(
                        checked = mcpState.running,
                        onCheckedChange = { on ->
                            scope.launch {
                                EditorPrefs.update(ctx) { copy(mcpEnabled = on) }
                                if (on) McpServerController.start(ctx, prefs.mcpPort, prefs.mcpLanAccess, prefs.mcpToken)
                                else McpServerController.stop(ctx)
                            }
                        }
                    )
                }
            }

            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.AutoMirrored.Filled.Assignment,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.size(8.dp))
                Text(
                    stringResource(R.string.mode_permission_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ModeCard(
    title: String,
    desc: String,
    icon: ImageVector,
    tint: Color,
    onClick: () -> Unit
) {
    ElevatedCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                color = tint.copy(alpha = 0.16f),
                shape = CircleShape,
                modifier = Modifier.size(48.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(icon, contentDescription = null, tint = tint)
                }
            }
            Spacer(Modifier.size(16.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null)
        }
    }
}
