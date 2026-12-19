package com.kaorios.patcher.ui.screen.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.kaorios.patcher.BuildConfig
import com.kaorios.patcher.R
import com.kaorios.patcher.data.settings.EditorPrefs
import com.kaorios.patcher.domain.actions.KaoriosPayloadAssets
import com.kaorios.patcher.mcp.McpServerController
import com.kaorios.patcher.mcp.McpSetupHelper
import kotlinx.coroutines.launch

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snapshot by remember { EditorPrefs.flow(ctx) }.collectAsState(initial = EditorPrefs.Snapshot())

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cd_back))
                    }
                }
            )
        }
    ) { inner ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(inner)
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            Text(
                stringResource(R.string.settings_section_display),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.size(8.dp))

            Text(
                stringResource(R.string.settings_font_size_fmt, snapshot.fontSize.toInt()),
                style = MaterialTheme.typography.bodyMedium
            )
            Slider(
                value = snapshot.fontSize,
                onValueChange = { v ->
                    scope.launch { EditorPrefs.update(ctx) { copy(fontSize = v) } }
                },
                valueRange = 10f..28f,
                steps = 17
            )

            SwitchRow(
                label = stringResource(R.string.settings_word_wrap),
                checked = snapshot.wordWrap,
                onChanged = { v -> scope.launch { EditorPrefs.update(ctx) { copy(wordWrap = v) } } }
            )
            SwitchRow(
                label = stringResource(R.string.settings_line_number),
                checked = snapshot.lineNumber,
                onChanged = { v -> scope.launch { EditorPrefs.update(ctx) { copy(lineNumber = v) } } }
            )
            SwitchRow(
                label = stringResource(R.string.settings_tab_indent),
                checked = snapshot.tabIndent,
                onChanged = { v -> scope.launch { EditorPrefs.update(ctx) { copy(tabIndent = v) } } }
            )

            Spacer(Modifier.size(16.dp))
            Text(
                stringResource(R.string.settings_section_behavior),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.size(8.dp))
            SwitchRow(
                label = stringResource(R.string.settings_auto_save),
                checked = snapshot.autoSave,
                onChanged = { v -> scope.launch { EditorPrefs.update(ctx) { copy(autoSave = v) } } }
            )
            SwitchRow(
                label = stringResource(R.string.settings_include_toolbox_apk),
                checked = snapshot.includeToolboxApk,
                onChanged = { v -> scope.launch { EditorPrefs.update(ctx) { copy(includeToolboxApk = v) } } }
            )

            Spacer(Modifier.size(16.dp))
            Text(
                stringResource(R.string.settings_section_theme),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.size(8.dp))
            val themeKeys = listOf("system", "dark", "light")
            val themeLabels = listOf(
                stringResource(R.string.settings_theme_system),
                stringResource(R.string.settings_theme_dark),
                stringResource(R.string.settings_theme_light)
            )
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                themeKeys.forEachIndexed { idx, key ->
                    SegmentedButton(
                        selected = snapshot.themeOverride == key,
                        onClick = {
                            scope.launch { EditorPrefs.update(ctx) { copy(themeOverride = key) } }
                        },
                        shape = SegmentedButtonDefaults.itemShape(index = idx, count = themeKeys.size)
                    ) { Text(themeLabels[idx]) }
                }
            }

            Spacer(Modifier.size(20.dp))
            HorizontalDivider()
            Spacer(Modifier.size(16.dp))

            val mcpState by McpServerController.state.collectAsState()
            val clipboard = LocalClipboardManager.current
            var portText by remember(snapshot.mcpPort) { mutableStateOf(snapshot.mcpPort.toString()) }
            var tokenText by remember(snapshot.mcpToken) { mutableStateOf(snapshot.mcpToken) }

            Text(
                stringResource(R.string.mcp_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.size(8.dp))

            SwitchRow(
                label = stringResource(R.string.mcp_enable_switch),
                checked = mcpState.running,
                onChanged = { on ->
                    val parsedPort = portText.toIntOrNull()?.coerceIn(1024, 65535) ?: snapshot.mcpPort
                    scope.launch {
                        EditorPrefs.update(ctx) {
                            copy(mcpEnabled = on, mcpPort = parsedPort, mcpToken = tokenText.trim())
                        }
                        if (on) McpServerController.start(ctx, parsedPort, snapshot.mcpLanAccess, tokenText.trim())
                        else McpServerController.stop(ctx)
                    }
                }
            )
            SwitchRow(
                label = stringResource(R.string.mcp_lan_switch),
                checked = snapshot.mcpLanAccess,
                onChanged = { lan ->
                    val parsedPort = portText.toIntOrNull()?.coerceIn(1024, 65535) ?: snapshot.mcpPort
                    scope.launch {
                        EditorPrefs.update(ctx) { copy(mcpLanAccess = lan, mcpPort = parsedPort) }
                        if (mcpState.running) {
                            McpServerController.start(ctx, parsedPort, lan, tokenText.trim())
                        }
                    }
                }
            )

            Row(Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter { ch -> ch.isDigit() }.take(5) },
                    label = { Text(stringResource(R.string.mcp_port_label)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(0.45f)
                )
                Spacer(Modifier.size(8.dp))
                OutlinedTextField(
                    value = tokenText,
                    onValueChange = { tokenText = it },
                    label = { Text(stringResource(R.string.mcp_token_label)) },
                    singleLine = true,
                    modifier = Modifier.weight(0.55f)
                )
            }

            Spacer(Modifier.size(8.dp))
            val endpointUrl = mcpState.lanUrl ?: mcpState.localUrl
            Text(
                text = if (mcpState.running) stringResource(R.string.mcp_subtitle_running_fmt, endpointUrl)
                else stringResource(R.string.mcp_subtitle_stopped),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = if (mcpState.running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
            mcpState.error?.let { err ->
                Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (mcpState.requestsHandled > 0) {
                Text(
                    stringResource(R.string.mcp_stats_fmt, mcpState.requestsHandled),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(Modifier.size(8.dp))
            Row(Modifier.fillMaxWidth()) {
                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val prompt = McpSetupHelper.buildAgentPrompt(endpointUrl, mcpState.localUrl, tokenText)
                        clipboard.setText(AnnotatedString(prompt))
                        Toast.makeText(ctx, ctx.getString(R.string.mcp_copied_cli_toast), Toast.LENGTH_SHORT).show()
                    }
                ) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(6.dp))
                    Text(stringResource(R.string.mcp_copy_cli), maxLines = 1)
                }
                Spacer(Modifier.size(8.dp))
                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val snippet = McpSetupHelper.buildJsonConfig(endpointUrl, tokenText)
                        clipboard.setText(AnnotatedString(snippet))
                        Toast.makeText(ctx, ctx.getString(R.string.mcp_copied_toast), Toast.LENGTH_SHORT).show()
                    }
                ) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(6.dp))
                    Text(stringResource(R.string.mcp_copy_config), maxLines = 1)
                }
            }

            Spacer(Modifier.size(20.dp))
            HorizontalDivider()
            Spacer(Modifier.size(16.dp))

            Text(
                stringResource(R.string.settings_section_log_paste),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.size(4.dp))
            Text(
                stringResource(R.string.settings_log_paste_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.size(8.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)
            ) {
                listOf(
                    "auto" to stringResource(R.string.settings_log_paste_auto),
                    "nullpaste" to stringResource(R.string.settings_log_paste_nullpaste),
                    "pasteguru" to stringResource(R.string.settings_log_paste_pasteguru)
                ).forEach { (id, label) ->
                    val selected = snapshot.logPasteProvider == id
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        colors = if (selected) {
                            androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        } else {
                            androidx.compose.material3.ButtonDefaults.outlinedButtonColors()
                        },
                        onClick = {
                            scope.launch { EditorPrefs.update(ctx) { copy(logPasteProvider = id) } }
                        }
                    ) {
                        Text(label, maxLines = 1)
                    }
                }
            }

            Spacer(Modifier.size(20.dp))
            HorizontalDivider()
            Spacer(Modifier.size(16.dp))

            Text(
                stringResource(R.string.settings_section_about),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.size(8.dp))
            Text(
                stringResource(R.string.settings_about_app_fmt, BuildConfig.VERSION_NAME),
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
            )
            Spacer(Modifier.size(4.dp))
            Text(
                stringResource(
                    R.string.settings_about_payload_fmt,
                    KaoriosPayloadAssets.OFFLINE_TAG,
                    KaoriosPayloadAssets.OFFLINE_FRAMEWORK_COMMIT
                ),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChanged: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChanged)
    }
}
