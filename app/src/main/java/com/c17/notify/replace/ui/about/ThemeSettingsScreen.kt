package com.c17.notify.replace.ui.about

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.maxLength
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.c17.notify.replace.R
import com.c17.notify.replace.ui.component.AdaptiveTopAppBar
import com.c17.notify.replace.ui.component.BackNavigationIcon
import com.c17.notify.replace.ui.component.CardItem
import com.c17.notify.replace.ui.component.GlassDialogTextButton
import com.c17.notify.replace.ui.component.LocalPageBackdrop
import com.c17.notify.replace.ui.component.TopBarBackdropProvider
import com.c17.notify.replace.ui.component.blur.rememberBlurBackdrop
import com.c17.notify.replace.ui.component.captureBackdrop
import com.c17.notify.replace.ui.component.groupedCardItems
import com.c17.notify.replace.ui.component.overScrollVertical
import com.c17.notify.replace.ui.theme.BottomBarMode
import com.c17.notify.replace.ui.theme.FloatingBottomBarStyle
import com.c17.notify.replace.ui.theme.MaxDensityScale
import com.c17.notify.replace.ui.theme.MinDensityScale
import com.c17.notify.replace.ui.theme.ThemeAccentColor
import com.c17.notify.replace.ui.theme.ThemeConfig
import com.c17.notify.replace.ui.theme.ThemePaletteStyles
import com.c17.notify.replace.ui.theme.applyPredictiveBackCallbackEnabled
import com.c17.notify.replace.ui.theme.label
import com.c17.notify.replace.ui.theme.normalizeDensityScale
import com.c17.notify.replace.ui.theme.writeThemeConfig
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SliderDefaults
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import kotlin.math.roundToInt

/** 主题模式三选一：浅色 / 深色 / 跟随系统。 */
private val ThemeModeChoices = listOf(
    1 to R.string.settings_theme_light,
    2 to R.string.settings_theme_dark,
    0 to R.string.settings_theme_system,
)

