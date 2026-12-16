package com.c17.notify.replace.hook.mcs

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.Uri
import com.c17.notify.replace.diagnostics.DiagnosticEvent
import com.c17.notify.replace.diagnostics.DiagnosticLevel
import com.c17.notify.replace.diagnostics.Diagnostics
import com.c17.notify.replace.diagnostics.OccurrencePolicy
import com.c17.notify.replace.hook.HookRegistrar
import com.c17.notify.replace.hook.icon.OplusIconConfigurationReader
import com.c17.notify.replace.hook.icon.ThemeIconProvider
import com.c17.notify.replace.hook.memberMissing
import com.c17.notify.replace.hook.reflect.Reflection
import com.c17.notify.replace.hook.runtimeFailure
import com.c17.notify.replace.rules.RuleStore
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.File

/**
 * Fluid Cloud (Liquid Cloud) media content service (`com.heytap.mcs`).
 *
 * MCS renders the plain app icon for ordinary Fluid Cloud cards into its own cache directory
 * (`files/cache_images/app_icon_<encoded package>_v<version>.png`) and only hands the generated
 * URI to SystemUI afterwards. Replacing the notification in SystemUI therefore never reaches
 * those cards, so the icon file is rewritten in place before MCS saves or opens it, using the
 * same desktop-theme artwork the notification panel draws.
 *
 * The rewrite is passive: every `openFile` call re-renders the file from the current theme, so a
 * theme switch is picked up the next time the card's icon is read without needing to clear MCS's
 * cache.
 */
