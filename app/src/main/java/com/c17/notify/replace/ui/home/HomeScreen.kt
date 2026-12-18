package com.c17.notify.replace.ui.home

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.c17.notify.replace.BuildConfig
import com.c17.notify.replace.core.ModuleInfo
import com.c17.notify.replace.R
import com.c17.notify.replace.diagnostics.AppDiagnostics
import com.c17.notify.replace.diagnostics.DiagnosticEvent
import com.c17.notify.replace.diagnostics.DiagnosticLevel
import com.c17.notify.replace.diagnostics.OccurrencePolicy
import com.c17.notify.replace.rules.RuleRepository
import com.c17.notify.replace.rules.RuleSourceConfig
import com.c17.notify.replace.rules.RuleSourceType
import com.c17.notify.replace.rules.readRuleSourceConfig
import com.c17.notify.replace.rules.writeRuleSourceConfig
import com.c17.notify.replace.ui.component.AdaptiveTopAppBar
import com.c17.notify.replace.ui.component.CardSegment
import com.c17.notify.replace.ui.component.GlassDialogTextButton
import com.c17.notify.replace.ui.component.LocalPageBackdrop
import com.c17.notify.replace.ui.component.PageBackdropBox
import com.c17.notify.replace.ui.component.TopBarBackdropProvider
import com.c17.notify.replace.ui.component.blur.rememberBlurBackdrop
import com.c17.notify.replace.ui.component.captureBackdrop
import com.c17.notify.replace.ui.component.overScrollVertical
import com.c17.notify.replace.ui.component.glass.GlassIcons
import com.c17.notify.replace.ui.theme.C17NotifyReplaceTheme
import com.c17.notify.replace.ui.theme.LocalAppDarkMode
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.SnackbarHostState
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val SOFTWARE_VERSION_PROPERTY = "ro.build.display.id.show"

/** 卡片水平外边距：与 Flyna 首页保持一致（12dp）。 */
private val HOME_CARD_HORIZONTAL_PADDING = 12.dp
private val HOME_CARD_SPACING = 12.dp

/** 首页状态大卡的语义色板：容器底色 + 前景强调色，全部与主题主色解耦。 */
private data class HomeStatusPalette(
    val container: Color,
    val accent: Color,
)

/** 状态色取自参考设计：运行中浅绿 / 异常琥珀 / 已停用浅红，三种状态一眼可分。 */
@Composable
private fun rememberHomeStatusPalette(runState: ModuleRunState): HomeStatusPalette {
    val isDark = LocalAppDarkMode.current
    return remember(runState, isDark) {
        when (runState) {
            ModuleRunState.Running -> if (isDark) {
                HomeStatusPalette(container = Color(0xFF1B3A26), accent = Color(0xFF81C784))
            } else {
                HomeStatusPalette(container = Color(0xFFDEFAE4), accent = Color(0xFF4DB151))
            }

            ModuleRunState.Warning -> if (isDark) {
                HomeStatusPalette(container = Color(0xFF3A3420), accent = Color(0xFFFFB300))
            } else {
                HomeStatusPalette(container = Color(0xFFFFF8E1), accent = Color(0xFFC77700))
            }

            ModuleRunState.Stopped -> if (isDark) {
                HomeStatusPalette(container = Color(0xFF3A2020), accent = Color(0xFFEF5350))
            } else {
                HomeStatusPalette(container = Color(0xFFFDE8E8), accent = Color(0xFFE53935))
            }
        }
    }
}