@Composable
fun ThemeSettingsScreen(
    context: android.content.Context,
    themeConfig: ThemeConfig,
    onThemeConfigChange: (ThemeConfig) -> Unit,
    onPredictiveBackChange: ((Boolean) -> Unit)? = null,
    onBack: () -> Unit = {},
) {
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = rememberBlurBackdrop()
    val pageBackdrop = LocalPageBackdrop.current
    var isPredictiveBackEnabled by remember(themeConfig.predictiveBackToHomeEnabled) {
        mutableStateOf(themeConfig.predictiveBackToHomeEnabled)
    }
    var densityScaleDraft by remember { mutableStateOf((themeConfig.densityScale * 100f).roundToInt().toFloat()) }
    var showDensityScaleDialog by remember { mutableStateOf(false) }
    val densityScaleTextState = rememberTextFieldState()

    LaunchedEffect(themeConfig.densityScale) {
        densityScaleDraft = (themeConfig.densityScale * 100f).roundToInt().toFloat()
    }

    fun updateTheme(next: ThemeConfig) {
        writeThemeConfig(context, next)
        onThemeConfigChange(next)
    }

    fun updateDensityScale(percent: Float) {
        val nextPercent = percent.roundToInt().coerceIn(
            (MinDensityScale * 100f).roundToInt(),
            (MaxDensityScale * 100f).roundToInt(),
        )
        val nextScale = normalizeDensityScale(nextPercent / 100f)
        densityScaleDraft = nextScale * 100f
        updateTheme(themeConfig.copy(densityScale = nextScale))
    }

    fun openDensityScaleDialog() {
        densityScaleTextState.setTextAndPlaceCursorAtEnd(densityScaleDraft.roundToInt().toString())
        showDensityScaleDialog = true
    }

    val paletteStyles = ThemePaletteStyles
    val paletteItems = paletteStyles.map { style -> style.label() }
    val selectedPaletteIndex = paletteStyles.indexOf(themeConfig.paletteStyle).coerceAtLeast(0)
    val accentOptions = ThemeAccentColor.entries.toList()
    val accentItems = accentOptions.map { accent -> accent.label() }
    val selectedAccentIndex = accentOptions.indexOf(themeConfig.accentColor).coerceAtLeast(0)
    val floatingBottomBarStyles = FloatingBottomBarStyle.entries.toList()
    val floatingBottomBarStyleItems = floatingBottomBarStyles.map { style -> style.label() }
    val selectedFloatingBottomBarStyleIndex =
        floatingBottomBarStyles.indexOf(themeConfig.floatingBottomBarStyle).coerceAtLeast(0)
    val bottomBarModes = BottomBarMode.entries.toList()
    val bottomBarModeItems = bottomBarModes.map { mode -> mode.label() }
    val selectedBottomBarModeIndex = bottomBarModes.indexOf(themeConfig.bottomBarMode).coerceAtLeast(0)
    val isBlurSupported = isRuntimeShaderSupported()

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        popupHost = {},
        topBar = {
            TopBarBackdropProvider(backdrop) {
                AdaptiveTopAppBar(
                    title = stringResource(R.string.settings_theme_title),
                    scrollBehavior = scrollBehavior,
                    navigationIcon = { BackNavigationIcon(onClick = onBack) },
                )
            }
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .captureBackdrop(backdrop)
                .scrollEndHaptic()
                .overScrollVertical(scrollBehavior)
                .nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding = PaddingValues(
                top = innerPadding.calculateTopPadding(),
                bottom = innerPadding.calculateBottomPadding(),
            ),
            overscrollEffect = null,
        ) {
            item(key = "theme_mode") {
                ThemeModeRow(
                    selectedMode = themeConfig.colorMode,
                    onSelect = { mode -> updateTheme(themeConfig.copy(colorMode = mode)) },
                )
            }

            item(key = "theme_color_title") {
                SmallTitle(
                    text = stringResource(R.string.settings_theme_group_color),
                    modifier = Modifier.semantics { heading() },
                )
            }
            groupedCardItems(
                keyPrefix = "theme_color",
                items = listOf(
                    CardItem("monet") {
                        SwitchPreference(
                            title = stringResource(R.string.settings_theme_monet),
                            summary = stringResource(R.string.settings_theme_monet_summary),
                            checked = themeConfig.useMonet,
                            onCheckedChange = { checked ->
                                updateTheme(themeConfig.copy(useMonet = checked))
                            },
                        )
                        AnimatedVisibility(
                            visible = themeConfig.useMonet,
                            enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
                            exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
                        ) {
                            Column {
                                GlassDropdownPreference(
                                    title = stringResource(R.string.settings_theme_palette_style),
                                    backdrop = pageBackdrop,
                                    items = paletteItems,
                                    selectedIndex = selectedPaletteIndex,
                                    onSelectedIndexChange = { index ->
                                        updateTheme(themeConfig.copy(paletteStyle = paletteStyles[index]))
                                    },
                                )
                                GlassDropdownPreference(
                                    title = stringResource(R.string.settings_theme_accent_title),
                                    backdrop = pageBackdrop,
                                    items = accentItems,
                                    selectedIndex = selectedAccentIndex,
                                    onSelectedIndexChange = { index ->
                                        updateTheme(themeConfig.copy(accentColor = accentOptions[index]))
                                    },
                                )
                                SwitchPreference(
                                    title = stringResource(R.string.settings_theme_pure_black),
                                    summary = stringResource(R.string.settings_theme_pure_black_summary),
                                    checked = themeConfig.pureBlack,
                                    onCheckedChange = { checked ->
                                        updateTheme(themeConfig.copy(pureBlack = checked))
                                    },
                                )
                            }
                        }
                    },
                ),
            )

            item(key = "theme_interface_title") {
                SmallTitle(
                    text = stringResource(R.string.settings_theme_group_interface),
                    modifier = Modifier.semantics { heading() },
                )
            }
            groupedCardItems(
                keyPrefix = "theme_interface",
                items = buildList {
                    add(
                        CardItem("blur") {
                            SwitchPreference(
                                title = stringResource(R.string.settings_theme_blur),
                                summary = stringResource(R.string.settings_theme_blur_summary),
                                checked = themeConfig.blurEnabled && isBlurSupported,
                                onCheckedChange = { checked ->
                                    updateTheme(themeConfig.copy(blurEnabled = checked))
                                },
                                enabled = isBlurSupported,
                            )
                        },
                    )
                    if (onPredictiveBackChange != null) {
                        add(
                            CardItem("predictiveBack") {
                                SwitchPreference(
                                    title = stringResource(R.string.settings_predictive_back),
                                    summary = stringResource(R.string.settings_predictive_back_summary),
                                    checked = isPredictiveBackEnabled,
                                    onCheckedChange = { checked ->
                                        isPredictiveBackEnabled = checked
                                        updateTheme(themeConfig.copy(predictiveBackToHomeEnabled = checked))
                                        applyPredictiveBackCallbackEnabled(context, checked)
                                        onPredictiveBackChange.invoke(checked)
                                    },
                                )
                            },
                        )
                    }
                    add(
                        CardItem("densityScale") {
                            ArrowPreference(
                                title = stringResource(R.string.settings_theme_density_scale),
                                summary = stringResource(R.string.settings_theme_density_scale_summary),
                                endActions = {
                                    Text(
                                        text = formatDensityScalePercent(densityScaleDraft),
                                        fontSize = MiuixTheme.textStyles.body2.fontSize,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantActions,
                                    )
                                },
                                bottomAction = {
                                    Slider(
                                        value = densityScaleDraft.coerceIn(
                                            MinDensityScale * 100f,
                                            MaxDensityScale * 100f,
                                        ),
                                        onValueChange = { value ->
                                            densityScaleDraft = value
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                        valueRange = (MinDensityScale * 100f)..(MaxDensityScale * 100f),
                                        onValueChangeFinished = {
                                            updateDensityScale(densityScaleDraft)
                                        },
                                        showKeyPoints = true,
                                        keyPoints = listOf(80f, 90f, 100f, 110f),
                                        // magnetThreshold 是 range 占比：0.01 = 1%，仅在关键点附近轻微吸附
                                        magnetThreshold = 0.01f,
                                        hapticEffect = SliderDefaults.SliderHapticEffect.Step,
                                    )
                                },
                                onClick = ::openDensityScaleDialog,
                                holdDownState = showDensityScaleDialog,
                            )
                        },
                    )
                },
            )

            item(key = "theme_navigation_title") {
                SmallTitle(
                    text = stringResource(R.string.settings_theme_group_navigation),
                    modifier = Modifier.semantics { heading() },
                )
            }
            groupedCardItems(
                keyPrefix = "theme_navigation",
                items = listOf(
                    CardItem("floating") {
                        SwitchPreference(
                            title = stringResource(R.string.settings_theme_floating_bottom_bar),
                            summary = stringResource(R.string.settings_theme_floating_bottom_bar_summary),
                            checked = themeConfig.floatingBottomBar,
                            onCheckedChange = { checked ->
                                updateTheme(themeConfig.copy(floatingBottomBar = checked))
                            },
                        )
                        AnimatedVisibility(
                            visible = themeConfig.floatingBottomBar,
                            enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
                            exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
                        ) {
                            GlassDropdownPreference(
                                title = stringResource(R.string.settings_theme_floating_bottom_bar_style),
                                backdrop = pageBackdrop,
                                items = floatingBottomBarStyleItems,
                                selectedIndex = selectedFloatingBottomBarStyleIndex,
                                onSelectedIndexChange = { index ->
                                    updateTheme(
                                        themeConfig.copy(
                                            floatingBottomBarStyle = floatingBottomBarStyles[index],
                                        ),
                                    )
                                },
                            )
                        }
                    },
                    CardItem("mode") {
                        GlassDropdownPreference(
                            title = stringResource(R.string.settings_theme_bottom_bar_mode),
                            backdrop = pageBackdrop,
                            items = bottomBarModeItems,
                            selectedIndex = selectedBottomBarModeIndex,
                            onSelectedIndexChange = { index ->
                                updateTheme(themeConfig.copy(bottomBarMode = bottomBarModes[index]))
                            },
                        )
                    },
                ),
            )

            item(key = "theme_bottom_spacer") {
                Spacer(
                    Modifier
                        .height(24.dp)
                        .navigationBarsPadding(),
                )
            }
        }
    }

    DensityScaleDialog(
        show = showDensityScaleDialog,
        textState = densityScaleTextState,
        currentPercent = { densityScaleDraft },
        onDismiss = { showDensityScaleDialog = false },
        onConfirm = { percent ->
            updateDensityScale(percent)
            showDensityScaleDialog = false
        },
    )
}

