package com.c17.notify.replace.hook.systemui

import android.content.SharedPreferences
import android.service.notification.StatusBarNotification
import com.c17.notify.replace.diagnostics.DiagnosticEvent
import com.c17.notify.replace.diagnostics.DiagnosticLevel
import com.c17.notify.replace.diagnostics.Diagnostics
import com.c17.notify.replace.diagnostics.OccurrencePolicy
import com.c17.notify.replace.hook.HookRegistrar
import com.c17.notify.replace.hook.icon.OplusIconConfigurationReader
import com.c17.notify.replace.hook.icon.ThemeIconProvider
import com.c17.notify.replace.hook.installationFailure
import com.c17.notify.replace.hook.memberMissing
import com.c17.notify.replace.hook.runtimeFailure
import com.highcapable.yukihookapi.hook.xposed.file.YukiHookSharedFiles
import org.lsposed.hiddenapibypass.HiddenApiBypass

internal class SystemUiRuntime(
    private val openConfigPreferences: () -> SharedPreferences,
    private val sharedFiles: YukiHookSharedFiles,
    private val hooks: HookRegistrar,
    private val diagnostics: Diagnostics,
    private val processName: String,
) {
    fun install(classLoader: ClassLoader) {
        // The host class that composes the notification's app icon moves between ColorOS releases,
        // so it is located by walking the loaded dex names — that needs internals Android hides.
        runCatching {
            HiddenApiBypass.addHiddenApiExemptions(
                "Ldalvik/system/BaseDexClassLoader;",
                "Ldalvik/system/DexPathList;",
                "Ldalvik/system/DexFile;",
            )
        }
        val iconConfiguration = OplusIconConfigurationReader(diagnostics)
        val themeIcons = ThemeIconProvider(diagnostics, iconConfiguration)
        // Lives as long as the process: SystemUI shares this heap, and a host OOM takes the whole
        // shade down with it (2026-11-10 16:10). See SystemUiHeapWatchdog for what it leaves behind.
        SystemUiHeapWatchdog.start(diagnostics, themeIcons)
        val configuration = SystemUiConfiguration(
            openConfigPreferences = openConfigPreferences,
            sharedFiles = sharedFiles,
            diagnostics = diagnostics,
            processName = processName,
            themeIcons = themeIcons,
            iconConfiguration = iconConfiguration,
        )
        var refreshBridge: NotificationRefreshBridge? = null
        var mediaPanelHooks: MediaPanelHooks? = null
        var fluidCloudHooks: FluidCloudHooks? = null

        // Register before reflection discovery so no committed revision can be missed during setup.
        configuration.start { snapshot ->
            refreshBridge?.let { refresh ->
                runPublishedTask(snapshot, "notification_refresh") {
                    refresh.refresh(snapshot.revision)
                }
            }
            mediaPanelHooks?.let { media ->
                runPublishedTask(snapshot, "media_panel") {
                    media.refresh()
                }
            }
            fluidCloudHooks?.let { fluid ->
                runPublishedTask(snapshot, "fluid_cloud") {
                    fluid.refresh()
                }
            }
        }

        installFeature("refresh") {
            refreshBridge = NotificationRefreshBridge(
                hooks = hooks,
                diagnostics = diagnostics,
                members = SystemUiMembers.resolveRefresh(classLoader),
            ).also(NotificationRefreshBridge::install)
        }

        installFeature("use_app_icon") {
            // Always false: when two conversations post at once ColorOS replaces the small icon of
            // the first row with the raw app icon, which hides the contact avatar the module wants
            // to keep. Letting the notification keep its own small icon keeps the avatar visible.
            // The status bar colourability path still honours `shouldKeepHostAppIconBehavior()`.
            val utilityPredicate = SystemUiMembers.resolveUseAppIcon(classLoader)
            utilityPredicate?.let { method ->
                hooks.install(method, "systemui.useAppIconForSmallIcon") { _ -> false }
            } ?: diagnostics.memberMissing(
                scope = "systemui:use_app_icon",
                message = "未找到 useAppIconForSmallIcon(Notification): boolean，跳过 ColorOS 应用图标策略",
            )

            val entryMembers = SystemUiMembers.resolveEntryUseAppIcon(classLoader)
            if (utilityPredicate != null && entryMembers != null) {
                hooks.install(
                    entryMembers.predicate,
                    "systemui.useAppIconForSmallIcon.entry",
                ) { chain ->
                    val extension = chain.instanceOrNull ?: return@install chain.proceed()
                    val currentResult = try {
                        val entry = entryMembers.getBase.invoke(extension)
                        val sbn = entry?.let {
                            entryMembers.notificationEntryGetSbn.invoke(it) as? StatusBarNotification
                        }
                        utilityPredicate.invoke(null, sbn?.notification) as? Boolean
                    } catch (exception: Throwable) {
                        diagnostics.runtimeFailure(
                            scope = "systemui:use_app_icon:entry",
                            message = "读取通知当前应用图标策略失败，交回 ColorOS 缓存结果",
                            cause = exception,
                            revision = configuration.snapshot.revision,
                        )
                        null
                    }
                    currentResult ?: chain.proceed()
                }
            } else {
                diagnostics.memberMissing(
                    scope = "systemui:use_app_icon:entry",
                    message = "未找到 OplusNotificationEntryExImpl 应用图标判定成员，现有通知可能等待自然更新",
                )
            }
        }

        installFeature("status_bar") {
            SystemUiMembers.resolveStatusBar(classLoader, diagnostics)?.let { members ->
                StatusBarHooks(
                    hooks = hooks,
                    diagnostics = diagnostics,
                    configuration = configuration,
                ).install(members)
            }
        }

        // Must come after "refresh": the theme switch only decides *when* to rebind, the bridge
        // above owns *how*. A missing bridge leaves the flag observed but the rows untouched.
        installFeature("theme_change") {
            SystemUiMembers.resolveThemeChange(classLoader, diagnostics)?.let { members ->
                ThemeChangeRefreshHooks(
                    hooks = hooks,
                    diagnostics = diagnostics,
                    configuration = configuration,
                    themeIcons = themeIcons,
                    members = members,
                    refreshViews = { revision -> refreshBridge?.refresh(revision) },
                    onThemeChanged = { mediaPanelHooks?.refresh() },
                ).install()
            }
        }

        installFeature("panel") {
            SystemUiMembers.resolvePanel(classLoader, diagnostics)?.let { members ->
                NotificationPanelHooks(
                    hooks = hooks,
                    diagnostics = diagnostics,
                    configuration = configuration,
                    members = members,
                ).install()
            }
        }

        // Fluid cloud (Pantanal Seedling) app-icon replacement. Kept separate from "panel" so a
        // renamed Seedling container only disables this feature.
        installFeature("fluid_cloud") {
            SystemUiMembers.resolveFluidCloud(classLoader, diagnostics)?.let { members ->
                diagnostics.report(
                    level = DiagnosticLevel.Info,
                    event = DiagnosticEvent.FluidCloudProbe,
                    message = "流体云图标替换：观测点已解析",
                    attributes = mapOf(
                        "container" to members.containerAttached.declaringClass.name,
                        "bundles" to members.pluginBundles.size.toString(),
                        "cards" to members.cardCallbacks.size.toString(),
                        "addView" to (members.addView != null).toString(),
                    ),
                    occurrence = OccurrencePolicy.Once("fluid_cloud:resolved"),
                )
                FluidCloudHooks(
                    hooks = hooks,
                    diagnostics = diagnostics,
                    configuration = configuration,
                    members = members,
                ).also {
                    it.install()
                    fluidCloudHooks = it
                }
            }
        }

        installFeature("conversation_template") {
            ConversationTemplateHooks(
                hooks = hooks,
                diagnostics = diagnostics,
                configuration = configuration,
                classLoader = classLoader,
            ).install()
        }

        installFeature("media_panel") {
            mediaPanelHooks = MediaPanelHooks(
                hooks = hooks,
                diagnostics = diagnostics,
                configuration = configuration,
                classLoader = classLoader,
            ).also(MediaPanelHooks::install)
        }

        installFeature("aod") {
            SystemUiMembers.resolveAod(classLoader, diagnostics)?.let { members ->
                AodNotificationHooks(
                    hooks = hooks,
                    diagnostics = diagnostics,
                    configuration = configuration,
                    members = members,
                ).install()
            }
        }

        installFeature("lockscreen_capsule") {
            SystemUiMembers.resolveLockScreenCapsule(classLoader, diagnostics)?.let { members ->
                LockScreenCapsuleHooks(
                    hooks = hooks,
                    diagnostics = diagnostics,
                    configuration = configuration,
                    members = members,
                ).install()
            }
        }

        installFeature("fullscreen_banner") {
            SystemUiMembers.resolveFullScreenBanner(classLoader, diagnostics)?.let { members ->
                FullScreenBannerHooks(
                    hooks = hooks,
                    diagnostics = diagnostics,
                    configuration = configuration,
                    members = members,
                ).install()
            }
        }
    }

    private inline fun runPublishedTask(
        snapshot: RuntimeSnapshot,
        feature: String,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (exception: Throwable) {
            diagnostics.runtimeFailure(
                scope = "config:on_published:$feature",
                message = "配置快照已发布，但关联功能刷新失败：$feature",
                cause = exception,
                revision = snapshot.revision,
            )
        }
    }

    private inline fun installFeature(feature: String, block: () -> Unit) {
        try {
            block()
        } catch (exception: Throwable) {
            diagnostics.installationFailure(
                scope = "systemui:feature:$feature",
                message = "SystemUI 功能初始化失败，已独立降级：$feature",
                cause = exception,
            )
        }
    }
}