@Composable
fun HomeScreen(
    state: HomeScreenState,
    bottomPadding: Dp,
    snackbarHostState: SnackbarHostState,
    onSyncRules: (RuleSourceConfig, (String) -> Unit) -> Unit,
    onRestartSystemUi: ((String) -> Unit) -> Unit,
) {
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = rememberBlurBackdrop()
    var showRestartDialog by remember { mutableStateOf(false) }
    var showSourceDialog by remember { mutableStateOf(false) }
    val context = LocalContext.current
    var ruleSource by remember { mutableStateOf(readRuleSourceConfig(context)) }
    var pendingSourceType by remember { mutableStateOf(ruleSource.type) }
    var repositoryInvalid by remember { mutableStateOf(false) }
    var customUrlInvalid by remember { mutableStateOf(false) }
    val repositoryState = rememberTextFieldState()
    val customUrlState = rememberTextFieldState()
    val scope = rememberCoroutineScope()
    val rawLinkCopiedMessage = stringResource(R.string.dialog_rule_source_copied)

    fun showSnackbar(message: String) {
        scope.launch { snackbarHostState.showSnackbar(message) }
    }

    fun openSourceDialog() {
        pendingSourceType = ruleSource.type
        repositoryInvalid = false
        customUrlInvalid = false
        repositoryState.setTextAndPlaceCursorAtEnd(ruleSource.repository)
        customUrlState.setTextAndPlaceCursorAtEnd(ruleSource.customBaseUrl)
        showSourceDialog = true
    }

    fun confirmSourceAndSync() {
        val repository = RuleSourceConfig.normalizeRepository(repositoryState.text.toString())
        if (repository == null) {
            repositoryInvalid = true
            return
        }
        val customBaseUrl = if (pendingSourceType == RuleSourceType.Custom) {
            val normalized = RuleSourceConfig.normalizeCustomBaseUrl(customUrlState.text.toString())
            if (normalized == null) {
                customUrlInvalid = true
                return
            }
            normalized
        } else {
            ruleSource.customBaseUrl
        }
        val config = RuleSourceConfig(
            type = pendingSourceType,
            repository = repository,
            customBaseUrl = customBaseUrl,
        )
        writeRuleSourceConfig(context, config)
        ruleSource = config
        showSourceDialog = false
        onSyncRules(config, ::showSnackbar)
    }

    fun copyRawLink() {
        val repository = RuleSourceConfig.normalizeRepository(repositoryState.text.toString())
            ?: ruleSource.repository
        val link = RuleSourceConfig(repository = repository).rawBaseUrl()
        runCatching {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("raw-url", link))
        }
        showSnackbar(rawLinkCopiedMessage)
    }

    PageBackdropBox(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            popupHost = {},
            topBar = {
                TopBarBackdropProvider(backdrop) {
                    AdaptiveTopAppBar(
                        title = stringResource(R.string.app_name),
                        subtitle = stringResource(R.string.home_title),
                        scrollBehavior = scrollBehavior,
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
                    bottom = maxOf(bottomPadding, innerPadding.calculateBottomPadding()),
                ),
            ) {
                item(key = "home_status") {
                    StatusSection(
                        state = state,
                        sourceType = ruleSource.type,
                        onSyncRules = ::openSourceDialog,
                        onRestartClick = { showRestartDialog = true },
                    )
                }
                item(key = "home_overview_title") {
                    SmallTitle(
                        text = stringResource(R.string.home_overview_title),
                        insideMargin = PaddingValues(
                            start = HOME_CARD_HORIZONTAL_PADDING + 16.dp,
                            top = 8.dp,
                            end = 16.dp,
                            bottom = 8.dp,
                        ),
                    )
                }
                item(key = "home_overview_cards") {
                    OverviewDualCards(state = state)
                }
                item(key = "home_interaction_summary") {
                    InteractionSummaryCard(state = state)
                }
                item(key = "home_info_title") {
                    SmallTitle(
                        text = stringResource(R.string.home_info_title),
                        insideMargin = PaddingValues(
                            start = HOME_CARD_HORIZONTAL_PADDING + 16.dp,
                            top = 8.dp,
                            end = 16.dp,
                            bottom = 8.dp,
                        ),
                    )
                }
                item(key = "home_info_card") {
                    SystemInfoCard(state = state)
                }
                item(key = "home_bottom_spacer") {
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
    }

    RestartDialog(
        show = showRestartDialog,
        onDismiss = { showRestartDialog = false },
        onConfirm = {
            showRestartDialog = false
            onRestartSystemUi(::showSnackbar)
        },
    )

    RuleSourceDialog(
        show = showSourceDialog,
        selected = pendingSourceType,
        repositoryState = repositoryState,
        customUrlState = customUrlState,
        repositoryInvalid = repositoryInvalid,
        customUrlInvalid = customUrlInvalid,
        fallbackRepository = ruleSource.repository,
        onSelect = {
            pendingSourceType = it
            repositoryInvalid = false
            customUrlInvalid = false
        },
        onDismiss = { showSourceDialog = false },
        onOpenCloud = { context.openUrl(ModuleInfo.ANIP_PROJECT_URL) },
        onCopyRawLink = ::copyRawLink,
        onConfirm = ::confirmSourceAndSync,
    )
}

private fun Context.openUrl(url: String) {
    runCatching {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

// ---------------------------------------------------------------------------
// 状态区：左侧大状态卡 + 右侧双快捷设置卡 + 全宽主按钮
// ---------------------------------------------------------------------------

private enum class ModuleRunState { Running, Warning, Stopped }

@Composable
private fun StatusSection(
    state: HomeScreenState,
    sourceType: RuleSourceType,
    onSyncRules: () -> Unit,
    onRestartClick: () -> Unit,
) {
    val runState = when {
        state.frameworkConnection == null || state.missingScopes.isNotEmpty() -> ModuleRunState.Warning
        state.config.rulesEnabled -> ModuleRunState.Running
        else -> ModuleRunState.Stopped
    }
    // 状态卡走语义状态色（运行中=绿 / 异常=琥珀 / 停用=红），不再用主题主色：
    // 否则状态大卡会和下面的主按钮是两块并排的大面积蓝色，没有区分度。
    val statusPalette = rememberHomeStatusPalette(runState)
    val accentColor = statusPalette.accent
    val containerColor = statusPalette.container
    val statusTitle = when {
        state.frameworkConnection == null -> stringResource(R.string.status_hero_inactive_title)
        state.missingScopes.isNotEmpty() -> stringResource(R.string.status_hero_missing_scopes_title)
        else -> stringResource(R.string.status_hero_active_title)
    }
    val frameworkMeta = state.frameworkConnection?.let {
        "${it.name} ${it.version} · API ${it.apiVersion}"
    } ?: stringResource(R.string.home_info_framework_disconnected)
    val watermarkIcon: ImageVector = when (runState) {
        ModuleRunState.Running -> StatusIcons.CheckCircleOutline
        ModuleRunState.Warning -> GlassIcons.Error
        ModuleRunState.Stopped -> GlassIcons.Remove
    }

    val lastSyncText = remember(state.rulesUpdatedAt) {
        if (state.rulesUpdatedAt > 0L) {
            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(state.rulesUpdatedAt))
        } else {
            null
        }
    }
    val syncValue = when (state.syncStage) {
        RuleSyncStage.SyncingRules -> stringResource(R.string.button_syncing_rules)
        RuleSyncStage.MirroringRemote -> stringResource(R.string.button_mirroring_rules)
        RuleSyncStage.Idle -> lastSyncText ?: stringResource(R.string.label_rules_never_synced)
    }
    val sourceValue = stringResource(ruleSourceLabelRes(sourceType))

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = HOME_CARD_HORIZONTAL_PADDING)
            .padding(top = 12.dp, bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(HOME_CARD_SPACING),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(HOME_CARD_SPACING),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 左侧状态大卡（带水印图标）
            Card(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                insideMargin = PaddingValues(0.dp),
                colors = CardDefaults.defaultColors(
                    color = containerColor,
                    contentColor = accentColor,
                ),
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .padding(start = 30.dp, top = 36.dp)
                            .padding(bottom = 0.dp),
                        contentAlignment = Alignment.BottomEnd,
                    ) {
                        Icon(
                            modifier = Modifier.size(136.dp),
                            imageVector = watermarkIcon,
                            tint = accentColor.copy(alpha = 0.14f),
                            contentDescription = null,
                        )
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp),
                    ) {
                        Text(
                            text = statusTitle,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = accentColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "v${BuildConfig.VERSION_NAME}",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 1,
                        )
                        Text(
                            text = frameworkMeta,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            // 右侧双快捷设置卡
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            ) {
                QuickSettingCard(
                    label = stringResource(R.string.home_quick_source_label),
                    value = syncValue,
                    enabled = !state.isSyncing && state.canEditConfig,
                    onClick = onSyncRules,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )
                Spacer(Modifier.height(HOME_CARD_SPACING))
                QuickSettingCard(
                    label = stringResource(R.string.home_quick_restart_label),
                    value = stringResource(R.string.home_quick_restart_value),
                    enabled = state.canEditConfig,
                    onClick = onRestartClick,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )
            }
        }

        // 主操作按钮
        if (state.isSyncing && state.syncProgress != null) {
            SyncProgressCard(state = state)
        } else {
            Button(
                onClick = onSyncRules,
                modifier = Modifier.fillMaxWidth(),
                enabled = state.canEditConfig,
                // 主操作按钮用 tonal 填充（浅蓝底 + 蓝字），与左侧语义色状态卡形成区分，
                // 不再整屏只有饱和蓝：状态卡负责「状态」，按钮负责「操作」。
                colors = ButtonDefaults.buttonColors(
                    color = MiuixTheme.colorScheme.tertiaryContainer,
                    disabledColor = MiuixTheme.colorScheme.disabledSecondaryVariant,
                    contentColor = MiuixTheme.colorScheme.onTertiaryContainer,
                    disabledContentColor = MiuixTheme.colorScheme.disabledOnSecondaryVariant,
                ),
            ) {
                Text(
                    text = when (state.syncStage) {
                        RuleSyncStage.Idle -> stringResource(R.string.button_sync_rules)
                        RuleSyncStage.SyncingRules -> stringResource(R.string.button_syncing_rules)
                        RuleSyncStage.MirroringRemote -> stringResource(R.string.button_mirroring_rules)
                    },
                    style = MiuixTheme.textStyles.button,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun QuickSettingCard(
    label: String,
    value: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        onClick = if (enabled) onClick else null,
        showIndication = enabled,
        pressFeedbackType = if (enabled) PressFeedbackType.Sink else PressFeedbackType.None,
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    fontSize = 13.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = value,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (enabled) MiuixTheme.colorScheme.onSurface else MiuixTheme.colorScheme.disabledOnSecondaryVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (enabled) {
                Icon(
                    imageVector = GlassIcons.ChevronForward,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.6f),
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 概览区：触发/规则双卡 + 交互摘要
// ---------------------------------------------------------------------------

@Composable
private fun OverviewDualCards(state: HomeScreenState) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = HOME_CARD_HORIZONTAL_PADDING)
            .padding(bottom = HOME_CARD_SPACING)
            .height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(HOME_CARD_SPACING),
    ) {
        // 规则概览卡
        Card(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            insideMargin = PaddingValues(16.dp),
            pressFeedbackType = PressFeedbackType.None,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.home_overview_rules_title),
                    fontSize = 14.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                )
                BadgeLabel(text = "${state.enabledRulesCount}/${state.rulesCount}")
            }
            Spacer(Modifier.height(14.dp))
            Text(
                text = state.rulesCount.toString(),
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                color = MiuixTheme.colorScheme.onSurface,
                maxLines = 1,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = stringResource(R.string.home_card_enabled) + " " + state.enabledRulesCount,
                fontSize = 13.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
            )
        }

        // 运行概览卡
        Card(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            insideMargin = PaddingValues(16.dp),
            pressFeedbackType = PressFeedbackType.None,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.home_overview_runtime_title),
                    fontSize = 14.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                )
                BadgeLabel(
                    text = if (state.canEditConfig) stringResource(R.string.home_state_ready) else stringResource(R.string.home_state_pending),
                )
            }
            Spacer(Modifier.height(14.dp))
            Text(
                text = if (state.isModuleActive) stringResource(R.string.home_overview_runtime_on) else stringResource(R.string.home_overview_runtime_off),
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                color = if (state.isModuleActive) MiuixTheme.colorScheme.onSurface else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = if (state.missingScopes.isEmpty()) {
                    stringResource(R.string.home_info_scopes_ready)
                } else {
                    stringResource(R.string.home_info_scope_missing_count, state.missingScopes.size)
                },
                fontSize = 13.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun BadgeLabel(
    text: String,
    contentColor: Color = MiuixTheme.colorScheme.primary,
    containerColor: Color = MiuixTheme.colorScheme.secondaryContainer,
) {
    Text(
        text = text,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(containerColor)
            .padding(horizontal = 8.dp, vertical = 2.dp),
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        color = contentColor,
        maxLines = 1,
    )
}

@Composable
private fun InteractionSummaryCard(state: HomeScreenState) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = HOME_CARD_HORIZONTAL_PADDING)
            .padding(bottom = HOME_CARD_SPACING),
        insideMargin = PaddingValues(vertical = 14.dp, horizontal = 8.dp),
        pressFeedbackType = PressFeedbackType.None,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            InteractionCell(
                label = stringResource(R.string.label_panel_icon_replacement_enabled),
                enabled = state.config.panelIconReplacementEnabled,
                modifier = Modifier.weight(1f),
            )
            VerticalHairline()
            InteractionCell(
                label = stringResource(R.string.label_lock_screen_capsule_icon_replacement_enabled),
                enabled = state.config.lockScreenCapsuleIconReplacementEnabled,
                modifier = Modifier.weight(1f),
            )
            VerticalHairline()
            InteractionCell(
                label = stringResource(R.string.label_media_notify_icon_enabled),
                enabled = state.config.mediaNotifyIconEnabled,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun InteractionCell(
    label: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(if (enabled) R.string.home_state_on else R.string.home_state_off),
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (enabled) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
            maxLines = 1,
        )
    }
}

@Composable
private fun VerticalHairline() {
    Box(
        modifier = Modifier
            .width(0.5.dp)
            .fillMaxHeight()
            .padding(vertical = 4.dp)
            .background(MiuixTheme.colorScheme.dividerLine),
    )
}

// ---------------------------------------------------------------------------
// 系统信息卡
// ---------------------------------------------------------------------------

@Composable
private fun SystemInfoCard(state: HomeScreenState) {
    val deviceText = remember {
        listOf(Build.BRAND, Build.MODEL)
            .map { it.orEmpty().trim() }
            .filter(String::isNotEmpty)
            .joinToString(" ")
            .ifBlank { Build.DEVICE.orEmpty() }
    }
    val softwareVersionText = remember { softwareVersionText() }
    val framework = state.frameworkConnection
    val frameworkText = if (framework == null) {
        stringResource(R.string.home_info_framework_disconnected)
    } else {
        "${framework.name} ${framework.version} · API ${framework.apiVersion}"
    }
    val scopesText = when {
        framework == null -> stringResource(R.string.status_hero_inactive_detail)
        state.missingScopes.isNotEmpty() -> stringResource(
            R.string.status_hero_missing_scopes_detail,
            state.missingScopes.joinToString(),
        )
        else -> stringResource(R.string.home_info_scopes_ready)
    }
    CardSegment(
        isFirst = true,
        isLast = true,
        outerBottomPadding = HOME_CARD_SPACING,
    ) {
        InfoRow(
            title = stringResource(R.string.home_info_system_version),
            content = softwareVersionText.ifBlank { deviceText },
        )
        InfoRow(
            title = stringResource(R.string.home_info_device),
            content = deviceText,
        )
        InfoRow(
            title = stringResource(R.string.home_info_module_version),
            content = stringResource(
                R.string.status_hero_module_version,
                BuildConfig.VERSION_NAME,
                BuildConfig.VERSION_CODE,
            ),
        )
        InfoRow(
            title = stringResource(R.string.home_info_framework),
            content = frameworkText,
        )
        InfoRow(
            title = stringResource(R.string.home_info_scopes),
            content = scopesText,
        )
    }
}

/** Label on the leading edge, value right-aligned on one line: the density a settings page has. */
@Composable
private fun InfoRow(
    title: String,
    content: String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            modifier = Modifier.weight(1f),
            text = title,
            fontSize = MiuixTheme.textStyles.body1.fontSize,
            color = MiuixTheme.colorScheme.onSurface,
            maxLines = 1,
        )
        Text(
            modifier = Modifier.weight(2f),
            text = content,
            fontSize = MiuixTheme.textStyles.body2.fontSize,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// ---------------------------------------------------------------------------
// 同步进度
// ---------------------------------------------------------------------------

@Composable
private fun SyncProgressCard(state: HomeScreenState) {
    CardSegment(isFirst = true, isLast = true) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            val progress = state.syncProgress
            val mirroring = state.syncStage == RuleSyncStage.MirroringRemote
            val label = when {
                mirroring -> stringResource(R.string.sync_progress_mirroring)
                progress == null -> stringResource(R.string.sync_progress_connecting)
                progress.phase == RuleRepository.SyncPhase.Manifests ->
                    stringResource(R.string.sync_progress_manifests, progress.done, progress.total)
                progress.phase == RuleRepository.SyncPhase.Icons ->
                    stringResource(R.string.sync_progress_icons, progress.done, progress.total)
                else -> stringResource(R.string.sync_progress_saving)
            }
            val fraction = if (mirroring) {
                null
            } else {
                progress?.takeIf { it.total > 0 }?.let {
                    (it.done.toFloat() / it.total.toFloat()).coerceIn(0f, 1f)
                }
            }
            Text(
                text = label,
                fontSize = 12.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Spacer(Modifier.height(6.dp))
            SyncProgressBar(fraction = fraction)
        }
    }
}

@Composable
private fun SyncProgressBar(fraction: Float?) {
    val barColor = MiuixTheme.colorScheme.primary
    val trackColor = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.12f)
    val indeterminate = fraction == null
    val position = if (indeterminate) {
        val transition = rememberInfiniteTransition(label = "rule_sync_progress")
        val animated by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1100, easing = LinearEasing)
            ),
            label = "rule_sync_progress_position",
        )
        animated
    } else {
        0f
    }
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(4.dp),
    ) {
        val radius = CornerRadius(size.height / 2f, size.height / 2f)
        drawRoundRect(color = trackColor, cornerRadius = radius)
        if (fraction != null) {
            if (fraction > 0f) {
                drawRoundRect(
                    color = barColor,
                    size = Size(size.width * fraction, size.height),
                    cornerRadius = radius,
                )
            }
        } else {
            val barWidth = size.width * 0.32f
            val start = (size.width + barWidth) * position - barWidth
            drawRoundRect(
                color = barColor,
                topLeft = Offset(start, 0f),
                size = Size(barWidth, size.height),
                cornerRadius = radius,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 对话框（保持原样）
// ---------------------------------------------------------------------------

@Composable
private fun RestartDialog(
    show: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    GlassDialog(
        show = show,
        backdrop = LocalPageBackdrop.current,
        title = stringResource(R.string.dialog_restart_title),
        summary = stringResource(R.string.dialog_restart_message),
        onDismissRequest = onDismiss,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            GlassDialogTextButton(
                text = stringResource(R.string.dialog_cancel),
                onClick = onDismiss,
                modifier = Modifier.weight(1f),
            )
            GlassDialogTextButton(
                text = stringResource(R.string.dialog_confirm_restart),
                onClick = onConfirm,
                modifier = Modifier.weight(1f),
                role = GlassDialogButtonRole.Primary,
            )
        }
    }
}

@Composable
private fun RuleSourceDialog(
    show: Boolean,
    selected: RuleSourceType,
    repositoryState: TextFieldState,
    customUrlState: TextFieldState,
    repositoryInvalid: Boolean,
    customUrlInvalid: Boolean,
    fallbackRepository: String,
    onSelect: (RuleSourceType) -> Unit,
    onDismiss: () -> Unit,
    onOpenCloud: () -> Unit,
    onCopyRawLink: () -> Unit,
    onConfirm: () -> Unit,
) {
    val showRepositoryError =
        repositoryInvalid && RuleSourceConfig.normalizeRepository(repositoryState.text.toString()) == null
    val showCustomUrlError =
        customUrlInvalid && RuleSourceConfig.normalizeCustomBaseUrl(customUrlState.text.toString()) == null
    val rawBaseUrl = RuleSourceConfig(
        repository = RuleSourceConfig.normalizeRepository(repositoryState.text.toString())
            ?: fallbackRepository,
    ).rawBaseUrl()
    GlassDialog(
        show = show,
        backdrop = LocalPageBackdrop.current,
        title = stringResource(R.string.dialog_rule_source_title),
        summary = stringResource(R.string.dialog_rule_source_summary),
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 400.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                RuleSourceType.entries.forEach { type ->
                    RuleSourceOptionRow(
                        label = stringResource(ruleSourceLabelRes(type)),
                        hint = stringResource(ruleSourceHintRes(type)),
                        selected = type == selected,
                        onClick = { onSelect(type) },
                    )
                }
            }
            if (selected == RuleSourceType.Custom) {
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.dialog_rule_source_raw_link),
                        fontSize = MiuixTheme.textStyles.body1.fontSize,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = stringResource(R.string.dialog_rule_source_copy),
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(onClick = onCopyRawLink)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        fontSize = MiuixTheme.textStyles.body2.fontSize,
                        color = MiuixTheme.colorScheme.primary,
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = rawBaseUrl,
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = stringResource(R.string.dialog_rule_source_custom_url),
                    fontSize = MiuixTheme.textStyles.body1.fontSize,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Spacer(Modifier.height(6.dp))
                TextField(
                    state = customUrlState,
                    modifier = Modifier.fillMaxWidth(),
                    lineLimits = TextFieldLineLimits.SingleLine,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Done,
                    ),
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.dialog_rule_source_custom_example),
                    fontSize = 11.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                if (showCustomUrlError) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.dialog_rule_source_custom_invalid),
                        fontSize = MiuixTheme.textStyles.body2.fontSize,
                        color = MiuixTheme.colorScheme.primary,
                    )
                }
            }
            Spacer(Modifier.height(18.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.dialog_rule_source_repository),
                    fontSize = MiuixTheme.textStyles.body1.fontSize,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = stringResource(R.string.dialog_rule_source_cloud),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onOpenCloud)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    fontSize = MiuixTheme.textStyles.body2.fontSize,
                    color = MiuixTheme.colorScheme.primary,
                )
            }
            Spacer(Modifier.height(8.dp))
            TextField(
                state = repositoryState,
                modifier = Modifier.fillMaxWidth(),
                lineLimits = TextFieldLineLimits.SingleLine,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Done,
                ),
            )
            if (showRepositoryError) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.dialog_rule_source_repository_invalid),
                    fontSize = MiuixTheme.textStyles.body2.fontSize,
                    color = MiuixTheme.colorScheme.primary,
                )
            }
        }
        Spacer(Modifier.height(18.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GlassDialogTextButton(
                text = stringResource(R.string.dialog_cancel),
                onClick = onDismiss,
                modifier = Modifier.weight(1f),
            )
            GlassDialogTextButton(
                text = stringResource(R.string.dialog_confirm_sync),
                onClick = onConfirm,
                modifier = Modifier.weight(1f),
                role = GlassDialogButtonRole.Primary,
            )
        }
    }
}

