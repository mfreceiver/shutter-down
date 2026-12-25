// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import cn.vectory.shutterdown.R
import cn.vectory.shutterdown.core.AppLockContract

@Composable
internal fun LockSettingsSection(
    enabled: Boolean,
    launchError: String?,
    onToggle: (Boolean) -> Unit,
    onDismissLaunchError: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Dimens.s8)) {
        SettingsSectionTitle(stringResource(R.string.lock_settings_title))
        launchError?.let {
            Notice(
                stringResource(R.string.lock_settings_launch_failed), it, tone = NoticeTone.Error,
                onDismiss = onDismissLaunchError, dismissLabel = stringResource(R.string.action_acknowledge),
            )
        }
        GlassCard {
            Row(
                Modifier.fillMaxWidth()
                    .toggleable(value = enabled, role = Role.Switch, onValueChange = onToggle)
                    .padding(horizontal = Dimens.l16, vertical = Dimens.m12),
                horizontalArrangement = Arrangement.spacedBy(Dimens.m12),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(R.string.lock_settings_verify_on_return), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        stringResource(R.string.lock_settings_unlock_method),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = enabled, onCheckedChange = null)
            }
        }
        Text(
            stringResource(R.string.lock_settings_share_exemption, AppLockContract.SHARE_EXEMPTION_MS / 1_000),
            modifier = Modifier.padding(horizontal = Dimens.l16),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
