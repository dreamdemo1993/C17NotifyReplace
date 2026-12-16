package com.c17.notify.replace.hook.systemui

import android.app.Notification
import android.content.Context
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.media.session.MediaSession
import android.net.Uri
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import androidx.core.graphics.drawable.toBitmap
import androidx.core.os.BundleCompat
import com.c17.notify.replace.diagnostics.Diagnostics
import com.c17.notify.replace.hook.HookRegistrar
import com.c17.notify.replace.hook.icon.MediaNotificationDetector
import com.c17.notify.replace.hook.reflect.Reflection
import com.c17.notify.replace.hook.runtimeFailure
import java.lang.reflect.Method
import java.util.WeakHashMap

/**
 * Replaces the app icon of media surfaces that ColorOS renders outside notification rows:
 * the media player panel in the shade, the standalone player in Quick Settings, media Fluid Cloud
 * (Seedling) cards, and the media entries of the lock-screen capsule list.
 *
 * All of them load the app icon on a background coroutine and bind it on the main thread, so the
 * hooks replace the value right before the host writes its ImageView / produces its Icon / Uri,
 * mirroring the host's own cancel-and-rebind flow. The themed picture is whatever the panel rule
 * resolves — the desktop theme icon — so it matches the notification rows instead of the raw app
 * icon the host loads from `PackageManager`.
 */
