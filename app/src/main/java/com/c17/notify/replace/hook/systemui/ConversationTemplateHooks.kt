package com.c17.notify.replace.hook.systemui

import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.Drawable
import android.service.notification.StatusBarNotification
import android.view.View
import android.widget.ImageView
import com.c17.notify.replace.diagnostics.Diagnostics
import com.c17.notify.replace.hook.HookRegistrar
import com.c17.notify.replace.hook.memberMissing
import com.c17.notify.replace.hook.reflect.Reflection
import com.c17.notify.replace.hook.runtimeFailure

/**
 * ColorOS 16+ renders conversation (MessagingStyle) notifications with
 * `NotificationConversationTemplateViewWrapper`, whose `onContentUpdated(ExpandableNotificationRow)`
 * rewrites the header icon and its separate `conversationBadgeBg` plate on every content update —
 * the module's header hooks don't cover this template wrapper. Re-apply the panel plan after the
 * host refresh, strip the plate, and leave the host's own avatar composition alone.
 */
internal class ConversationTemplateHooks(
    private val hooks: HookRegistrar,
    private val diagnostics: Diagnostics,
    private val configuration: SystemUiConfiguration,
    private val classLoader: ClassLoader,
) {
    fun install() {
        val wrapperClass = optional(WRAPPER_CLASS) ?: return
        val rowClass = optional(EXPANDABLE_ROW) ?: return
        val entryClass = optional(NOTIFICATION_ENTRY) ?: return
        val onContentUpdated = Reflection.findMethodReturning(
            wrapperClass,
            "onContentUpdated",
            Void.TYPE,
            rowClass,
        ) ?: return
        val getIcon = Reflection.findMethodReturning(wrapperClass, "getIcon", ImageView::class.java)
        val getEntry = Reflection.findMethodReturning(rowClass, "getEntry", entryClass)
        val getSbn = Reflection.findMethodReturning(
            entryClass,
            "getSbn",
            StatusBarNotification::class.java,
        )
        val badgeBackground = Reflection.findField(wrapperClass, "conversationBadgeBg", View::class.java)
        if (getIcon == null || getEntry == null || getSbn == null) {
            diagnostics.memberMissing(
                scope = "systemui:conversation_template",
                message = "会话模板成员不完整，跳过会话通知头部图标替换",
            )
            return
        }
        hooks.install(onContentUpdated, "systemui.panel.conversation_template") { chain ->
            val result = chain.proceed()
            try {
                val wrapper = chain.instanceOrNull ?: return@install result
                val row = chain.args.getOrNull(0) ?: return@install result
                val iconView = getIcon.invoke(wrapper) as? ImageView ?: return@install result
                val entry = getEntry.invoke(row) ?: return@install result
                val sbn = getSbn.invoke(entry) as? StatusBarNotification ?: return@install result
                styleConversationIcon(iconView, wrapper, sbn, badgeBackground)
            } catch (exception: Throwable) {
                diagnostics.runtimeFailure(
                    scope = "panel:conversation_template",
                    message = "会话通知模板头部图标替换失败，保留 ColorOS 原图标",
                    cause = exception,
                    revision = configuration.snapshot.revision,
                )
            }
            result
        }
    }

    private fun styleConversationIcon(
        iconView: ImageView,
        wrapper: Any,
        sbn: StatusBarNotification,
        badgeBackgroundField: java.lang.reflect.Field?,
    ) {
        val snapshot = configuration.snapshot
        if (!snapshot.config.panelIconReplacementEnabled) return
        if (!snapshot.resolver.panelThemeIconsEnabled()) return
        val context = iconView.context
        if (!snapshot.resolver.shouldProcessPanelNotification(context, sbn)) return
        // A picked personal-message row belongs to the host's avatar composition; the template
        // wrapper keeps the sender photo there and every local copy of that mask came out wrong.
        if (snapshot.resolver.shouldKeepNativePanelAvatar(sbn)) return
        val plan = snapshot.resolver.resolvePanelIconPlan(
            context = context,
            sbn = sbn,
            originalSmallIcon = sbn.originalSmallIcon(diagnostics, snapshot.revision),
            ignoreHostAvatar = true,
        )
        val drawable: Drawable
        val tintColor: Int?
        if (plan != null) {
            drawable = plan.drawable
            tintColor = plan.tintColor
        } else {
            drawable = snapshot.resolver.resolvePanelThemeDrawable(context, sbn) ?: return
            tintColor = null
        }
        if (!configuration.isCurrent(snapshot)) return
        iconView.clipToOutline = false
        iconView.background = null
        iconView.setPadding(0, 0, 0, 0)
        iconView.colorFilter = null
        iconView.imageTintList = null
        iconView.setImageDrawable(drawable)
        tintColor?.let { tint ->
            iconView.colorFilter = PorterDuffColorFilter(tint, PorterDuff.Mode.SRC_IN)
        }
        // The separate background plate is kept only for the stock important-conversation
        // animation; hide its drawing without removing the view.
        badgeBackgroundField?.let { field ->
            runCatching { (field.get(wrapper) as? View)?.alpha = 0f }
        }
    }

    private fun optional(name: String): Class<*>? = try {
        Class.forName(name, false, classLoader)
    } catch (_: Throwable) {
        null
    }

    private companion object {
        const val WRAPPER_CLASS =
            "com.android.systemui.statusbar.notification.row.wrapper.NotificationConversationTemplateViewWrapper"
        const val EXPANDABLE_ROW =
            "com.android.systemui.statusbar.notification.row.ExpandableNotificationRow"
        const val NOTIFICATION_ENTRY =
            "com.android.systemui.statusbar.notification.collection.NotificationEntry"
    }
}
