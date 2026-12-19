package io.github.watchlink.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role

internal fun LazyListScope.appearancePage(
    mode: AppearanceMode,
    onModeSelect: (AppearanceMode) -> Unit,
) {
    item("appearance-mode-title") { SectionTitle("深浅色模式") }
    item("appearance-mode") {
        Card(Modifier.fillMaxWidth().selectableGroup()) {
            AppearanceMode.entries.forEachIndexed { index, choice ->
                if (index > 0) HorizontalDivider()
                BasicComponent(
                    title = choice.title,
                    modifier = Modifier.selectable(
                        selected = mode == choice, role = Role.RadioButton,
                        onClick = { onModeSelect(choice) },
                    ),
                    endActions = { RadioIndicator(mode == choice) },
                )
            }
        }
    }
}
