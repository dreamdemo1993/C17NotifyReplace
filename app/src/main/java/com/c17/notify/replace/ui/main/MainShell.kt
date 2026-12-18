package com.c17.notify.replace.ui.main

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import com.c17.notify.replace.R
import com.c17.notify.replace.ui.component.PageBackdropBox
import com.c17.notify.replace.ui.component.blur.BlurredBar
import com.c17.notify.replace.ui.component.blur.rememberBlurBackdrop
import com.c17.notify.replace.ui.component.captureBackdrop
import com.c17.notify.replace.ui.component.glass.GlassIcons
import com.c17.notify.replace.ui.liquid.IosLiquidGlassNavigationBar
import com.c17.notify.replace.ui.theme.BottomBarMode
import com.c17.notify.replace.ui.theme.FloatingBottomBarStyle
import com.c17.notify.replace.ui.theme.ThemeConfig
import top.yukonga.miuix.kmp.basic.NavigationBar
import top.yukonga.miuix.kmp.basic.NavigationBarDisplayMode
import top.yukonga.miuix.kmp.basic.NavigationBarItem
import top.yukonga.miuix.kmp.basic.NavigationItem
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SnackbarHost
import top.yukonga.miuix.kmp.basic.SnackbarHostState
import top.yukonga.miuix.kmp.glass.GlassNavigationBar
import top.yukonga.miuix.kmp.glass.GlassNavigationItem
import top.yukonga.miuix.kmp.theme.MiuixTheme

enum class MainTab(
    val index: Int,
    val labelRes: Int,
) {
    Home(0, R.string.tab_home),
    Rules(1, R.string.tab_rules),
    Settings(2, R.string.tab_settings),
    ;

    /** Glass 图标集（与 Flyna 0.2.0 底部导航一致）。 */
    val icon: ImageVector
        get() = when (this) {
            Home -> GlassIcons.HomeFill
            Rules -> GlassIcons.ListView
            Settings -> GlassIcons.SettingsFill
        }

    companion object {
        val all = arrayOf(Home, Rules, Settings)
    }
}

class MainTabSlot(
    val content: @Composable (bottomPadding: Dp) -> Unit,
)

