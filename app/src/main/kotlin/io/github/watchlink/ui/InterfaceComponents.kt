package io.github.watchlink.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.TextUnit
import io.github.suqi8.coui.kmp.theme.COUITheme

internal val LocalAppearanceDark = staticCompositionLocalOf { false }

@Composable
internal fun InterfaceTheme(mode: AppearanceMode, content: @Composable () -> Unit) {
    val dark = mode.isDark(isSystemInDarkTheme())
    CompositionLocalProvider(LocalAppearanceDark provides dark) {
        COUITheme(
            colors = if (dark) io.github.suqi8.coui.kmp.theme.darkColorScheme()
                else io.github.suqi8.coui.kmp.theme.lightColorScheme(),
            content = content,
        )
    }
}

internal object InterfaceColors {
    val onSurface: Color
        @Composable get() = COUITheme.colorScheme.labelPrimary
    val onSurfaceVariantSummary: Color
        @Composable get() = COUITheme.colorScheme.labelSecondary
    val error: Color
        @Composable get() = COUITheme.colorScheme.error
    val primary: Color
        @Composable get() = COUITheme.colorScheme.primary
    val surfaceContainerHighest: Color
        @Composable get() = COUITheme.colorScheme.surfaceContainerHighest
}

@Composable
internal fun InterfaceScaffold(
    title: String,
    home: Boolean,
    navigationIcon: @Composable () -> Unit,
    content: @Composable (PaddingValues, Modifier) -> Unit,
) {
    val behavior = io.github.suqi8.coui.kmp.basic.COUIScrollBehavior()
    io.github.suqi8.coui.kmp.basic.Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            if (home) io.github.suqi8.coui.kmp.basic.TopAppBar(title = title, scrollBehavior = behavior)
            else io.github.suqi8.coui.kmp.basic.SmallTopAppBar(title = title, navigationIcon = navigationIcon)
        },
    ) { insets ->
        content(insets, if (home) Modifier.nestedScroll(behavior.nestedScrollConnection) else Modifier)
    }
}

@Composable
internal fun Card(
    modifier: Modifier = Modifier,
    background: Color? = null,
    foreground: Color? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val defaults = io.github.suqi8.coui.kmp.basic.CardDefaults.defaultColors()
    io.github.suqi8.coui.kmp.basic.Card(
        modifier = modifier,
        colors = io.github.suqi8.coui.kmp.basic.CardDefaults.defaultColors(
            background ?: defaults.color, foreground ?: defaults.contentColor,
        ),
        content = content,
    )
}

@Composable
internal fun BasicComponent(
    title: String,
    summary: String? = null,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    endActions: @Composable (RowScope.() -> Unit)? = null,
) {
    io.github.suqi8.coui.kmp.basic.BasicComponent(
        title = title, summary = summary, modifier = modifier, onClick = onClick, enabled = enabled, endActions = endActions,
    )
}

@Composable
internal fun Switch(checked: Boolean, enabled: Boolean, onCheckedChange: (Boolean) -> Unit) {
    io.github.suqi8.coui.kmp.basic.Switch(checked = checked, enabled = enabled, onCheckedChange = onCheckedChange)
}

@Composable
internal fun Checkbox(state: ToggleableState, onClick: () -> Unit, enabled: Boolean) {
    io.github.suqi8.coui.kmp.basic.Checkbox(state = state, onClick = onClick, enabled = enabled)
}

@Composable
internal fun RadioIndicator(selected: Boolean) {
    io.github.suqi8.coui.kmp.basic.RadioButton(selected = selected, onClick = null)
}

@Composable
internal fun TextButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    io.github.suqi8.coui.kmp.basic.TextButton(text, onClick, modifier = modifier, enabled = enabled)
}

@Composable
internal fun TextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String = "",
    singleLine: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
) {
    val numeric = keyboardOptions.keyboardType == KeyboardType.Number ||
        keyboardOptions.keyboardType == KeyboardType.Decimal ||
        keyboardOptions.keyboardType == KeyboardType.NumberPassword
    if (numeric) {
        // InputView provides COUI's filled input layout and editing affordances.
        // Reuse the reference TopTips palette instead of drawing our own container.
        io.github.suqi8.coui.kmp.basic.InputView(
            value = value, onValueChange = onValueChange,
            modifier = modifier,
            colors = io.github.suqi8.coui.kmp.basic.InputViewDefaults.inputViewColors(
                cardColor = io.github.suqi8.coui.kmp.basic.TopTipsDefaults.topTipsColors().containerColor,
            ),
            label = label,
            singleLine = singleLine, keyboardOptions = keyboardOptions,
        )
    } else {
        io.github.suqi8.coui.kmp.basic.TextField(
            value = value, onValueChange = onValueChange, modifier = modifier, label = label,
            singleLine = singleLine, keyboardOptions = keyboardOptions,
        )
    }
}

@Composable
internal fun Text(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontWeight: FontWeight? = null,
) {
    io.github.suqi8.coui.kmp.basic.Text(text, modifier = modifier, color = color, fontSize = fontSize, fontWeight = fontWeight)
}

@Composable
internal fun Icon(imageVector: ImageVector, contentDescription: String?, modifier: Modifier = Modifier, tint: Color = InterfaceColors.onSurface) {
    io.github.suqi8.coui.kmp.basic.Icon(imageVector, contentDescription, modifier = modifier, tint = tint)
}

@Composable
internal fun IconButton(onClick: () -> Unit, content: @Composable () -> Unit) {
    io.github.suqi8.coui.kmp.basic.IconButton(onClick = onClick, content = content)
}

@Composable
internal fun HorizontalDivider() {
    io.github.suqi8.coui.kmp.basic.HorizontalDivider()
}

@Composable
internal fun SmallTitle(text: String, modifier: Modifier = Modifier, insideMargin: PaddingValues) {
    io.github.suqi8.coui.kmp.basic.SmallTitle(text, modifier = modifier, insideMargin = insideMargin)
}
