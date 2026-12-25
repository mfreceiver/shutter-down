// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.window.PopupProperties
import cn.vectory.shutterdown.R
import cn.vectory.shutterdown.core.LibraryGroupMode

@Composable
internal fun LibraryGroupMenu(mode: LibraryGroupMode, available: Boolean, onSelect: (LibraryGroupMode) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, enabled = available) {
            Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = stringResource(R.string.library_group_menu))
        }
        // The popup is a separate window. Use the opaque Material container and text-only selection styling.
        DropdownMenu(
            expanded = open && available,
            onDismissRequest = { open = false },
            properties = PopupProperties(focusable = true, securePolicy = LocalSecureWindowPolicy.current),
        ) {
            for ((option, label) in listOf(
                LibraryGroupMode.IMPORT_TIME to R.string.library_group_import_time,
                LibraryGroupMode.CAPTURE_TIME to R.string.library_group_capture_date,
                LibraryGroupMode.NONE to R.string.library_group_none,
            )) {
                val isSelected = option == mode
                DropdownMenuItem(
                    modifier = Modifier.semantics { selected = isSelected },
                    text = {
                        Text(
                            stringResource(label),
                            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        )
                    },
                    onClick = {
                        onSelect(option)
                        open = false
                    },
                )
            }
        }
    }
}