@Composable
fun MainShell(
    home: MainTabSlot,
    rules: MainTabSlot,
    about: MainTabSlot,
    snackbarHostState: SnackbarHostState,
    rulesIsRootNavigation: Boolean,
    settingsIsRootNavigation: Boolean,
    themeConfig: ThemeConfig,
) {
    val tabs = MainTab.all
    val pagerState = rememberPagerState(pageCount = { tabs.size })
    val mainPagerState = rememberMainPagerState(pagerState)
    val slots = arrayOf(home, rules, about)
    val bottomBarBackdrop = rememberBlurBackdrop()
    val navigationItems = tabs.map { tab ->
        NavigationItem(label = stringResource(tab.labelRes), icon = tab.icon)
    }

    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.collect {
            mainPagerState.syncPage()
        }
    }

    val bottomBarBlurActive = bottomBarBackdrop != null
    val barColor = if (bottomBarBlurActive) Color.Transparent else MiuixTheme.colorScheme.surface
    val bottomBarDisplayMode = when (themeConfig.bottomBarMode) {
        BottomBarMode.IconAndText -> NavigationBarDisplayMode.IconAndText
        BottomBarMode.IconOnly -> NavigationBarDisplayMode.IconOnly
    }
    val showBottomBarLabels = themeConfig.bottomBarMode == BottomBarMode.IconAndText
    val hideBottomBar by remember(mainPagerState, rulesIsRootNavigation, settingsIsRootNavigation) {
        derivedStateOf {
            when (mainPagerState.selectedPage) {
                MainTab.Rules.index -> !rulesIsRootNavigation
                MainTab.Settings.index -> !settingsIsRootNavigation
                else -> false
            }
        }
    }
    val currentTabIsRootNavigation by remember(mainPagerState, rulesIsRootNavigation, settingsIsRootNavigation) {
        derivedStateOf {
            when (mainPagerState.selectedPage) {
                MainTab.Rules.index -> rulesIsRootNavigation
                MainTab.Settings.index -> settingsIsRootNavigation
                else -> true
            }
        }
    }

    MainScreenBackHandler(
        mainPagerState = mainPagerState,
        isRootNavigation = currentTabIsRootNavigation,
        predictiveBackToHomeEnabled = themeConfig.predictiveBackToHomeEnabled,
    )

    // 根 Scaffold 透明且位于 PageBackdropBox 之外，承担全屏弹层宿主并避免自采样。
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { _ ->
        PageBackdropBox(modifier = Modifier.fillMaxSize()) {
            Scaffold(
                modifier = Modifier.fillMaxSize(),
                popupHost = {},
                bottomBar = {
                    if (!hideBottomBar) {
                        if (themeConfig.floatingBottomBar) {
                            if (themeConfig.floatingBottomBarStyle == FloatingBottomBarStyle.IosLike) {
                                IosLiquidGlassNavigationBar(
                                    items = navigationItems,
                                    selectedIndex = mainPagerState.selectedPage.coerceIn(0, tabs.lastIndex),
                                    onItemClick = mainPagerState::animateToPage,
                                    backdrop = bottomBarBackdrop,
                                    isBlurActive = bottomBarBlurActive,
                                    showLabels = showBottomBarLabels,
                                    modifier = Modifier.padding(horizontal = 24.dp),
                                )
                            } else {
                                val glassItems = tabs.map { tab ->
                                    GlassNavigationItem(
                                        icon = tab.icon,
                                        label = if (showBottomBarLabels) stringResource(tab.labelRes) else null,
                                        contentDescription = stringResource(tab.labelRes),
                                    )
                                }
                                GlassNavigationBar(
                                    items = glassItems,
                                    selectedIndex = mainPagerState.selectedPage.coerceIn(0, tabs.lastIndex),
                                    onSelect = { mainPagerState.animateToPage(it) },
                                    backdrop = bottomBarBackdrop,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 24.dp),
                                )
                            }
                        } else {
                            BlurredBar(backdrop = bottomBarBackdrop, blurActive = bottomBarBlurActive) {
                                NavigationBar(
                                    color = barColor,
                                    mode = bottomBarDisplayMode,
                                ) {
                                    navigationItems.forEachIndexed { index, item ->
                                        NavigationBarItem(
                                            selected = mainPagerState.selectedPage == index,
                                            onClick = { mainPagerState.animateToPage(index) },
                                            icon = item.icon,
                                            label = item.label,
                                        )
                                    }
                                }
                            }
                        }
                    }
                },
                snackbarHost = { SnackbarHost(snackbarHostState) },
            ) { padding ->
                HorizontalPager(
                    modifier = Modifier
                        .fillMaxSize()
                        .captureBackdrop(bottomBarBackdrop),
                    state = pagerState,
                    userScrollEnabled = currentTabIsRootNavigation,
                    beyondViewportPageCount = 2,
                ) { index ->
                    slots[index].content(padding.calculateBottomPadding())
                }
            }
        }
    }
}

@Composable
private fun MainScreenBackHandler(
    mainPagerState: MainPagerState,
    isRootNavigation: Boolean,
    predictiveBackToHomeEnabled: Boolean,
) {
    val enabled by remember(mainPagerState, isRootNavigation, predictiveBackToHomeEnabled) {
        derivedStateOf {
            predictiveBackToHomeEnabled &&
                isRootNavigation &&
                mainPagerState.selectedPage != MainTab.Home.index
        }
    }
    val navigationEventState = rememberNavigationEventState(NavigationEventInfo.None)

    NavigationBackHandler(
        state = navigationEventState,
        isBackEnabled = enabled,
        onBackCompleted = { mainPagerState.animateToPage(MainTab.Home.index) },
    )
}