@Composable
private fun RuleSourceOptionRow(
    label: String,
    hint: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(
                if (selected) {
                    MiuixTheme.colorScheme.primary.copy(alpha = 0.10f)
                } else {
                    Color.Transparent
                },
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontSize = 15.sp,
            maxLines = 1,
            color = if (selected) {
                MiuixTheme.colorScheme.primary
            } else {
                MiuixTheme.colorScheme.onSurface
            },
        )
        Spacer(Modifier.width(10.dp))
        Text(
            modifier = Modifier.weight(1f),
            text = hint,
            fontSize = 12.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.width(8.dp))
        Box(modifier = Modifier.size(18.dp), contentAlignment = Alignment.Center) {
            if (selected) {
                Text(
                    text = "✓",
                    fontSize = 14.sp,
                    color = MiuixTheme.colorScheme.primary,
                )
            }
        }
    }
}

private fun ruleSourceLabelRes(type: RuleSourceType): Int = when (type) {
    RuleSourceType.GhProxy1 -> R.string.rule_source_gh_proxy_1
    RuleSourceType.GhProxy2 -> R.string.rule_source_gh_proxy_2
    RuleSourceType.GitHubDirect -> R.string.rule_source_direct
    RuleSourceType.Custom -> R.string.rule_source_custom
}

