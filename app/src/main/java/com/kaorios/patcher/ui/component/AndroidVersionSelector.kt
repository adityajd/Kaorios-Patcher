package com.kaorios.patcher.ui.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.kaorios.patcher.R
import com.kaorios.patcher.domain.actions.AutoPatchPlan

/**
 * Compact 2×3 Android version selector (12–17).
 * Users only pick their Android version; all hooks, conflict cleanup, and build flags
 * are derived automatically by [AutoPatchPlan].
 */
@Composable
fun AndroidVersionSelector(
    selectedVersion: Int,
    detectedVersion: Int,
    detectedSdkInt: Int,
    enabled: Boolean = true,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val rows = AutoPatchPlan.SUPPORTED_ANDROID_VERSIONS.chunked(3)
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = stringResource(R.string.auto_patch_android_label),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold
        )
        rows.forEach { rowVersions ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                rowVersions.forEach { version ->
                    val selected = version == selectedVersion
                    val bgColor = when {
                        selected && enabled -> MaterialTheme.colorScheme.primaryContainer
                        selected -> MaterialTheme.colorScheme.surfaceVariant
                        else -> MaterialTheme.colorScheme.surface
                    }
                    val contentColor = when {
                        selected && enabled -> MaterialTheme.colorScheme.onPrimaryContainer
                        enabled -> MaterialTheme.colorScheme.onSurface
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    val borderColor = if (selected && enabled) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.outlineVariant
                    }
                    Surface(
                        onClick = { if (enabled) onSelect(version) },
                        enabled = enabled,
                        shape = RoundedCornerShape(10.dp),
                        color = bgColor,
                        border = BorderStroke(if (selected) 1.5.dp else 1.dp, borderColor),
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(
                            modifier = Modifier.padding(vertical = 12.dp, horizontal = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.auto_patch_android_chip_fmt, version),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                color = contentColor,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }
        Text(
            text = autoPatchSummaryText(selectedVersion),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary
        )
        Text(
            text = stringResource(R.string.auto_patch_detected_hint_fmt, detectedVersion, detectedSdkInt),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun autoPatchSummaryText(version: Int): String = when {
    version >= 17 -> stringResource(R.string.auto_patch_summary_a17)
    version >= 15 -> stringResource(R.string.auto_patch_summary_a15)
    else -> stringResource(R.string.auto_patch_summary_base)
}
