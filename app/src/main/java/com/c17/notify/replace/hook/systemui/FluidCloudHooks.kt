package com.c17.notify.replace.hook.systemui

import android.content.Context
import android.content.Intent
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
    private var browserPackages: Set<String>? = null

    @Volatile
    private var hostApplication: Context? = null

    /**
     * 「打开 XX App」跳转卡片由 ColorOS 文本意图服务下发，视图树里没有任何应用包名（只有
     * `V.E` 之类的混淆类），只能从插件 Bundle / SeedlingCard 模型携带的 deep link / URL
     * 反查目标应用。这里缓存反查结果，带 TTL，且只有唯一命中时才用。
     */
    private val linkPackages = LinkedHashMap<String, Long>()

    /** 只读诊断：已 dump 过的 Bundle / 卡片模型键，避免重复刷日志。 */
    private val seenDataKeys = Collections.synchronizedSet(HashSet<String>())
    private var dataProbeCount = 0

    /** 只读诊断：见过哪些插件 view 类名（每个类只记一次、总量有上限）。 */
    private val seenPluginClasses = Collections.synchronizedSet(HashSet<String>())

    /** 只读诊断：见过哪些卡片回调签名（每个签名只记一次）。 */
    private val seenCardCallbackSignatures = Collections.synchronizedSet(HashSet<String>())

    /** 已尝试从视图字段挖 deep link 的根（按 identity，避免每次重绘都反射整棵视图树）。 */
    private val seenLinkScopes = Collections.synchronizedSet(HashSet<Int>())

    /** 只读诊断：applyIcons 跳过的原因（每个原因只记一次）。 */
    private val seenApplySkips = Collections.synchronizedSet(HashSet<String>())

    /** 只读诊断：已经 dump 过图标候选的根类名（每类只记一次）。 */
    private val probedIconRoots = Collections.synchronizedSet(HashSet<String>())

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
                    } else {
                        // 跳转卡片的 CardView 不是 addView 的直接 child，但背景/渐变层的 parent
                        // 就是 CardView。把父容器当根调度，卡片才会进入图标替换链。
                        val parent = child.parent as? View
                        if (parent != null && parent.javaClass.simpleName in ROOT_VIEW_NAMES) {
                            scheduleApply(parent, 150L)
                        }
                        probePluginClass(child)
                    }
                }
                result
            }
        }

        // 插件加入宿主的生命周期回调：已解析但之前没挂。跳转卡片可能只走这条回调、不触发
        // 容器 attach / addView（18:00:39–45 的 SeedlingCard 一条 fluid_cloud 日志都没有），
        // 这里只补一次调度，不做任何替换。
        members.pluginAdded?.let { method ->
            hooks.install(method, "systemui.fluid_cloud.plugin_added") { chain ->
                val result = chain.proceed()
                containerRef?.get()?.let { scheduleApply(it, 150L) }
                result
            }
        }

        installFrameworkDrawableHook()

        for (method in members.pluginBundles) {
            hooks.install(method, "systemui.fluid_cloud.plugin_bundle") { chain ->
                val result = chain.proceed()
                (result as? Bundle)?.let { bundle ->
                    harvestLinks(bundle)
                    probeBundle(bundle)
                }
                containerRef?.get()?.let { container -> scheduleApply(container, 120L) }
                result
            }
        }

        for (method in members.cardCallbacks) {
            hooks.install(method, "systemui.fluid_cloud.card_${method.name}") { chain ->
                val result = chain.proceed()
                probeCardCallback(method, chain.args.joinToString(",") { it?.javaClass?.simpleName ?: "null" })
                // SeedlingCard 模型（第二个参数）比 Bundle 更接近跳转数据：只读挖链接。
                chain.args.getOrNull(1)?.let { card ->
                    harvestLinksFromObject(card)
                    probeCard(card)
                }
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
        // 跳转卡片的 img_primary 比背景/渐变层晚贴，150/850ms 两拍仍可能赶不上；补一拍。
        mainHandler.postDelayed({ applyIcons(root) }, delay + APPLY_LATE_MILLIS)
    }

    private fun applyIcons(root: View) {
        try {
            val snapshot = configuration.snapshot
            if (!fluidCloudEnabled(snapshot)) {
                reportApplySkip(
                    root,
                    "disabled:${snapshot.config.panelIconReplacementEnabled}" +
                        "/${snapshot.config.mediaNotifyIconEnabled}" +
                        "/${snapshot.resolver.panelThemeIconsEnabled()}",
                )
                return
            }
            val context = hostContext() ?: root.context?.applicationContext ?: return
            val scopes = collectScopes(root)
            if (scopes.isEmpty()) {
                val children = (root as? ViewGroup)?.childCount ?: -1
                reportApplySkip(root, "no_scopes:${root.javaClass.simpleName}:$children")
                // 21:02 日志：CardContainer 0 个子 View、CapsuleContainer 3 个子 View 却仍然
                // ICON_IDS 全空。说明图标控件不是 ImageView（或 id 不叫 img_primary）。先每类只读
                // 记一次该根下的图标候选，下个版本按真实 id 收窄。
                probeIconCandidates(root)
                return
            }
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
     * 只收应用图标控件：`img_primary`（胶囊/卡片都是它）、老模板的 `img_top_right_icon`，
     * 以及 17.99 卡片模板的 `capsule_icon_*`（21:12 日志实证）。
     * 注意只认 `ICON_IDS` 里的资源 id：`CircleImageLottieView#-1`（无 id 的头像）、
     * `CircleImageView`、`img_album_art` 都不在 `ICON_IDS` 里，因此不会误收。
     */
    private fun collectAppIcons(scope: View): List<ImageView> {
        val out = ArrayList<ImageView>(2)
        fun walk(view: View, depth: Int) {
            if (depth > MAX_ICON_DEPTH || out.size >= MAX_ICONS) return
            if (view is ImageView) {
                val id = resourceName(view)
                if (id in ICON_IDS) {
                    // drawable 可能晚贴（21:12 日志里 capsule_icon_* 当时还是 nodrawable），
                    // 先收进来，applyScope 会在 drawable 就绪后重试。
                    out += view
                }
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
        for (icon in icons) {
            val known = iconPackages[icon]
            if (known != null) {
                val cached = replacementFor(context, known, snapshot)
                if (cached != null && icon.drawable === cached) continue
            }
            // 图标控件的 drawable 可能还在异步加载中（21:12 日志 capsule_icon_* 当时是 nodrawable）：
            // 不替换，留给后续几拍（150/850/1500ms）再试。
            if (icon.drawable == null) continue
            var packageName = packageFor(icon, scope, icons, context)
            if (packageName == null) {
                // 跳转卡片的 deep link 不在 Bundle / 卡片回调里，而是塞在视图字段/tag 中。
                // 每个根只挖一次，有界且去重；挖到唯一目标应用后再走同一套反查逻辑。
                harvestLinksFromViewScope(scope)
                packageName = packageFor(icon, scope, icons, context)
            }
            if (packageName == null) {
                clearMapping(icon)
                reportSkip(scope, icon, icons, context, "无包名")
                continue
            }
            if (!isThemeablePackage(context, packageName)) {
                clearMapping(icon)
                reportSkip(scope, icon, icons, context, "非桌面应用:$packageName")
                continue
            }
            val drawable = replacementFor(context, packageName, snapshot)
            if (drawable == null) {
                reportSkip(scope, icon, icons, context, "无主题图标:$packageName")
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

    /** 图标不再归属任何应用（卡片复用/收起）时清掉旧映射，避免把上一个应用的图标补偿回来。 */
    private fun clearMapping(icon: ImageView) {
        for (target in iconTargets(icon)) {
            iconPackages.remove(target)
            trackedIcons.remove(target)
        }
    }

    private fun fluidCloudEnabled(snapshot: RuntimeSnapshot): Boolean =
        snapshot.config.panelIconReplacementEnabled &&
            snapshot.config.mediaNotifyIconEnabled &&
            snapshot.resolver.panelThemeIconsEnabled()

    private fun reportApplySkip(root: View, reason: String) {
        val key = "${root.javaClass.simpleName}|$reason"
        synchronized(seenApplySkips) {
            if (key in seenApplySkips || seenApplySkips.size >= MAX_APPLY_SKIPS) return
            seenApplySkips += key
        }
        diagnostics.report(
            level = DiagnosticLevel.Info,
            event = DiagnosticEvent.FluidCloudProbe,
            message = "流体云替换未进入：$reason",
            attributes = mapOf(
                "root" to root.javaClass.simpleName,
                "reason" to reason,
            ),
            occurrence = OccurrencePolicy.Once("fluid_cloud:apply_skip:$key"),
        )
    }

    /**
     * 只读诊断：根下没有任何 `ICON_IDS` 图标时，把 ImageView（带 drawable）的类名/id 记下来。
     * 每个类名只记一次、总量封顶，避免退回 14:41 那种每个 addView 都遍历视图树的重探针。
     */
    private fun probeIconCandidates(root: View) {
        val rootKey = root.javaClass.name
        synchronized(probedIconRoots) {
            if (rootKey in probedIconRoots || probedIconRoots.size >= MAX_ICON_PROBE_ROOTS) return
            probedIconRoots += rootKey
        }
        val named = ArrayList<String>(8)
        var imageViews = 0
        var total = 0
        fun walk(view: View, depth: Int) {
            if (depth > MAX_ICON_PROBE_DEPTH || total >= MAX_ICON_PROBE_VIEWS) return
            total++
            if (view is ImageView) {
                imageViews++
                if (named.size < MAX_ICON_PROBE_NAMES) {
                    val suffix = if (view.drawable != null) "" else "(nodrawable)"
                    named += "${view.javaClass.simpleName}#${resourceName(view)}$suffix"
                }
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) walk(view.getChildAt(index), depth + 1)
            }
        }
        walk(root, 0)
        diagnostics.report(
            level = DiagnosticLevel.Info,
            event = DiagnosticEvent.FluidCloudProbe,
            message = "流体云根下图标候选",
            attributes = mapOf(
                "root" to root.javaClass.simpleName,
                "imageViews" to imageViews,
                "total" to total,
                "names" to named.joinToString(","),
            ),
            occurrence = OccurrencePolicy.Once("fluid_cloud:icon_probe:$rootKey"),
        )
    }

    private fun reportSkip(
        scope: View,
        icon: ImageView,
        icons: List<ImageView>,
        context: Context,
        reason: String,
    ) {
        val signature = "${scope.javaClass.simpleName}|${icon.javaClass.simpleName}|" +
            "${resourceName(icon)}|$reason|${icons.size}"
        if (lastSkip.put(icon, signature) == signature) return
        val candidates = candidatePackages(icon)
        val valid = candidates.filter { isThemeablePackage(context, it) }
        diagnostics.report(
            level = DiagnosticLevel.Info,
            event = DiagnosticEvent.FluidCloudProbe,
            message = "流体云图标未替换：$reason",
            attributes = mapOf(
                "root" to scope.javaClass.simpleName,
                "icon" to "${icon.javaClass.simpleName}#${resourceName(icon)}",
                "reason" to reason,
                "icons" to icons.size,
                "candidates" to candidates.joinToString(","),
                "valid" to valid.joinToString(","),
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

    /** `img_top_right_icon` / `capsule_icon_*_lottie` 是包了一层的 Lottie 容器，真图挂在它的位图子 View 上。 */
    private fun iconTargets(icon: ImageView): List<ImageView> {
        val idName = resourceName(icon)
        if (idName !in NESTED_ICON_IDS && idName !in LOTTIE_ICON_IDS) return listOf(icon)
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
     * 范围里只解析出一个应用包名时整张卡就是这一个应用，所有图标都用它。
     *
     * 只认模型/祖先链上的包名，不再拿"最近一条通知的包名"兜底——热点胶囊本身没有桌面包名，
     * 兜底会把刚到的微信消息图标贴到热点图标上。范围根之上再允许走 [MAX_ABOVE_SCOPE] 层
     * （CapsuleContainer / CardView 的包装层常挂模型），遇到多卡片容器立即停。
     */
    private fun packageFor(
        icon: View,
        scope: View,
        icons: List<ImageView>,
        context: Context,
    ): String? {
        var current: View? = icon
        var depth = 0
        var reachedScope = false
        var aboveScope = 0
        while (current != null && depth < MAX_ANCESTORS) {
            if (reachedScope) {
                if (aboveScope > MAX_ABOVE_SCOPE) break
                if (isMultiCardContainer(current)) break
            }
            val raw = packagesOf(current)
            if (raw.isNotEmpty()) {
                val valid = raw.filter { isThemeablePackage(context, it) }.distinct()
                if (valid.isNotEmpty()) {
                    if (icons.size == 1) return valid.first()
                    // 多个图标共用一个范围：包名数量够就按位置取；只有一个包名说明整张卡
                    // 就是这一个应用，图标都归它（此前这里直接放弃，B 站胶囊因此没替换）。
                    if (valid.size >= icons.size) {
                        val index = icons.indexOfFirst { it === icon }.coerceAtLeast(0)
                        return valid.getOrNull(index)
                    }
                    if (valid.size == 1) return valid.first()
                }
            }
            if (current === scope) reachedScope = true
            current = current.parent as? View
            depth++
            if (reachedScope) aboveScope++
        }
        // 「打开 XX App」跳转卡片由文本意图服务下发，视图树里只有混淆类（V.E），拿不到
        // 包名。最后再试从卡片 deep link 反查到的目标应用：只在单图标、唯一命中时用。
        // 关键闸门：只要候选里出现系统/Provider 包（热点卡片就是 com.oplus.wirelesssettings
        // + CardProvider），一律不套链接包名，避免重演热点被微信图标覆盖的问题。
        if (icons.size == 1) {
            val raw = candidatePackages(icon)
            val hasSystemCandidate = raw.any {
                it.startsWith("com.oplus.") || it.startsWith("com.android.") ||
                    it.startsWith("android.") || it.endsWith("Provider")
            }
            if (!hasSystemCandidate) recentLinkPackage(context)?.let { return it }
        }
        return null
    }

    private fun isMultiCardContainer(view: View): Boolean =
        view.javaClass.simpleName in MULTI_CARD_CONTAINERS

    /** 诊断：把整条祖先链上读到的原始候选包名都列出来（含被过滤掉的系统包）。 */
    private fun candidatePackages(icon: View): List<String> {
        val out = LinkedHashSet<String>()
        var current: View? = icon
        var depth = 0
        while (current != null && depth < DIAGNOSTIC_ANCESTORS && out.size < CANDIDATE_LIMIT) {
            if (depth > 0 && isMultiCardContainer(current)) break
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
        collectUrls: Boolean = false,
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
                harvestValue(value, depth, out, visited, collectUrls)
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
        collectUrls: Boolean = false,
    ) {
        when (value) {
            is String -> {
                collectPackagesFromText(value, out)
                if (collectUrls) collectLinksFromText(value, out)
                return
            }

            is Collection<*> -> {
                if (depth >= MAX_MODEL_DEPTH) return
                for (element in value) {
                    element?.let { harvestValue(it, depth + 1, out, visited, collectUrls) }
                }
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
                    element?.let { harvestValue(it, depth + 1, out, visited, collectUrls) }
                }
                return
            }

            is Array<*> -> {
                if (depth >= MAX_MODEL_DEPTH) return
                for (element in value) {
                    element?.let { harvestValue(it, depth + 1, out, visited, collectUrls) }
                }
                return
            }
        }
        if (isPlatformClass(value.javaClass.name)) return
        val text = runCatching { value.toString() }.getOrNull()
        if (text != null) {
            collectPackagesFromText(text, out)
            if (collectUrls) collectLinksFromText(text, out)
        }
        if (depth >= MAX_MODEL_DEPTH) return
        harvestFromObject(value, depth + 1, out, visited, collectUrls)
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

    // ------------------------------------------------------------------ 跳转卡片（文本意图）

    /** 从插件 Bundle 挖 deep link / Intent / 包名，反查目标应用。 */
    private fun harvestLinks(bundle: Bundle) {
        val found = LinkedHashSet<String>()
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        try {
            for (key in bundle.keySet()) {
                val value = runCatching { bundle.get(key) }.getOrNull() ?: continue
                if (value is Intent) {
                    value.`package`?.let { found += it }
                    value.component?.packageName?.let { found += it }
                }
                harvestValue(value, 0, found, visited)
                collectLinksFromText(value.toString(), found)
                if (found.size >= MAX_PACKAGES) break
            }
        } catch (_: Throwable) {
            // Bundle 形态变化不影响主流程。
        }
        rememberLinks(found)
    }

    /** SeedlingCard 模型比 Bundle 更接近跳转数据：同一套有界反射再挖一遍。 */
    private fun harvestLinksFromObject(card: Any) {
        val found = LinkedHashSet<String>()
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        try {
            harvestFromObject(card, 0, found, visited, collectUrls = true)
            collectLinksFromText(card.toString(), found)
        } catch (_: Throwable) {
            // 单个模型反射失败不影响其它卡片。
        }
        rememberLinks(found)
    }

    /** 跳转卡片没有 Bundle / 回调模型可挖，deep link 只存在于视图字段或 tag 里。 */
    private fun harvestLinksFromViewScope(scope: View) {
        val identity = System.identityHashCode(scope)
        synchronized(seenLinkScopes) {
            if (!seenLinkScopes.add(identity) || seenLinkScopes.size > MAX_LINK_SCOPES) return
        }
        harvestLinksFromObject(scope)
    }

    private fun collectLinksFromText(text: String, out: MutableSet<String>) {
        if (text.length > MAX_MODEL_TEXT_LENGTH) return
        for (match in URL_TOKEN.findAll(text)) {
            if (out.size >= MAX_PACKAGES) return
            out += match.value
        }
    }

    /**
     * 把挖到的 token 归一成目标应用包名：URL 交给包管理器反查，字符串按桌面应用校验。
     * 只有**唯一**命中才记入，宁可不替换也不猜（热点图标被微信覆盖就是猜出来的）。
     */
    private fun rememberLinks(tokens: Set<String>) {
        if (tokens.isEmpty()) return
        val context = hostContext() ?: containerRef?.get()?.context?.applicationContext ?: return
        val resolved = LinkedHashSet<String>()
        for (token in tokens) {
            val candidate = if (token.contains("://")) {
                resolveLinkPackage(context, token)
            } else {
                token.takeIf { PACKAGE_PLAIN.matches(it) }
            } ?: continue
            if (isThemeablePackage(context, candidate)) resolved += candidate
            if (resolved.size > 1) break
        }
        if (resolved.size != 1) return
        val now = SystemClock.uptimeMillis()
        synchronized(linkPackages) {
            linkPackages[resolved.first()] = now
            val iterator = linkPackages.entries.iterator()
            while (iterator.hasNext()) {
                if (now - iterator.next().value > LINK_TTL_MILLIS || linkPackages.size > 8) {
                    iterator.remove()
                }
            }
        }
    }

    /** 用 ACTION_VIEW 让包管理器找出能打开这个链接的桌面应用；浏览器/多应用命中都放弃。 */
    private fun resolveLinkPackage(context: Context, url: String): String? = try {
        val uri = Uri.parse(url)
        val intent = Intent(Intent.ACTION_VIEW, uri)
        val handlesGeneric = genericBrowserPackages(context)
        val candidates = context.packageManager.queryIntentActivities(intent, 0)
            .mapNotNull { it.activityInfo?.packageName }
            .filter { it !in handlesGeneric && isThemeablePackage(context, it) }
            .distinct()
        candidates.singleOrNull()
    } catch (_: Exception) {
        null
    }

    /** 能打开任意 http 链接的多为浏览器，排除它们，避免把链接卡片换成浏览器图标。 */
    private fun genericBrowserPackages(context: Context): Set<String> {
        browserPackages?.let { return it }
        val set = try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com/"))
            context.packageManager.queryIntentActivities(intent, 0)
                .mapNotNull { it.activityInfo?.packageName }
                .toSet()
        } catch (_: Exception) {
            emptySet()
        }
        browserPackages = set
        return set
    }

    private fun recentLinkPackage(context: Context): String? {
        val now = SystemClock.uptimeMillis()
        val fresh = synchronized(linkPackages) {
            linkPackages.entries.filter { now - it.value <= LINK_TTL_MILLIS }.map { it.key }
        }
        val valid = fresh.filter { isThemeablePackage(context, it) }.distinct()
        return if (valid.size == 1) valid.first() else null
    }

    /**
     * 只读诊断：记录插件里还没被认成卡片/胶囊根的 View 类名。
     *
     * 18:00:39–45 的「打开 App」卡片一条 fluid_cloud 日志都没打，说明它的根既不在
     * [ROOT_VIEW_NAMES] 里、也没触发卡片回调。每个类名只记一次，总量封顶，不会退回
     * 14:41 那种每次 addView 都遍历视图树的重探针。
     */
    private fun probePluginClass(view: View) {
        val name = view.javaClass.name
        synchronized(seenPluginClasses) {
            if (name in seenPluginClasses || seenPluginClasses.size >= MAX_PLUGIN_CLASSES) return
            seenPluginClasses += name
        }
        diagnostics.report(
            level = DiagnosticLevel.Info,
            event = DiagnosticEvent.FluidCloudProbe,
            message = "流体云插件 view 类名（未识别为卡片根）",
            attributes = mapOf(
                "class" to name,
                "parent" to (view.parent?.javaClass?.name ?: ""),
                "id" to resourceName(view),
            ),
            occurrence = OccurrencePolicy.Once("fluid_cloud:plugin_class:$name"),
        )
    }

    /**
     * 只读诊断：卡片回调到底有没有被调到、第二个参数是什么类型。
     *
     * 18:00 之前 probeCard 从未打出来过，先确认回调签名/参数结构，再决定从哪挖 deep link。
     */
    private fun probeCardCallback(method: Method, argTypes: String) {
        val signature = "${method.name}($argTypes)"
        synchronized(seenCardCallbackSignatures) {
            if (signature in seenCardCallbackSignatures ||
                seenCardCallbackSignatures.size >= MAX_CARD_CALLBACK_SIGNATURES
            ) return
            seenCardCallbackSignatures += signature
        }
        diagnostics.report(
            level = DiagnosticLevel.Info,
            event = DiagnosticEvent.FluidCloudProbe,
            message = "流体云卡片回调：$signature",
            attributes = mapOf(
                "method" to method.name,
                "declaring" to method.declaringClass.name,
                "args" to argTypes.take(MAX_DATA_VALUE_LENGTH),
            ),
            occurrence = OccurrencePolicy.Once("fluid_cloud:card_callback:$signature"),
        )
    }

    /** 限流只读诊断：跳转卡片的 Bundle / 卡片模型到底带了什么 URL 与包名。 */
    private fun probeBundle(bundle: Bundle) {
        if (dataProbeCount >= MAX_DATA_PROBES) return
        val keys = bundle.keySet().sorted().take(MAX_DATA_KEYS)
        for (key in keys) {
            val value = runCatching { bundle.get(key) }.getOrNull() ?: continue
            val text = value.toString()
            if (!text.contains("://") && !text.contains(".")) continue
            val signature = "bundle|$key|${value.javaClass.simpleName}|${text.take(48)}"
            synchronized(seenDataKeys) {
                if (!seenDataKeys.add(signature)) return
                if (seenDataKeys.size > MAX_DATA_KEYS * 4) {
                    seenDataKeys.clear()
                    dataProbeCount = 0
                }
            }
            dataProbeCount++
            diagnostics.report(
                level = DiagnosticLevel.Info,
                event = DiagnosticEvent.FluidCloudProbe,
                message = "流体云跳转卡片数据：$key",
                attributes = mapOf(
                    "source" to "bundle",
                    "key" to key,
                    "type" to value.javaClass.simpleName,
                    "value" to text.take(MAX_DATA_VALUE_LENGTH),
                ),
                occurrence = OccurrencePolicy.RateLimited("fluid_cloud:data:$signature", 15_000L),
            )
            if (dataProbeCount >= MAX_DATA_PROBES) return
        }
    }

    private fun probeCard(card: Any) {
        if (dataProbeCount >= MAX_DATA_PROBES) return
        val text = runCatching { card.toString() }.getOrNull() ?: return
        val signature = "card|${card.javaClass.simpleName}|${text.take(48)}"
        synchronized(seenDataKeys) {
            if (!seenDataKeys.add(signature)) return
            if (seenDataKeys.size > MAX_DATA_KEYS * 4) {
                seenDataKeys.clear()
                dataProbeCount = 0
            }
        }
        dataProbeCount++
        diagnostics.report(
            level = DiagnosticLevel.Info,
            event = DiagnosticEvent.FluidCloudProbe,
            message = "流体云卡片模型：${card.javaClass.simpleName}",
            attributes = mapOf(
                "source" to "card",
                "value" to text.take(MAX_DATA_VALUE_LENGTH),
            ),
            occurrence = OccurrencePolicy.RateLimited("fluid_cloud:data:$signature", 15_000L),
        )
    }

    private companion object {
        /** 插件类名前缀：只有插件自己的 View 才值得处理。 */
        const val PLUGIN_PREFIX = "com.oplus.systemui.plugins.seedling"

        /** 只对卡片/胶囊根做替换与诊断，插件内层 View 不刷日志。 */
        val ROOT_VIEW_NAMES = setOf(
            "CardView",
            "CapsuleView",
            "SeedlingCardView",
            // 17.99 插件实际挂进宿主容器的是这几层；旧白名单只认 Card/CapsuleView，
            // 新结构下 collectScopes 走到容器就停，永远找不到图标（20:18 no_scopes 实证）。
            "CardContainer",
            "InstantContainer",
            "CapsuleContainer",
            "CapsuleContainerRoot",
        )

        /** 多卡片容器：范围根之上走到这里就停，避免读到别的卡片的模型。 */
        val MULTI_CARD_CONTAINERS = setOf("CapsulePluginContainer", "CardContainer", "InstantContainer")

        /** 流体云里代表"应用图标"的资源 id。 */
        val ICON_IDS = setOf(
            "img_primary",
            "img_top_right_icon",
            "img_top_right_Immersive_icon",
            "img_top_right_immersive_icon",
            // 21:12 日志：17.99 卡片模板里应用图标控件叫 capsule_icon_*（胶囊两端各一组），
            // 不是老模板的 img_primary；CircleImageLottieView 也算（见 collectAppIcons）。
            "capsule_icon_start_image",
            "capsule_icon_end_image",
            "capsule_icon_start_lottie",
            "capsule_icon_end_lottie",
        )

        /** 这几类图标的真图挂在子 View 上，要连子 View 一起写。 */
        val NESTED_ICON_IDS = setOf(
            "img_top_right_icon",
            "img_top_right_Immersive_icon",
            "img_top_right_immersive_icon",
        )

        /** 这些 id 的图标控件是 Lottie 视图，真图可能挂在内部 bitmap 子 View 上。 */
        val LOTTIE_ICON_IDS = setOf(
            "capsule_icon_start_lottie",
            "capsule_icon_end_lottie",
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

        /** 跳转卡片携带的 deep link / http URL，交给包管理器反查目标应用。 */
        val URL_TOKEN = Regex(
            """(?:https?|bilibili|weixin|alipay|taobao|jd|github|mtt|qq)://[^\s"'<>|,;)\]}]{4,200}""",
            setOf(RegexOption.IGNORE_CASE),
        )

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
        const val APPLY_LATE_MILLIS = 1_500L
        const val MAX_TRACKED_ROOTS = 120
        const val MAX_SCOPES = 8
        const val MAX_SCOPE_DEPTH = 12
        const val MAX_ICON_DEPTH = 24
        const val MAX_ICONS = 2
        const val MAX_ANCESTORS = 24
        const val MAX_ABOVE_SCOPE = 3
        const val DIAGNOSTIC_ANCESTORS = 16
        const val MAX_PACKAGES = 12
        const val CANDIDATE_LIMIT = 6
        const val MAX_CANDIDATE_LENGTH = 48
        const val MAX_MODEL_DEPTH = 3
        const val MAX_MODEL_SUPER = 3
        const val MAX_VISITED_OBJECTS = 400
        const val MAX_MODEL_TEXT_LENGTH = 1024

        /** deep link 反查结果的有效期：卡片从下发到渲染就几秒。 */
        const val LINK_TTL_MILLIS = 8_000L
        const val MAX_DATA_PROBES = 24
        const val MAX_DATA_KEYS = 12
        const val MAX_DATA_VALUE_LENGTH = 200
        const val MAX_PLUGIN_CLASSES = 24
        const val MAX_CARD_CALLBACK_SIGNATURES = 12
        const val MAX_LINK_SCOPES = 12
        const val MAX_APPLY_SKIPS = 24
        const val MAX_ICON_PROBE_ROOTS = 8
        const val MAX_ICON_PROBE_DEPTH = 12
        const val MAX_ICON_PROBE_VIEWS = 60
        const val MAX_ICON_PROBE_NAMES = 16
    }
}
