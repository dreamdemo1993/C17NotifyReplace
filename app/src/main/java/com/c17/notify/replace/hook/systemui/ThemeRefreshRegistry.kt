package com.c17.notify.replace.hook.systemui

import com.c17.notify.replace.diagnostics.Diagnostics
import com.c17.notify.replace.hook.reflect.Reflection
import com.c17.notify.replace.hook.runtimeFailure

/**
 * Rebuilds icons that SystemUI caches on `NotificationEntry` (status bar, AOD, lock-screen list)
 * after the system theme or desktop icon style changed.
 *
 * Rebinding the visible notification views alone only repaints the shade rows: every icon the
 * host already handed to [com.android.systemui.statusbar.notification.icon.IconManager] stays on
 * the previous theme until the notification is posted again. Calling the host's own
 * `updateIcons(entry, false)` for each live entry is exactly what
 * `IconManager.recalculateForImportantConversationChange` does: it clears the cached descriptors
 * and asks for them again, so none of the module has to render anything itself.
 */
internal object ThemeRefreshRegistry {

    @Volatile
    private var iconManager: Any? = null

    fun attachIconManager(instance: Any?) {
        if (instance != null) iconManager = instance
    }

    fun refreshEntryIcons(diagnostics: Diagnostics, revision: Long) {
        val manager = iconManager ?: return
        try {
            val managerClass = manager.javaClass
            val collection = Reflection.findField(managerClass, "notifCollection")
                ?.get(manager) ?: return
            val getAllNotifs = Reflection.findAnyMethod(collection.javaClass, "getAllNotifs")
                ?: return
            val entries = getAllNotifs.invoke(collection) as? Collection<*> ?: return
            val entryClass = runCatching {
                Class.forName(
                    "com.android.systemui.statusbar.notification.collection.NotificationEntry",
                    false,
                    managerClass.classLoader,
                )
            }.getOrNull() ?: entries.firstOrNull()?.javaClass ?: return
            val updateIcons = Reflection.findMethodReturning(
                managerClass,
                "updateIcons",
                Void.TYPE,
                entryClass,
                Boolean::class.javaPrimitiveType,
            ) ?: return
            entries.forEach { entry ->
                if (entry == null) return@forEach
                runCatching { updateIcons.invoke(manager, entry, false) }
            }
        } catch (exception: Throwable) {
            diagnostics.runtimeFailure(
                scope = "theme_change:refresh_entry_icons",
                message = "主题切换后重建通知图标描述失败，等待下次通知更新",
                cause = exception,
                revision = revision,
            )
        }
    }
}
