package com.c17.notify.replace.hook.icon

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import java.util.Base64

/**
 * LSPosed 的「Xposed 模块已更新」通知图标。
 *
 * 2026-12-17：主题引擎按 `org.lsposed.manager` 查不到包（LSPosed Manager 注入在
 * com.android.shell 进程里，不是独立安装包），也按 `com.android.shell` 的 ActivityInfo
 * 取图标拿不到主题版本（20:18/21:12 日志 stage=package_info）。所以直接用用户提供的
 * LSPosed launcher 图标（`ic_lsposed_launcher.png`，512x512，内嵌为 base64 常量，
 * hook 跑在 SystemUI 进程里不需要模块资源也能解码），再套 **当前主题的真实遮罩**
 * （由 ThemeIconProvider 从主题图标的 alpha 通道提取，不自己画形状）。
 */
internal object LsposedIcon {

    /** 解码后的 launcher 原图（ARGB）。 */
    private val launcherBitmap: Bitmap? by lazy {
        try {
            val bytes = Base64.getDecoder().decode(LAUNCHER_PNG_BASE64)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Throwable) {
            null
        }
    }

    /** 带真实主题遮罩的位图，尺寸同 launcher（512x512）。由 [themedDrawable] 按需计算并缓存。 */
    private var maskedWithTheme: Bitmap? = null

    /** 遮罩来源：主题遮罩位图（alpha 形状）。null 时不套遮罩，直接用原图。 */
    private var themeMaskSource: Bitmap? = null

    /** 通知栏/面板用的 drawable：原图叠当前主题遮罩（不再自己画形状）。 */
    fun themedDrawable(context: Context, themeMask: Bitmap?): Drawable? {
        val source = launcherBitmap ?: return null
        val masked = maskedBitmap(source, themeMask)
        return masked?.let { BitmapDrawable(context.resources, it) }
    }

    /** 原始 launcher 图标（不套遮罩），给不需要遮罩的地方兜底。 */
    fun launcherDrawable(context: Context): Drawable? =
        launcherBitmap?.let { BitmapDrawable(context.resources, it) }

    private fun maskedBitmap(source: Bitmap, themeMask: Bitmap?): Bitmap? {
        if (themeMask == null) {
            // 当前主题遮罩拿不到：不自己画形状，直接用 launcher 原图。
            return source
        }
        if (themeMask === themeMaskSource && maskedWithTheme != null) {
            return maskedWithTheme
        }
        val result = applyThemeMask(source, themeMask) ?: source
        themeMaskSource = themeMask
        maskedWithTheme = result
        return result
    }

    /**
     * 真实主题遮罩：用主题图标的 alpha 形状（ThemeIconProvider 提取）按 SRC_IN 叠到 launcher 上。
     * 遮罩位图先缩放到 launcher 尺寸，再以 SRC_IN 相乘，保留 launcher 的像素、只取遮罩形状。
     */
    private fun applyThemeMask(source: Bitmap, mask: Bitmap): Bitmap? {
        val side = minOf(source.width, source.height)
        if (side <= 0) return null
        val square = if (source.width == source.height) {
            source
        } else {
            val left = (source.width - side) / 2
            val top = (source.height - side) / 2
            Bitmap.createBitmap(source, left, top, side, side)
        }
        val scaledMask = if (mask.width == side && mask.height == side) {
            mask
        } else {
            Bitmap.createScaledBitmap(mask, side, side, true)
        }
        val result = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        canvas.drawBitmap(square, 0f, 0f, null)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_IN)
        }
        canvas.drawBitmap(scaledMask, 0f, 0f, paint)
        return result
    }

    /** 512x512 的 LSPosed launcher PNG（base64）。 */
    private val LAUNCHER_PNG_BASE64 =
        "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" +
        "SuQmCC"
}
