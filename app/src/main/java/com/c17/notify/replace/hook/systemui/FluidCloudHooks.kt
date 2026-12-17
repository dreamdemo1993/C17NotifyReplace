package com.c17.notify.replace.hook.systemui

import android.content.Context
import android.content.Intent
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import com.c17.notify.replace.diagnostics.DiagnosticEvent
import com.c17.notify.replace.diagnostics.DiagnosticLevel
import com.c17.notify.replace.diagnostics.Diagnostics
import com.c17.notify.replace.diagnostics.OccurrencePolicy
import com.c17.notify.replace.hook.HookRegistrar
import com.c17.notify.replace.hook.runtimeFailure
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap

/**
 * ColorOS 流体云（Pantanal Seedling）应用图标接管。
 *
 * 状态栏胶囊和下拉栏顶部的流体云卡片不是通知行：卡片由潘塔纳尔下发，SystemUI 里的 Seedling
 * 插件渲染（插件 APK 在 OPlusPluginClassLoader，跑在 SystemUI 进程内），通知行的
 * smallIcon / IconManager 链路完全碰不到它们。
 *
 * 2026-12-17 14:41 的只读探针日志给出了 17.99 上的实际结构：
 *
 * - 胶囊根 `com.oplus.systemui.plugins.seedling.capsule.ui.view.CapsuleView`
 *   （`#capsule > #left_section > ConstraintLayout > CustomLottieView#img_primary`），
 *   媒体播放胶囊的应用图标就是 `CustomLottieView#img_primary`（BitmapDrawable 80x48）。
 * - 卡片根 `com.oplus.systemui.plugins.seedling.card.ui.view.CardView`，应用图标同样是
 *   `CustomLottieView#img_primary`（168x168），老模板是 `img_top_right_icon`。
 * - 文件互传/分享卡片的 `CircleImageView`（胶囊里 80x80 / 60x60）和
 *   `CircleImageLottieView`（卡片里 168x168，位于 `CrossFadeViewSwitcher#container_image_d1`）
 *   是**头像**不是应用图标，上一版把它们当成应用图标替换成了系统默认图标（「小胶囊成了两个
 *   系统界面的图标」），这一版一律不碰。
 * - 媒体卡的专辑封面 `RotatableImageView#img_album_art`、`bg_*`、`split_line`、
 *   `capsule_icon_*`、`image_*`、`left_moon/right_moon` 等都是装饰，不碰。
 *
 * 与上一版探针/旧实现相比的两处关键收敛：
 *
 * 1. **不在主线程做重活**：去掉了每次 `ViewGroup.addView` 都遍历视图树 + 反射挖字段 + 打
 *    1.4 KB 日志的探针；`addView` 钩子只剩一次 `startsWith` 判断（只认插件包名），真正的
 *    替换只在插件回调（卡片生命周期 / 插件数据）触发的合并 pass 里做，且同一棵根 150 ms 内
 *    只跑一次。
 * 2. **包名解析有边界**：祖先链最多 8 层、递归深度 3、访问对象 400 个；只在候选图标上跑。
 *    分享卡片没有可解析的应用包名时直接跳过并留一行诊断，而不是拿系统包名硬套。
 */
