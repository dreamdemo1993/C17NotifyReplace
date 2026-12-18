package com.c17.notify.replace.ui.component

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.c17.notify.replace.ui.component.blur.rememberBlurBackdrop
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop

/**
 * 页面级玻璃态 backdrop 的宿主组件。
 *
 * 结构参照 Flyna 0.2.0 的 `GlassBackdrop.kt`：
 * - [LocalPageBackdrop] 让弹窗、下拉菜单采样「包含顶底栏的完整画面」；
 * - [LocalTopAppBarBackdrop] 给 GlassTopAppBar 提供采样源；
 * - [captureBackdrop] 标记需要被采样（layerBackdrop）的内容层。
 */

/** 顶栏 backdrop 来源。GlassTopAppBar 在顶栏滚动到内容之上时采样它。 */
val LocalTopAppBarBackdrop = staticCompositionLocalOf<LayerBackdrop?> { null }

/** 弹窗/下拉菜单采样用的整页 backdrop。 */
val LocalPageBackdrop = staticCompositionLocalOf<LayerBackdrop?> { null }

/** 顶栏标题透明度（用于滚动时渐显/渐隐）。 */
val LocalTopAppBarTitleAlpha = staticCompositionLocalOf<() -> Float> { { 1f } }

/** 顶栏中央内容避让起点（用于侧边导航栏展开时让出空间）。 */
val LocalTopAppBarCenterObstructionStart = compositionLocalOf { Dp.Unspecified }

/** 顶栏内容的起始内边距（用于宽屏侧边导航栏后移顶栏）。 */
val LocalTopBarStartInset = staticCompositionLocalOf<() -> Dp> { { 0.dp } }

/** 将某个内容层标记为 [backdrop] 的采样源；backdrop 为空时直接原样返回。 */
fun Modifier.captureBackdrop(backdrop: LayerBackdrop?): Modifier =
    if (backdrop == null) this else layerBackdrop(backdrop)

/**
 * 为页面提供 [LocalPageBackdrop]，使弹窗与底部抽屉采样含顶底栏的完整画面，
 * 同时隔离弹层宿主（root Scaffold popupHost = {}）避免自采样。
 */
@Composable
fun PageBackdropBox(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    if (LocalPageBackdrop.current != null) {
        Box(modifier = modifier) { content() }
        return
    }
    val pageBackdrop = rememberBlurBackdrop()
    CompositionLocalProvider(LocalPageBackdrop provides pageBackdrop) {
        Box(modifier = modifier.captureBackdrop(pageBackdrop)) {
            content()
        }
    }
}

/** 把 [backdrop] 提供给 [LocalTopAppBarBackdrop]。 */
@Composable
fun TopBarBackdropProvider(
    backdrop: LayerBackdrop?,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalTopAppBarBackdrop provides backdrop, content = content)
}