@Composable
private fun ThemeModeRow(
    selectedMode: Int,
    onSelect: (Int) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .padding(top = 12.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ThemeModeChoices.forEach { (mode, labelRes) ->
            val selected = selectedMode == mode
            Card(
                modifier = Modifier.weight(1f),
                insideMargin = PaddingValues(horizontal = 8.dp, vertical = 14.dp),
                colors = CardDefaults.defaultColors(
                    color = if (selected) {
                        MiuixTheme.colorScheme.primaryContainer
                    } else {
                        MiuixTheme.colorScheme.surfaceContainer
                    },
                    contentColor = if (selected) {
                        MiuixTheme.colorScheme.primary
                    } else {
                        MiuixTheme.colorScheme.onSurface
                    },
                ),
                onClick = { if (!selected) onSelect(mode) },
                showIndication = !selected,
                pressFeedbackType = if (selected) PressFeedbackType.None else PressFeedbackType.Sink,
            ) {
                Text(
                    text = stringResource(labelRes),
                    modifier = Modifier.fillMaxWidth(),
                    fontSize = 14.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun DensityScaleDialog(
    show: Boolean,
    textState: TextFieldState,
    currentPercent: () -> Float,
    onDismiss: () -> Unit,
    onConfirm: (Float) -> Unit,
) {
    GlassDialog(
        show = show,
        backdrop = LocalPageBackdrop.current,
        title = stringResource(R.string.settings_theme_density_scale),
        summary = stringResource(R.string.settings_theme_density_scale_summary),
        onDismissRequest = onDismiss,
    ) {
        TextField(
            state = textState,
            modifier = Modifier.fillMaxWidth(),
            inputTransformation = DigitsOnlyTransformation.maxLength(3),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            trailingIcon = {
                Text(
                    text = "%",
                    modifier = Modifier.padding(horizontal = 16.dp),
                    color = MiuixTheme.colorScheme.onSurfaceVariantActions,
                )
            },
        )
        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            GlassDialogTextButton(
                text = stringResource(R.string.common_cancel),
                modifier = Modifier.weight(1f),
                onClick = onDismiss,
            )
            GlassDialogTextButton(
                text = stringResource(R.string.common_confirm),
                modifier = Modifier.weight(1f),
                role = GlassDialogButtonRole.Primary,
                onClick = {
                    // 空输入/非法输入回退当前值，确认后总是关闭，不做静默 no-op
                    val percent = textState.text.toString().toIntOrNull()?.toFloat() ?: currentPercent()
                    onConfirm(percent)
                },
            )
        }
    }
}

// 仅允许数字输入，非数字编辑整体回退
private val DigitsOnlyTransformation = InputTransformation {
    if (!asCharSequence().all { it.isDigit() }) revertAllChanges()
}

private fun formatDensityScalePercent(value: Float): String = "${value.roundToInt()}%"