internal class McsRuntime(
    private val hooks: HookRegistrar,
    private val diagnostics: Diagnostics,
    private val processName: String,
    private val openConfigPreferences: () -> SharedPreferences,
) {
    private val iconConfiguration = OplusIconConfigurationReader(diagnostics)
    private val themeIcons = ThemeIconProvider(diagnostics, iconConfiguration)
    private val packageNameLock = Any()
    private val fileLock = Any()

    @Volatile
    private var config: RuleStore.ModuleConfig = RuleStore.unloadedModuleConfig()

    @Volatile
    private var encodedPackageNames: Map<String, String>? = null

    private val configListener = SharedPreferences.OnSharedPreferenceChangeListener { preferences, key ->
        if (
            key == null ||
            key == RuleStore.KEY_MCS_NOTIFY_ICON_ENABLED ||
            key == RuleStore.KEY_CONFIG_REVISION
        ) {
            config = runCatching { RuleStore.readModuleConfig(preferences) }.getOrElse { config }
        }
    }

    fun install(classLoader: ClassLoader) {
        // The theme icon API and the application lookup are framework classes Android hides from
        // a non-system process; the game assistant runtime already needs the same exemption.
        runCatching {
            HiddenApiBypass.addHiddenApiExemptions(
                THEME_ICON_FRAMEWORK_CLASS,
                ACTIVITY_THREAD_CLASS,
            )
        }
        loadConfig()
        installDownloadCardHook(classLoader)
        installFileProviderHook(classLoader)
        diagnostics.report(
            level = DiagnosticLevel.Debug,
            event = DiagnosticEvent.HookInstalled,
            message = "流体云图标钩子已就绪",
            attributes = mapOf("process" to processName),
            occurrence = OccurrencePolicy.Once("mcs:ready:$processName"),
        )
    }

    private fun loadConfig() {
        val preferences = try {
            openConfigPreferences()
        } catch (exception: Exception) {
            diagnostics.runtimeFailure(
                scope = "mcs:config_open",
                message = "无法打开模块配置，流体云图标暂不替换",
                cause = exception,
            )
            return
        }
        config = try {
            RuleStore.readModuleConfig(preferences)
        } catch (exception: Exception) {
            diagnostics.runtimeFailure(
                scope = "mcs:config_read",
                message = "读取模块配置失败，流体云图标暂不替换",
                cause = exception,
            )
            RuleStore.unloadedModuleConfig()
        }
        try {
            preferences.registerOnSharedPreferenceChangeListener(configListener)
        } catch (exception: Exception) {
            diagnostics.runtimeFailure(
                scope = "mcs:config_listen",
                message = "监听模块配置失败，将沿用启动时开关",
                cause = exception,
            )
        }
    }

    private fun installDownloadCardHook(classLoader: ClassLoader) {
        val clazz = loadOptional(DOWNLOAD_CARD_CLASS, classLoader) ?: run {
            diagnostics.memberMissing(
                scope = "mcs:download_card_class",
                message = "未找到流体云下载卡片信息类，跳过其图标替换",
            )
            return
        }
        val method = Reflection.findMethod(clazz, "c", Uri::class.java) ?: run {
            diagnostics.memberMissing(
                scope = "mcs:download_card_method",
                message = "未找到 DownloadLiquidCardDisplayInfo.c(Uri)，跳过其图标替换",
            )
            return
        }
        hooks.install(method, "mcs.download_card") { chain ->
            patchAppIconFile(chain.args.getOrNull(0) as? Uri, "download_card")
            chain.proceed()
        }
    }

    private fun installFileProviderHook(classLoader: ClassLoader) {
        val clazz = loadOptional(FILE_PROVIDER_CLASS, classLoader) ?: run {
            diagnostics.memberMissing(
                scope = "mcs:file_provider_class",
                message = "未找到流体云图标文件提供器，跳过其图标替换",
            )
            return
        }
        val method = Reflection.findMethod(clazz, "openFile", Uri::class.java, String::class.java)
            ?: run {
                diagnostics.memberMissing(
                    scope = "mcs:file_provider_method",
                    message = "未找到 FileProvider.openFile(Uri, String)，跳过其图标替换",
                )
                return
            }
        hooks.install(method, "mcs.file_provider") { chain ->
            patchAppIconFile(chain.args.getOrNull(0) as? Uri, "file_provider")
            chain.proceed()
        }
    }

    private fun patchAppIconFile(uri: Uri?, scope: String) {
        if (!isEnabled()) return
        val name = uri?.lastPathSegment ?: return
        val match = APP_ICON_NAME.matchEntire(name) ?: return
        try {
            val context = appContext() ?: return
            val packageName = packageNameOf(context, match.groupValues[1]) ?: return
            val file = File(File(context.filesDir, CACHE_DIRECTORY), name)
            if (!file.exists()) return
            val bitmap = themeIcons.resolveByPackage(context, packageName) ?: return
            synchronized(fileLock) {
                if (!isEnabled()) return
                file.outputStream().use { output ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
                }
            }
        } catch (exception: Throwable) {
            diagnostics.runtimeFailure(
                scope = "mcs:rewrite_icon:$scope",
                message = "重写流体云图标文件失败，保留原图标：$name",
                cause = exception,
            )
        }
    }

    private fun isEnabled(): Boolean {
        val current = config
        return current.mcsNotifyIconEnabled && current.panelIconReplacementEnabled
    }

    private fun packageNameOf(context: Context, encodedPackageName: String): String? {
        encodedPackageNames?.get(encodedPackageName)?.let { return it }
        synchronized(packageNameLock) {
            encodedPackageNames?.get(encodedPackageName)?.let { return it }
            val rebuilt = buildPackageNameMap(context)
            encodedPackageNames = rebuilt
            return rebuilt[encodedPackageName]
        }
    }

    private fun buildPackageNameMap(context: Context): Map<String, String> = try {
        context.packageManager.getInstalledPackages(0)
            .mapNotNull { info ->
                val packageName = info.packageName ?: return@mapNotNull null
                packageName.replace('.', '_') to packageName
            }
            .toMap()
    } catch (_: Throwable) {
        emptyMap()
    }

    private fun appContext(): Context? = try {
        Class.forName("android.app.ActivityThread")
            .getDeclaredMethod("currentApplication")
            .invoke(null) as? Context
    } catch (_: Throwable) {
        null
    }

    private fun loadOptional(name: String, classLoader: ClassLoader): Class<*>? =
        Reflection.loadClassOrNull(name, classLoader) { cause ->
            diagnostics.report(
                level = DiagnosticLevel.Debug,
                event = DiagnosticEvent.MemberMissing,
                message = "流体云可选类不可用：$name",
                cause = cause,
                attributes = mapOf("scope" to "mcs:$name"),
                occurrence = OccurrencePolicy.Once("mcs:class:$name"),
            )
        }

    private companion object {
        const val DOWNLOAD_CARD_CLASS =
            "com.heytap.mcs.liquid.domain.download.cardinfo.DownloadLiquidCardDisplayInfo"
        const val FILE_PROVIDER_CLASS = "com.heytap.mcs.liquid.image.FileProvider"
        const val CACHE_DIRECTORY = "cache_images"
        const val THEME_ICON_FRAMEWORK_CLASS = "Landroid/app/UxIconPackageManagerExt;"
        const val ACTIVITY_THREAD_CLASS = "Landroid/app/ActivityThread;"

        val APP_ICON_NAME = Regex("app_icon_(.+)_v[0-9]+\\.png")
    }
}