internal class FluidCloudHooks(
    private val hooks: HookRegistrar,
    private val diagnostics: Diagnostics,
    private val configuration: SystemUiConfiguration,
    private val members: FluidCloudMembers,
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 胶囊容器：卡片/胶囊都挂在它下面，插件回调只给它排 pass。 */
    private var containerRef: WeakReference<View>? = null

    /** 根 View → 上次排 pass 的时间，合并同一事件里的多次回调。 */
    private val scheduledAt = Collections.synchronizedMap(WeakHashMap<View, Long>())

    /** 已知的卡片/胶囊根，主题/配置换代时重贴一次。 */
    private val roots = Collections.synchronizedMap(WeakHashMap<View, Long>())

    /** 图标 View → 它所属应用，插件重绑补偿时用。 */
    private val iconPackages = Collections.synchronizedMap(WeakHashMap<ImageView, String>())

    /** 已接管（写过主题图标）的图标 View，框架 setImageDrawable 钩子只对这些做补偿。 */
    private val trackedIcons = Collections.synchronizedMap(WeakHashMap<ImageView, Boolean>())

    /** 图标控件类的 setImageDrawable 只挂一次。 */
    private val hookedClasses = Collections.synchronizedSet(HashSet<String>())

    /** 自己调用 setImageDrawable 时不要被自己的钩子再拦一次。 */
    private val applying = ThreadLocal.withInitial { false }

    /** 同一个图标上次报告的跳过原因，没变就不重复打日志。 */
    private val lastSkip = Collections.synchronizedMap(WeakHashMap<ImageView, String>())

    private val replacementCache = HashMap<String, Drawable>()
    private var replacementRevision = Long.MIN_VALUE

    private val packageValidity = HashMap<String, Boolean>()

    @Volatile
    private var launcherPackages: Set<String>? = null

    @Volatile
    private var hostApplication: Context? = null

    /** 插件通信里带过来的实时通知包名（onLiveNotificationPost 等），给模型缺包名的卡片兜底。 */
    private val livePackages = LinkedHashMap<String, Long>()

    fun install() {
        hooks.install(members.containerAttached, "systemui.fluid_cloud.container") { chain ->
            val result = chain.proceed()
            (chain.instanceOrNull as? View)?.let { container ->
                containerRef = WeakReference(container)
                scheduleApply(container, 150L)
            }
            result
        }

        // 只认插件包名的 View：一次 startsWith 判断，其余什么都不做。上一版在这里对每个
        // addView 都做类名解析 + 调度三次重探针，微信通知一弹出就要多走几十次主线程重活。
        members.addView?.let { method ->
            hooks.install(method, "systemui.fluid_cloud.add_view") { chain ->
                val result = chain.proceed()
                val child = chain.args.getOrNull(0) as? View
                if (child != null && child.javaClass.name.startsWith(PLUGIN_PREFIX)) {
                    if (child.javaClass.simpleName in ROOT_VIEW_NAMES) {
                        scheduleApply(child, 150L)
                    }
                }
                result
            }
        }

        installFrameworkDrawableHook()

        for (method in members.pluginBundles) {
            hooks.install(method, "systemui.fluid_cloud.plugin_bundle") { chain ->
                val result = chain.proceed()
                (result as? Bundle)?.let { bundle ->
                    noteLiveNotification(bundle)
                    containerRef?.get()?.let { container -> scheduleApply(container, 120L) }
                }
                result
            }
        }

        for (method in members.cardCallbacks) {
            hooks.install(method, "systemui.fluid_cloud.card_${method.name}") { chain ->
                val result = chain.proceed()
                containerRef?.get()?.let { container -> scheduleApply(container, 150L) }
                result
            }
        }
    }

    /** 配置/主题换代后由 SystemUiRuntime 调用。 */
    fun refresh() {
        val snapshot = synchronized(roots) { roots.keys.toList() }
        if (snapshot.isEmpty()) return
        val task = Runnable {
            for (root in snapshot) {
                runCatching { applyIcons(root) }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) task.run() else mainHandler.post(task)
    }

    /**
     * 新卡片里换图标的是插件 View（`CustomLottieView` 等）内部普通的 `ImageView.setImageDrawable`，
     * 插件重绑时会再调一次把原图盖回来。SystemUI 里所有图片都走这里，所以用 trackedIcons 这张
     * 弱表过滤：只有已经接管的图标才补偿。
     */
    private fun installFrameworkDrawableHook() {
        val method: Method = try {
            ImageView::class.java.getMethod("setImageDrawable", Drawable::class.java)
        } catch (_: NoSuchMethodException) {
            return
        }
        hooks.install(method, "systemui.fluid_cloud.framework_drawable") { chain ->
            val result = chain.proceed()
            val view = chain.instanceOrNull as? ImageView
            if (view != null && applying.get() != true && trackedIcons.containsKey(view)) {
                val incoming = chain.args.getOrNull(0)
                // 插件清空图标（传 null）时不要补：那是卡片正在收起，补上会闪出一个图标。
                if (incoming is Drawable) compensate(view, incoming)
            }
            result
        }
    }

    // ------------------------------------------------------------------ 调度与替换

    private fun scheduleApply(root: View, delay: Long) {
        val now = SystemClock.uptimeMillis()
        synchronized(scheduledAt) {
            val previous = scheduledAt[root]
            if (previous != null && now - previous < APPLY_COALESCE_MILLIS) return
            if (scheduledAt.size > MAX_TRACKED_ROOTS) scheduledAt.clear()
            scheduledAt[root] = now
        }
        roots[root] = now
        // 图标的 drawable 往往在 View 加入之后才贴上（插件异步渲染），补两拍比死等一个时机稳。
        mainHandler.postDelayed({ applyIcons(root) }, delay)
        mainHandler.postDelayed({ applyIcons(root) }, delay + APPLY_FOLLOW_UP_MILLIS)
    }

    private fun applyIcons(root: View) {
        try {
            val snapshot = configuration.snapshot
            if (!fluidCloudEnabled(snapshot)) return
            val context = hostContext() ?: root.context?.applicationContext ?: return
            val scopes = collectScopes(root)
            for ((scope, icons) in scopes) {
                applyScope(scope, icons, context, snapshot)
            }
        } catch (exception: Throwable) {
            diagnostics.runtimeFailure(
                scope = "fluid_cloud:apply",
                message = "流体云图标替换失败，保留插件原始图标",
                cause = exception,
                revision = configuration.snapshot.revision,
            )
        }
    }

    /** 收集这棵树里的卡片/胶囊范围，以及每个范围里真正的应用图标控件。 */
    private fun collectScopes(root: View): List<Pair<View, List<ImageView>>> {
        val out = ArrayList<Pair<View, List<ImageView>>>(2)
        fun visit(view: View, depth: Int) {
            if (depth > MAX_SCOPE_DEPTH || out.size >= MAX_SCOPES) return
            if (isScopeRoot(view)) {
                val icons = collectAppIcons(view)
                if (icons.isNotEmpty()) out += view to icons
                return
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) visit(view.getChildAt(index), depth + 1)
            }
        }
        if (isScopeRoot(root)) {
            val icons = collectAppIcons(root)
            if (icons.isNotEmpty()) out += root to icons
        } else {
            visit(root, 0)
        }
        return out
    }

    private fun isScopeRoot(view: View): Boolean = view.javaClass.simpleName in ROOT_VIEW_NAMES

    /**
     * 只收应用图标控件：`img_primary`（胶囊/卡片都是它）和老模板的 `img_top_right_icon`。
     * `CircleImageView` / `CircleImageLottieView` 是头像，`img_album_art` 是专辑封面，都不收。
     */
    private fun collectAppIcons(scope: View): List<ImageView> {
        val out = ArrayList<ImageView>(2)
        fun walk(view: View, depth: Int) {
            if (depth > MAX_ICON_DEPTH || out.size >= MAX_ICONS) return
            if (view is ImageView) {
                val id = resourceName(view)
                if (id in ICON_IDS && view.drawable != null) out += view
            }
            if (view is ViewGroup && out.size < MAX_ICONS) {
                for (index in 0 until view.childCount) walk(view.getChildAt(index), depth + 1)
            }
        }
        walk(scope, 0)
        return out
    }

    private fun applyScope(
        scope: View,
        icons: List<ImageView>,
        context: Context,
        snapshot: RuntimeSnapshot,
    ) {
        val allowLiveFallback = icons.size == 1
        for (icon in icons) {
            val known = iconPackages[icon]
            if (known != null) {
                val cached = replacementFor(context, known, snapshot)
                if (cached != null && icon.drawable === cached) continue
            }
            val packageName = packageFor(icon, scope, icons, context, allowLiveFallback)
            if (packageName == null) {
                reportSkip(scope, icon, "无包名")
                continue
            }
            if (!isThemeablePackage(context, packageName)) {
                reportSkip(scope, icon, "非桌面应用:$packageName")
                continue
            }
            val drawable = replacementFor(context, packageName, snapshot)
            if (drawable == null) {
                reportSkip(scope, icon, "无主题图标:$packageName")
                continue
            }
            var applied = false
            for (target in iconTargets(icon)) {
                iconPackages[target] = packageName
                trackedIcons[target] = true
                hookIconClass(target)
                if (target.drawable === drawable) continue
                setIconDrawable(target, drawable)
                applied = true
            }
            if (applied) {
                diagnostics.report(
                    level = DiagnosticLevel.Info,
                    event = DiagnosticEvent.PackageIconResolved,
                    message = "流体云图标已替换：$packageName",
                    attributes = mapOf(
                        "package" to packageName,
                        "id" to resourceName(icon),
                        "root" to scope.javaClass.simpleName,
                        "revision" to snapshot.revision,
                    ),
                    occurrence = OccurrencePolicy.RateLimited("fluid_cloud:icon:$packageName", 3_000L),
                )
            }
        }
    }

    /** 插件重绑把原图盖回来时，重新贴主题图标。 */
    private fun compensate(view: ImageView, incoming: Drawable) {
        val snapshot = configuration.snapshot
        if (!fluidCloudEnabled(snapshot)) return
        val context = hostContext() ?: view.context?.applicationContext ?: return
        val packageName = iconPackages[view] ?: return
        if (!isThemeablePackage(context, packageName)) return
        val drawable = replacementFor(context, packageName, snapshot) ?: return
        if (incoming === drawable) return
        setIconDrawable(view, drawable)
    }

    private fun fluidCloudEnabled(snapshot: RuntimeSnapshot): Boolean =
        snapshot.config.panelIconReplacementEnabled &&
            snapshot.config.mediaNotifyIconEnabled &&
            snapshot.resolver.panelThemeIconsEnabled()

    private fun reportSkip(scope: View, icon: ImageView, reason: String) {
        val signature = "${scope.javaClass.simpleName}|${icon.javaClass.simpleName}|" +
            "${resourceName(icon)}|$reason"
        if (lastSkip.put(icon, signature) == signature) return
        diagnostics.report(
            level = DiagnosticLevel.Info,
            event = DiagnosticEvent.FluidCloudProbe,
            message = "流体云图标未替换：$reason",
            attributes = mapOf(
                "root" to scope.javaClass.simpleName,
                "icon" to "${icon.javaClass.simpleName}#${resourceName(icon)}",
                "reason" to reason,
                "candidates" to candidatePackages(icon).joinToString(","),
            ),
            occurrence = OccurrencePolicy.RateLimited("fluid_cloud:skip:$signature", 15_000L),
        )
    }

    private fun setIconDrawable(icon: ImageView, drawable: Drawable) {
        if (applying.get() == true) return
        applying.set(true)
        try {
            if (icon.drawable !== drawable) icon.setImageDrawable(drawable)
        } catch (exception: Throwable) {
            diagnostics.runtimeFailure(
                scope = "fluid_cloud:set_drawable",
                message = "设置流体云图标失败，保留插件原始图标",
                cause = exception,
                revision = configuration.snapshot.revision,
            )
        } finally {
            applying.set(false)
        }
    }

    /** `img_top_right_icon` 是包了一层的 Lottie 容器，真图挂在它的位图子 View 上。 */
    private fun iconTargets(icon: ImageView): List<ImageView> {
        val idName = resourceName(icon)
        if (idName !in NESTED_ICON_IDS) return listOf(icon)
        val asView: View = icon
        if (asView !is ViewGroup) return listOf(icon)
        val targets = ArrayList<ImageView>(2)
        targets += icon
        findFirstImageView(asView, 0)?.let { targets += it }
        return targets
    }

    private fun findFirstImageView(parent: ViewGroup, depth: Int): ImageView? {
        if (depth > 2) return null
        for (index in 0 until parent.childCount) {
            val child = parent.getChildAt(index)
            if (child is ImageView) return child
            if (child is ViewGroup) findFirstImageView(child, depth + 1)?.let { return it }
        }
        return null
    }

    /** 插件重绑时重写 setImageDrawable；挂住图标控件类的这个方法做补偿。 */
    private fun hookIconClass(icon: ImageView) {
        val clazz = icon.javaClass
        if (!hookedClasses.add(clazz.name)) return
        val method: Method = try {
            clazz.getMethod("setImageDrawable", Drawable::class.java)
        } catch (_: NoSuchMethodException) {
            return
        }
        // 框架 ImageView 已经由 framework_drawable 钩子覆盖，只挂插件自己重写的。
        val declaring = method.declaringClass.name
        if (declaring == "android.widget.ImageView" || declaring == "android.view.View") return
        runCatching {
            hooks.install(method, "systemui.fluid_cloud.icon_drawable") { chain ->
                val result = chain.proceed()
                val view = chain.instanceOrNull as? ImageView
                if (view != null && applying.get() != true && trackedIcons.containsKey(view)) {
                    val incoming = chain.args.getOrNull(0)
                    if (incoming is Drawable) compensate(view, incoming)
                }
                result
            }
        }
    }

    private fun replacementFor(
        context: Context,
        packageName: String,
        snapshot: RuntimeSnapshot,
    ): Drawable? {
        synchronized(replacementCache) {
            if (replacementRevision != snapshot.revision) {
                replacementCache.clear()
                replacementRevision = snapshot.revision
            }
            replacementCache[packageName]?.let { return it }
        }
        val drawable = try {
            snapshot.resolver.resolveThemeDrawableByPackage(context, packageName)
        } catch (exception: Throwable) {
            diagnostics.runtimeFailure(
                scope = "fluid_cloud:theme_icon",
                message = "流体云主题图标解析失败：$packageName",
                cause = exception,
                revision = snapshot.revision,
            )
            null
        } ?: return null
        synchronized(replacementCache) { replacementCache[packageName] = drawable }
        return drawable
    }

    // ------------------------------------------------------------------ 包名

    /**
     * 从图标往上找最近的、挂得住模型的那一层。多个图标共用一个范围时按位置取对应包名；
     * 只有两个图标却只解析出一个包名时不硬套（宁可留原图，不贴错应用）。
     */
    private fun packageFor(
        icon: View,
        scope: View,
        icons: List<ImageView>,
        context: Context,
        allowLiveFallback: Boolean,
    ): String? {
        var current: View? = icon
        var depth = 0
        while (current != null && depth < MAX_ANCESTORS) {
            val raw = packagesOf(current)
            if (raw.isNotEmpty()) {
                val valid = raw.filter { isThemeablePackage(context, it) }.distinct()
                if (valid.isNotEmpty()) {
                    if (icons.size == 1) return valid.first()
                    // 多个图标共用一个范围：包名数量不够时分不清谁是谁，宁可都不动。
                    if (valid.size < icons.size) return null
                    val index = icons.indexOfFirst { it === icon }.coerceAtLeast(0)
                    return valid.getOrNull(index)
                }
            }
            if (current === scope) break
            current = current.parent as? View
            depth++
        }
        if (allowLiveFallback) recentSingleLivePackage(context)?.let { return it }
        return iconPackages[icon]
    }

    /** 诊断：把整条祖先链上读到的原始候选包名都列出来（含被过滤掉的系统包）。 */
    private fun candidatePackages(icon: View): List<String> {
        val out = LinkedHashSet<String>()
        var current: View? = icon
        var depth = 0
        while (current != null && depth < DIAGNOSTIC_ANCESTORS && out.size < CANDIDATE_LIMIT) {
            for (pkg in packagesOf(current)) {
                if (out.size >= CANDIDATE_LIMIT) break
                out += pkg
            }
            current = current.parent as? View
            depth++
        }
        return out.map { it.take(MAX_CANDIDATE_LENGTH) }.toList()
    }

    private fun packagesOf(view: View): List<String> {
        val result = LinkedHashSet<String>()
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        try {
            harvestFromObject(view, 0, result, visited)
            val tag = view.tag
            if (tag != null) harvestValue(tag, 0, result, visited)
        } catch (_: Throwable) {
            // 单个 View 反射失败不影响其它层。
        }
        return result.toList()
    }

    private fun harvestFromObject(
        target: Any,
        depth: Int,
        out: MutableSet<String>,
        visited: MutableSet<Any>,
    ) {
        if (depth > MAX_MODEL_DEPTH || out.size >= MAX_PACKAGES) return
        if (visited.size >= MAX_VISITED_OBJECTS) return
        if (!visited.add(target)) return
        var clazz: Class<*>? = target.javaClass
        var level = 0
        while (clazz != null && level <= MAX_MODEL_SUPER) {
            if (isPlatformClass(clazz.name)) break
            for (field in clazz.declaredFields) {
                if (out.size >= MAX_PACKAGES) return
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val fieldType = field.type
                val traversable = fieldType == String::class.java ||
                    Collection::class.java.isAssignableFrom(fieldType) ||
                    Map::class.java.isAssignableFrom(fieldType) ||
                    fieldType.isArray
                if (!traversable && isPlatformClass(fieldType.name)) continue
                val value = readField(field, target) ?: continue
                if (value is String && PACKAGE_FIELD_NAMES.matches(field.name) &&
                    looksLikePackage(value)
                ) {
                    out += value
                    continue
                }
                harvestValue(value, depth, out, visited)
            }
            clazz = clazz.superclass
            level++
        }
    }

    private fun harvestValue(
        value: Any,
        depth: Int,
        out: MutableSet<String>,
        visited: MutableSet<Any>,
    ) {
        when (value) {
            is String -> {
                collectPackagesFromText(value, out)
                return
            }

            is Collection<*> -> {
                if (depth >= MAX_MODEL_DEPTH) return
                for (element in value) element?.let { harvestValue(it, depth + 1, out, visited) }
                return
            }

            is Map<*, *> -> {
                if (depth >= MAX_MODEL_DEPTH) return
                for ((key, element) in value) {
                    if (key is String && PACKAGE_FIELD_NAMES.matches(key) &&
                        element is String && looksLikePackage(element)
                    ) {
                        out += element
                        continue
                    }
                    element?.let { harvestValue(it, depth + 1, out, visited) }
                }
                return
            }

            is Array<*> -> {
                if (depth >= MAX_MODEL_DEPTH) return
                for (element in value) element?.let { harvestValue(it, depth + 1, out, visited) }
                return
            }
        }
        if (isPlatformClass(value.javaClass.name)) return
        val text = runCatching { value.toString() }.getOrNull()
        if (text != null) collectPackagesFromText(text, out)
        if (depth >= MAX_MODEL_DEPTH) return
        harvestFromObject(value, depth + 1, out, visited)
    }

    private fun collectPackagesFromText(text: String, out: MutableSet<String>) {
        for (match in PACKAGE_IN_KEY.findAll(text)) {
            if (out.size >= MAX_PACKAGES) return
            out += match.groupValues[1]
        }
        if (text.length <= MAX_MODEL_TEXT_LENGTH) {
            for (match in PACKAGE_TOKEN.findAll(text)) {
                if (out.size >= MAX_PACKAGES) return
                val token = match.value
                if (NOISE_PACKAGE_PREFIXES.any { token.startsWith(it) }) continue
                out += token
            }
        }
    }

    private fun looksLikePackage(value: String): Boolean =
        value.length in 3..80 &&
            PACKAGE_PLAIN.matches(value) &&
            PLATFORM_PREFIXES.none { value.startsWith(it) } &&
            !value.contains("oplus.systemui.plugins")

    private fun readField(field: Field, target: Any): Any? = try {
        field.isAccessible = true
        field.get(target)
    } catch (_: Exception) {
        null
    }

    private fun isPlatformClass(name: String): Boolean = PLATFORM_PREFIXES.any { name.startsWith(it) }

    /** 只允许桌面应用（有 launcher 入口的包）当替换源，避免把系统 UI/插件包换成默认图标。 */
    private fun isThemeablePackage(context: Context, packageName: String): Boolean {
        if (packageName.isBlank()) return false
        if (packageName == "android" || packageName == "com.android.systemui" ||
            packageName.startsWith("com.oplus.systemui") || packageName.startsWith("com.oplus.pantanal")
        ) {
            return false
        }
        synchronized(packageValidity) { packageValidity[packageName]?.let { return it } }
        val valid = try {
            val pm = context.packageManager
            when {
                launcherPackageSet(context).contains(packageName) -> true
                pm.getLaunchIntentForPackage(packageName) != null -> true
                else -> {
                    // 包可见性受限时 queryIntentActivities 可能不全；第三方应用按非系统包放行。
                    val info = runCatching { pm.getApplicationInfo(packageName, 0) }.getOrNull()
                    info != null &&
                        (info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0
                }
            }
        } catch (_: Exception) {
            false
        }
        synchronized(packageValidity) { packageValidity[packageName] = valid }
        return valid
    }

    private fun launcherPackageSet(context: Context): Set<String> {
        launcherPackages?.let { return it }
        val set = HashSet<String>()
        try {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            for (info in pm.queryIntentActivities(intent, 0)) {
                info.activityInfo?.packageName?.let { set += it }
            }
        } catch (_: Exception) {
            // 包可见性受限时退到 getLaunchIntentForPackage 逐个判断。
        }
        launcherPackages = set
        return set
    }

    /** 插件通信里拿到的实时通知包名：给模型里读不出包名的卡片/胶囊兜底。 */
    private fun noteLiveNotification(bundle: Bundle) {
        try {
            val now = SystemClock.uptimeMillis()
            val single = runCatching { bundle.get("statusBarNotification") }.getOrNull()
            if (single is StatusBarNotification) recordLive(single.packageName, now)
            val list = runCatching {
                bundle.get("statusBarNotifications") ?: bundle.get("statusBarNotificationList")
            }.getOrNull()
            if (list is Iterable<*>) {
                for (item in list) if (item is StatusBarNotification) recordLive(item.packageName, now)
            }
        } catch (_: Exception) {
            // 数据格式变化不影响主流程。
        }
    }

    private fun recordLive(packageName: String, now: Long) {
        synchronized(livePackages) {
            livePackages[packageName] = now
            val iterator = livePackages.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (now - entry.value > LIVE_PACKAGE_TTL_MILLIS || livePackages.size > 8) {
                    iterator.remove()
                }
            }
        }
    }

    private fun recentSingleLivePackage(context: Context): String? {
        val now = SystemClock.uptimeMillis()
        val snapshot = synchronized(livePackages) {
            livePackages.entries
                .filter { now - it.value <= LIVE_PACKAGE_TTL_MILLIS }
                .map { it.key }
        }
        val valid = snapshot.filter { isThemeablePackage(context, it) }.distinct()
        return if (valid.size == 1) valid.first() else null
    }

    /** SystemUI 的 Application：主题图标引擎只在这个上下文里认得出桌面图标。 */
    private fun hostContext(): Context? {
        hostApplication?.let { return it }
        return try {
            val method = Class.forName("android.app.ActivityThread")
                .getDeclaredMethod("currentApplication")
            method.isAccessible = true
            val application = method.invoke(null) as? Context
            if (application != null) hostApplication = application
            application
        } catch (_: Exception) {
            null
        }
    }

    private fun resourceName(view: View): String = try {
        if (view.id == View.NO_ID) "-1" else view.resources.getResourceEntryName(view.id)
    } catch (_: Exception) {
        view.id.toString()
    }

    private companion object {
        /** 插件类名前缀：只有插件自己的 View 才值得处理。 */
        const val PLUGIN_PREFIX = "com.oplus.systemui.plugins.seedling"

        /** 只对卡片/胶囊根做替换与诊断，插件内层 View 不刷日志。 */
        val ROOT_VIEW_NAMES = setOf("CardView", "CapsuleView", "SeedlingCardView")

        /** 流体云里代表"应用图标"的资源 id。 */
        val ICON_IDS = setOf(
            "img_primary",
            "img_top_right_icon",
            "img_top_right_Immersive_icon",
            "img_top_right_immersive_icon",
        )

        /** 这几类图标的真图挂在子 View 上，要连子 View 一起写。 */
        val NESTED_ICON_IDS = setOf(
            "img_top_right_icon",
            "img_top_right_Immersive_icon",
            "img_top_right_immersive_icon",
        )

        /** 卡片模型的 key：`0|<pkg>|<id>|null|<n>`，包名一定带点。 */
        val PACKAGE_IN_KEY = Regex("""\|([A-Za-z][A-Za-z0-9_]*\.(?:[A-Za-z0-9_]+\.)*[A-Za-z0-9_]+)\|""")

        /** 模型字段 / extras 键里常见的包名字段名。 */
        val PACKAGE_FIELD_NAMES =
            Regex("""(?i)^(package|pkg|pkn|packageName|appPackageName|clientPackageName?)$""")

        /** 单独的包名形态字符串（model 直接存字段时兜底）。 */
        val PACKAGE_PLAIN = Regex("""^[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+)+$""")

        /** 任意字符串里出现的包名样式 token（是否桌面应用稍后由包管理器验证）。 */
        val PACKAGE_TOKEN = Regex("""[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+)+""")

        val PLATFORM_PREFIXES = listOf(
            "android.", "androidx.", "java.", "kotlin.", "kotlinx.", "com.airbnb.lottie.", "dalvik.",
        )

        /** toString 里大量出现插件/框架类名，先剔掉这些噪声，避免把候选列表占满。 */
        val NOISE_PACKAGE_PREFIXES = listOf(
            "com.oplus.ule.", "com.oplus.systemui", "com.oplus.pantanal", "com.android.systemui",
            "com.oplus.framework", "android.", "androidx.", "java.", "kotlin.", "kotlinx.",
            "dalvik.", "com.airbnb.lottie.",
        )

        /** 插件渲染、重新绑定各有延迟：事件后补两拍。 */
        const val APPLY_COALESCE_MILLIS = 150L
        const val APPLY_FOLLOW_UP_MILLIS = 700L
        const val MAX_TRACKED_ROOTS = 120
        const val MAX_SCOPES = 4
        const val MAX_SCOPE_DEPTH = 6
        const val MAX_ICON_DEPTH = 12
        const val MAX_ICONS = 2
        const val MAX_ANCESTORS = 8
        const val DIAGNOSTIC_ANCESTORS = 6
        const val MAX_PACKAGES = 12
        const val CANDIDATE_LIMIT = 6
        const val MAX_CANDIDATE_LENGTH = 48
        const val MAX_MODEL_DEPTH = 3
        const val MAX_MODEL_SUPER = 3
        const val MAX_VISITED_OBJECTS = 400
        const val MAX_MODEL_TEXT_LENGTH = 1024

        /** 实时通知包名兜底的有效时间：卡片的实时通知刚发出来/刚更新。 */
        const val LIVE_PACKAGE_TTL_MILLIS = 45_000L
    }
}