private fun ruleSourceHintRes(type: RuleSourceType): Int = when (type) {
    RuleSourceType.GhProxy1 -> R.string.rule_source_gh_proxy_1_hint
    RuleSourceType.GhProxy2 -> R.string.rule_source_gh_proxy_2_hint
    RuleSourceType.GitHubDirect -> R.string.rule_source_direct_hint
    RuleSourceType.Custom -> R.string.rule_source_custom_hint
}

// ---------------------------------------------------------------------------
// 工具函数和预览
// ---------------------------------------------------------------------------

private fun softwareVersionText(): String = cachedSoftwareVersion

private val cachedSoftwareVersion: String by lazy(::readSoftwareVersion)

@SuppressLint("PrivateApi")
private fun readSoftwareVersion(): String = try {
    (Class.forName("android.os.SystemProperties")
        .getMethod("get", String::class.java)
        .invoke(null, SOFTWARE_VERSION_PROPERTY) as? String)
        ?.trim()
        .orEmpty()
        .ifBlank { Build.DISPLAY.orEmpty() }
} catch (exception: Exception) {
    AppDiagnostics.logger.report(
        level = DiagnosticLevel.Warning,
        event = DiagnosticEvent.SystemInfoReadFailed,
        message = "Unable to read the ColorOS software version property",
        cause = exception,
        attributes = mapOf("scope" to "software_version"),
        occurrence = OccurrencePolicy.Once("software_version"),
    )
    Build.DISPLAY.orEmpty()
}