internal class MediaPanelHooks(
    private val hooks: HookRegistrar,
    private val diagnostics: Diagnostics,
    private val configuration: SystemUiConfiguration,
    private val classLoader: ClassLoader,
) {
    private val appIconNotifications = WeakHashMap<Any, StatusBarNotification>()

    @Volatile
    private var fileUtilClass: Class<*>? = null

    @Volatile
    private var fileUtilConvertBitmapToUri: Method? = null

    fun install() {
        fileUtilClass = optional(FILE_UTIL_CLASS)
        fileUtilConvertBitmapToUri = fileUtilClass?.let { clazz ->
            Reflection.findMethodReturning(
                clazz,
                "convertBitmapToUri",
                Uri::class.java,
                Context::class.java,
                android.graphics.Bitmap::class.java,
                String::class.java,
            )
        }
        installEntryNotificationHook()
        installMediaPanelBinderHooks()
        installQsViewHolderHook()
        installFileUtilHooks()
        installSpotifyLoaderHook()
    }

    /** Called on SystemUI's main thread after a new configuration snapshot or a theme switch. */
    fun refresh() {
        refreshMediaPanelIcons()
        refreshQsMediaIcons()
    }

    private fun installEntryNotificationHook() {
        val entryClass = optional(NOTIFICATION_ENTRY) ?: return
        val setSbn = Reflection.findMethodReturning(
            entryClass,
            "setSbn",
            Void.TYPE,
            StatusBarNotification::class.java,
        ) ?: return
        hooks.install(setSbn, "systemui.media_panel.entry_set_sbn") { chain ->
            val result = chain.proceed()
            val sbn = chain.args.getOrNull(0) as? StatusBarNotification
            val entry = chain.instanceOrNull
            if (sbn != null && entry != null) {
                synchronized(appIconNotifications) { appIconNotifications[entry] = sbn }
            }
            result
        }
    }

    private fun installMediaPanelBinderHooks() {
        MEDIA_PANEL_BINDER_CLASSES.forEachIndexed { index, name ->
            val binderClass = optional(name) ?: return@forEachIndexed
            // The coroutine class number changes between releases; only the one that holds the
            // pending icon reference is the real binder.
            if (Reflection.findField(binderClass, "\$srcIcon") == null) return@forEachIndexed
            val invokeSuspend = findMethodByParamCount(binderClass, "invokeSuspend", 1)
                ?: return@forEachIndexed
            hooks.install(invokeSuspend, "systemui.media_panel.binder_$index") { chain ->
                try {
                    patchMediaPanelBinder(chain.instanceOrNull)
                } catch (exception: Throwable) {
                    diagnostics.runtimeFailure(
                        scope = "media_panel:binder",
                        message = "媒体面板图标替换失败，保留 ColorOS 原图标",
                        cause = exception,
                        revision = configuration.snapshot.revision,
                    )
                }
                chain.proceed()
            }
        }
    }

    private fun patchMediaPanelBinder(binder: Any?) {
        if (binder == null) return
        val snapshot = configuration.snapshot
        if (!snapshot.config.panelIconReplacementEnabled) return
        if (!snapshot.config.mediaNotifyIconEnabled) return
        if (!snapshot.resolver.panelThemeIconsEnabled()) return
        val srcIcon = Reflection.findField(binder.javaClass, "\$srcIcon")?.get(binder) ?: return
        val data = Reflection.findField(binder.javaClass, "\$data")?.get(binder) ?: return
        val panel = Reflection.findField(binder.javaClass, "\$this_apply")?.get(binder)
        val packageName = callString(data, "getPackageName") ?: return
        val key = callString(data, "getNotificationKey")
        val userId = callInt(data, "getUserId")
        val context = mediaPanelContext(panel) ?: systemUiContext() ?: return
        val themed = themedDrawable(context, packageName, key, userId) ?: return
        val element = Reflection.findField(srcIcon.javaClass, "element") ?: return
        element.isAccessible = true
        element.set(srcIcon, themed)
    }

    private fun installQsViewHolderHook() {
        val holderClass = optional(QS_MEDIA_VIEW_HOLDER_CLASS) ?: return
        // Kotlin's synthetic accessor is static and may be filtered by higher-level resolvers;
        // match it by name and arity straight off the declared methods.
        val method = findMethodByParamCount(holderClass, "access\$getAppIcon", 3) ?: return
        hooks.install(method, "systemui.media_panel.qs_app_icon") { chain ->
            val result = chain.proceed()
            if (result !is Drawable) return@install result
            val snapshot = configuration.snapshot
            if (!snapshot.config.panelIconReplacementEnabled) return@install result
            if (!snapshot.config.mediaNotifyIconEnabled) return@install result
            if (!snapshot.resolver.panelThemeIconsEnabled()) return@install result
            try {
                val holder = chain.args.getOrNull(0) ?: return@install result
                val data = Reflection.findAnyMethod(holder.javaClass, "getMediaData")?.invoke(holder)
                    ?: return@install result
                val packageName = callString(data, "getPackageName") ?: return@install result
                val context = viewHolderContext(holder) ?: systemUiContext() ?: return@install result
                themedDrawable(
                    context = context,
                    packageName = packageName,
                    key = callString(data, "getNotificationKey"),
                    userId = callInt(data, "getUserId"),
                ) ?: result
            } catch (exception: Throwable) {
                diagnostics.runtimeFailure(
                    scope = "media_panel:qs_app_icon",
                    message = "控制中心媒体图标替换失败，保留 ColorOS 原图标",
                    cause = exception,
                    revision = snapshot.revision,
                )
                result
            }
        }
    }

    private fun installFileUtilHooks() {
        val utilClass = fileUtilClass ?: return
        val loadAppIconToIcon = Reflection.findMethodReturning(
            utilClass,
            "loadAppIconToIcon",
            Icon::class.java,
            String::class.java,
            Integer::class.java,
        )
        loadAppIconToIcon?.let { method ->
            hooks.install(method, "systemui.media_panel.file_util_icon") { chain ->
                val snapshot = configuration.snapshot
                if (!snapshot.config.panelIconReplacementEnabled ||
                    !snapshot.config.mediaNotifyIconEnabled
                ) return@install chain.proceed()
                val context = systemUiContext() ?: return@install chain.proceed()
                val packageName = chain.args.getOrNull(0) as? String
                    ?: return@install chain.proceed()
                val userId = (chain.args.getOrNull(1) as? Number)?.toInt()
                val themed = themedDrawable(context, packageName, null, userId)
                    ?: return@install chain.proceed()
                val bitmap = runCatching { themed.toBitmap() }.getOrNull()
                    ?: return@install chain.proceed()
                Icon.createWithBitmap(bitmap)
            }
        }
        val loadAppIconToUri = Reflection.findMethodReturning(
            utilClass,
            "loadAppIconToUri",
            Uri::class.java,
            Context::class.java,
            null,
        )
        loadAppIconToUri?.let { method ->
            hooks.install(method, "systemui.media_panel.file_util_uri") { chain ->
                val snapshot = configuration.snapshot
                if (!snapshot.config.panelIconReplacementEnabled ||
                    !snapshot.config.mediaNotifyIconEnabled
                ) return@install chain.proceed()
                val context = chain.args.getOrNull(0) as? Context
                    ?: return@install chain.proceed()
                val data = chain.args.getOrNull(1) ?: return@install chain.proceed()
                val packageName = callString(data, "getPackageName")
                    ?: return@install chain.proceed()
                val themed = themedDrawable(
                    context = context,
                    packageName = packageName,
                    key = callString(data, "getNotificationKey"),
                    userId = callInt(data, "getUserId"),
                ) ?: return@install chain.proceed()
                uriOf(chain.instanceOrNull, context, themed, packageName)
                    ?: chain.proceed()
            }
        }
    }

    private fun installSpotifyLoaderHook() {
        val loaderClass = optional(SPOTIFY_APP_ICON_LOADER_CLASS) ?: return
        val load = Reflection.findMethodReturning(
            loaderClass,
            "load",
            String::class.java,
            null,
        ) ?: return
        hooks.install(load, "systemui.media_panel.spotify_loader") { chain ->
            val snapshot = configuration.snapshot
            if (!snapshot.config.panelIconReplacementEnabled ||
                !snapshot.config.mediaNotifyIconEnabled
            ) return@install chain.proceed()
            val context = systemUiContext() ?: return@install chain.proceed()
            val data = chain.args.getOrNull(0) ?: return@install chain.proceed()
            val packageName = callString(data, "getPackageName")
                ?: return@install chain.proceed()
            val themed = themedDrawable(
                context = context,
                packageName = packageName,
                key = callString(data, "getNotificationKey"),
                userId = callInt(data, "getUserId"),
            ) ?: return@install chain.proceed()
            val fileUtil = fileUtilInstance()
            uriOf(fileUtil, context, themed, packageName)?.toString()
                ?: chain.proceed()
        }
    }

    private fun uriOf(receiver: Any?, context: Context, themed: Drawable, packageName: String): Uri? {
        val convert = fileUtilConvertBitmapToUri ?: return null
        val target = receiver ?: fileUtilInstance() ?: return null
        val bitmap = runCatching { themed.toBitmap() }.getOrNull() ?: return null
        return runCatching {
            convert.invoke(target, context, bitmap, "${packageName}_app_icon.png") as? Uri
        }.getOrNull()
    }

    private fun fileUtilInstance(): Any? {
        val utilClass = fileUtilClass ?: return null
        return Reflection.findField(utilClass, "INSTANCE")?.get(null)
    }

    private fun themedDrawable(
        context: Context,
        packageName: String,
        key: String?,
        userId: Int?,
    ): Drawable? {
        val snapshot = configuration.snapshot
        if (!snapshot.config.panelIconReplacementEnabled) return null
        if (!snapshot.config.mediaNotifyIconEnabled) return null
        if (!snapshot.resolver.panelThemeIconsEnabled()) return null
        val sbn = notificationOfAppIcon(packageName, key, userId)
        if (sbn != null) {
            val plan = runCatching {
                snapshot.resolver.resolvePanelIconPlan(
                    context = context,
                    sbn = sbn,
                    originalSmallIcon = sbn.originalSmallIcon(diagnostics, snapshot.revision),
                    ignoreHostAvatar = true,
                )
            }.getOrNull()
            if (plan != null) return plan.drawable
        }
        return runCatching {
            snapshot.resolver.resolveThemeDrawableByPackage(context, packageName)
        }.getOrNull()
    }

    private fun notificationOfAppIcon(
        packageName: String,
        key: String? = null,
        userId: Int? = null,
    ): StatusBarNotification? {
        val notifications = synchronized(appIconNotifications) {
            appIconNotifications.values.toList()
        }.filter {
            it.packageName == packageName && (userId == null || it.userId == userId)
        }
        if (key != null) {
            notifications.firstOrNull { sbn ->
                sbn.key == key ||
                    "${sbn.packageName}${sbn.uid}${sbn.id}" == key ||
                    sessionTokenOf(sbn) == key
            }?.let { return it }
        }
        return notifications.firstOrNull {
            MediaNotificationDetector.isMediaNotificationAosp(it.notification)
        }
    }

    private fun sessionTokenOf(sbn: StatusBarNotification): String? = try {
        sbn.notification.extras?.let { extras ->
            BundleCompat.getParcelable(
                extras,
                Notification.EXTRA_MEDIA_SESSION,
                MediaSession.Token::class.java,
            )?.toString()
        }
    } catch (_: Throwable) {
        null
    }

    private fun mediaPanelContext(panel: Any?): Context? {
        if (panel == null) return null
        val holder = Reflection.findField(panel.javaClass, "mMediaViewHolder")?.get(panel)
            ?: return null
        val getAppIcon = Reflection.findAnyMethod(holder.javaClass, "getAppIcon") ?: return null
        val view = runCatching { getAppIcon.invoke(holder) as? View }.getOrNull() ?: return null
        return view.context
    }

    private fun viewHolderContext(holder: Any): Context? {
        val itemView = Reflection.findField(holder.javaClass, "itemView", View::class.java)
            ?.get(holder) as? View
        return itemView?.context
    }

    private fun callString(target: Any, name: String): String? {
        val method = Reflection.findAnyMethod(target.javaClass, name) ?: return null
        return runCatching { method.invoke(target) as? String }.getOrNull()
    }

    private fun callInt(target: Any, name: String): Int? {
        val method = Reflection.findAnyMethod(target.javaClass, name) ?: return null
        return runCatching { (method.invoke(target) as? Number)?.toInt() }.getOrNull()
    }

    private fun refreshMediaPanelIcons() {
        try {
            val dataClass = optional(MEDIA_PLAYER_DATA_CLASS) ?: return
            val instance = Reflection.findField(dataClass, "INSTANCE")?.get(null) ?: return
            val keys = runCatching {
                Reflection.findAnyMethod(instance.javaClass, "dataKeys")?.invoke(instance) as? Set<*>
            }.getOrNull() ?: return
            val getPlayer = findMethodByParamCount(instance.javaClass, "getMediaPlayer", 1) ?: return
            keys.toList().forEach { key ->
                if (key is String) {
                    runCatching {
                        val panel = getPlayer.invoke(instance, key) ?: return@runCatching
                        val mediaData = Reflection.findField(panel.javaClass, "mMediaData")?.get(panel)
                            ?: return@runCatching
                        val ext = Reflection.findField(panel.javaClass, "mExt")?.get(panel)
                            ?: return@runCatching
                        val bind = findMethodByParamCount(ext.javaClass, "proxyBindArtworkAndColors", 3)
                            ?: return@runCatching
                        bind.invoke(ext, mediaData, key, false)
                    }
                }
            }
        } catch (exception: Throwable) {
            diagnostics.runtimeFailure(
                scope = "media_panel:refresh_media",
                message = "刷新媒体面板图标失败，等待下一次媒体数据更新",
                cause = exception,
                revision = configuration.snapshot.revision,
            )
        }
    }

    private fun refreshQsMediaIcons() {
        try {
            val windowManagerGlobal = optional(WINDOW_MANAGER_GLOBAL_CLASS) ?: return
            val instance = windowManagerGlobal.getMethod("getInstance").invoke(null) ?: return
            val getWindowViews = Reflection.findAnyMethod(instance.javaClass, "getWindowViews")
                ?: return
            val views = runCatching { getWindowViews.invoke(instance) as? List<*> }.getOrNull()
                ?: return
            fun refresh(view: View) {
                if (view.javaClass.name == QS_MEDIA_DETAIL_PANEL_CLASS) {
                    val adapter = Reflection.findField(view.javaClass, "adapter")?.get(view) ?: return
                    val holders = Reflection.findField(adapter.javaClass, "mViewHolderList")
                        ?.get(adapter) as? List<*> ?: return
                    holders.forEach { holder ->
                        if (holder == null) return@forEach
                        runCatching {
                            val mediaData = Reflection.findAnyMethod(holder.javaClass, "getMediaData")
                                ?.invoke(holder) ?: return@runCatching
                            val bind = findMethodByParamCount(holder.javaClass, "bindMediaIcon", 1)
                                ?: return@runCatching
                            bind.invoke(holder, mediaData)
                        }
                    }
                } else if (view is ViewGroup) {
                    for (index in 0 until view.childCount) {
                        val child = view.getChildAt(index) as? View ?: continue
                        refresh(child)
                    }
                }
            }
            views.forEach { view -> if (view is View) refresh(view) }
        } catch (exception: Throwable) {
            diagnostics.runtimeFailure(
                scope = "media_panel:refresh_qs",
                message = "刷新控制中心媒体图标失败，等待下一次媒体面板重绑",
                cause = exception,
                revision = configuration.snapshot.revision,
            )
        }
    }

    private fun findMethodByParamCount(clazz: Class<*>, name: String, count: Int): Method? {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            current.declaredMethods.firstOrNull {
                it.name == name && it.parameterTypes.size == count && !it.isBridge
            }?.let {
                it.isAccessible = true
                return it
            }
            current = current.superclass
        }
        return null
    }

    private fun systemUiContext(): Context? = try {
        Class.forName("android.app.ActivityThread")
            .getDeclaredMethod("currentApplication")
            .invoke(null) as? Context
    } catch (_: Throwable) {
        null
    }

    private fun optional(name: String): Class<*>? = try {
        Class.forName(name, false, classLoader)
    } catch (_: Throwable) {
        null
    }

    private companion object {
        const val NOTIFICATION_ENTRY =
            "com.android.systemui.statusbar.notification.collection.NotificationEntry"
        const val QS_MEDIA_VIEW_HOLDER_CLASS =
            "com.oplus.systemui.qs.media.OplusMediaViewPagerAdapter\$OplusMediaViewHolder"
        const val QS_MEDIA_DETAIL_PANEL_CLASS =
            "com.oplus.systemui.qs.media.OplusQsMediaDetailPanelDialog"
        const val FILE_UTIL_CLASS = "com.oplus.systemui.media.seedling.utils.FileUtil"
        const val SPOTIFY_APP_ICON_LOADER_CLASS =
            "com.oplus.systemui.media.seedling.client.browser.spotify.SpotifyAppIconLoader"
        const val MEDIA_PLAYER_DATA_CLASS =
            "com.android.systemui.media.controls.ui.controller.MediaPlayerData"
        const val WINDOW_MANAGER_GLOBAL_CLASS = "android.view.WindowManagerGlobal"
        val MEDIA_PANEL_BINDER_CLASSES = listOf(
            "com.oplus.systemui.media.controls.ui.MediaControlPanelExtImp\$proxyBindArtworkAndColors\$1\$1\$2",
            "com.oplus.systemui.media.controls.ui.MediaControlPanelExtImp\$proxyBindArtworkAndColors\$1\$1\$1",
        )
    }
}