@Composable
private fun HomeScreenPreview(state: HomeScreenState) {
    val snackbarHostState = remember { SnackbarHostState() }
    HomeScreen(
        state = state,
        bottomPadding = 0.dp,
        snackbarHostState = snackbarHostState,
        onSyncRules = { _, _ -> },
        onRestartSystemUi = {},
    )
}

@Preview(
    name = "Home Screen Light",
    showBackground = true,
    widthDp = 393,
    heightDp = 852,
)
@Composable
private fun HomeScreenLightPreview() {
    C17NotifyReplaceTheme(darkTheme = false) {
        HomeScreenPreview(
            state = HomeScreenState(
                rulesCount = 128,
                enabledRulesCount = 96,
                rulesUpdatedAt = 1742861100000L,
                syncStage = RuleSyncStage.Idle,
            ),
        )
    }
}

@Preview(
    name = "Home Screen Dark",
    showBackground = true,
    widthDp = 393,
    heightDp = 852,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun HomeScreenDarkPreview() {
    C17NotifyReplaceTheme(darkTheme = true) {
        HomeScreenPreview(
            state = HomeScreenState(
                rulesCount = 256,
                enabledRulesCount = 180,
                rulesUpdatedAt = 1742861400000L,
                syncStage = RuleSyncStage.MirroringRemote,
            ),
        )
    }
}
