package com.c17.notify.replace.hook.systemui

import android.content.Context
import android.content.Intent
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import com.c17.notify.replace.diagnostics.DiagnosticEvent
import com.c17.notify.replace.diagnostics.DiagnosticLevel
import com.c17.notify.replace.diagnostics.Diagnostics
import com.c17.notify.replace.diagnostics.OccurrencePolicy
import com.c17.notify.replace.hook.HookRegistrar
import com.c17.notify.replace.hook.runtimeFailure
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * ColorOS 17 流体云（Pantanal Seedling）的应用图标接管。
 *
 * 状态栏胶囊和下拉栏顶部的流体云卡片**不是**通知行：卡片数据由潘塔纳尔 UMS 经 CardServer
 * 下发，SystemUI 里的 `PluginSeedling` 插件负责渲染（插件 APK 在 `OPlusPluginClassLoader`
 * 里，运行在 SystemUI 进程内）。所以通知行的 smallIcon / IconManager / 聚合行那一整套链路
 * 完全碰不到它们，只能直接改插件渲染出来的 ImageView。
 *
 * 插件侧实测结构（ColorOS 17.0.2 日志确认）：
 * - 新模块化卡片 `CardView#seeding_card_view`：
 *   `ModularCenterCommonLayout > FrameLayout#d1_slot > CrossFadeViewSwitcher#container_image_d1 > ImageView`
 *   图标不再叫 `img_primary`，而是 `container_image_d*` 容器里的 ImageView。
 * - 旧卡片：`#section_info > ... > FrameLayout#icon_container > CustomLottieView#img_primary`
 * - 媒体卡：`#header_container > OplusLottieAnimationView#img_top_right_icon`（真图在位图子 View 上）
 * - 胶囊 `CapsuleView`：`#capsule > ... > CustomLottieView#img_primary`，或 `CircleImageView`
 *
 * 图标控件本身不带包名，包名只存在于同一棵 View 上挂的模型对象里，形如
 * `CapsuleModel(key='0|com.jingdong.app.mall|935079901|null|10489')` /
 * `ViewItem: {key: 0|<pkg>|...}`，字段 `packageName` 之类也会兜底读取，所以包名从模型
 * toString（以及 View.tag）里的 key 解析。
 */
internal class FluidCloudHooks(
    private val hooks: HookRegistrar,
    private val diagnostics: Diagnostics,
    private val configuration: SystemUiConfiguration,
    private val members: FluidCloudMembers,
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    private val probeReports = AtomicInteger()
    private val bundleProbes = AtomicInteger()
    private val pluginProbes = AtomicInteger()
    private val cardProbes = AtomicInteger()

    /** 已发现过的插件视图根，配置/主题换代时重新贴一次图标。 */
    private val roots = Collections.synchronizedMap(WeakHashMap<View, Long>())

    /** 同一棵根刚排过任务就不再重复排，避免 addView 和容器 attach 各打一遍。 */
    private val scheduledAt = Collections.synchronizedMap(WeakHashMap<View, Long>())

    /** 图标 View → 它所属应用。插件重绑时优先重新解析，解析不出才用这张表兜底。 */
    private val iconPackages = Collections.synchronizedMap(WeakHashMap<View, String>())

    /** 已经确认属于流体云卡片的图标 View，框架 ImageView.setImageDrawable 只对这些做补偿。 */
    private val trackedIcons = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<ImageView, Boolean>()),
    )

    private val loggedPackages = Collections.synchronizedMap(WeakHashMap<View, String>())
    private val lastSkip = Collections.synchronizedMap(WeakHashMap<View, String>())
    private val dumpedFields = Collections.synchronizedMap(WeakHashMap<View, Boolean>())

    /** 图标控件类的 `setImageDrawable` 只挂一次。 */
    private val hookedClasses = Collections.synchronizedSet(HashSet<String>())

    private val replacementCache = HashMap<String, Drawable>()
    private var replacementRevision = Long.MIN_VALUE

    /** 自己调用 `setImageDrawable` 时不要被自己的 hook 再拦一次。 */
    private val applying = ThreadLocal.withInitial { false }

    /** SystemUI 的 Application，用来解析主题图标（插件上下文里取不到）。 */
    @Volatile
    private var hostApplication: Context? = null

    /** 插件通信 Bundle 里带过来的实时通知包名（onLiveNotificationPost 等），给模型缺包名时兜底。 */
    private val livePackages = LinkedHashMap<String, Long>()

    /** 只有桌面有图标的包才值得换主题图标；系统 UI / 插件自身的包名是模型里的噪声。 */
    @Volatile
    private var launcherPackages: Set<String>? = null
    private val packageValidity = HashMap<String, Boolean>()

    /** 插件数据键诊断去重：同一 method 的同名键只打一次。 */
    private val seenBundleKeys = HashSet<String>()

    fun install() {
        hooks.install(members.containerAttached, "systemui.fluid_cloud.container") { chain ->
            val result = chain.proceed()
            val container = chain.instanceOrNull as? View
            if (container != null) scheduleApply(container)
            result
        }

        // 插件的卡片/胶囊是 addView 进宿主的，这里既能盯到新 View，也能顺手做一次图标替换。
        members.addView?.let { method ->
            hooks.install(method, "systemui.fluid_cloud.add_view") { chain ->
                val result = chain.proceed()
                val child = chain.args.getOrNull(0) as? View
                if (child != null) onPluginViewAdded(child)
                result
            }
        }

        installFrameworkDrawableHook()

        for (method in members.pluginBundles) {
            hooks.install(method, "systemui.fluid_cloud.plugin_bundle") { chain ->
                val result = chain.proceed()
                (result as? Bundle)?.let { bundle ->
                    noteLiveNotification(bundle)
                    probeBundle(bundle)
                }
                result
            }
        }

        members.pluginAdded?.let { method ->
            hooks.install(method, "systemui.fluid_cloud.plugin_loaded") { chain ->
                val result = chain.proceed()
                probePlugin(chain.args)
                result
            }
        }

        for (method in members.cardCallbacks) {
            hooks.install(method, "systemui.fluid_cloud.card_${method.name}") { chain ->
                val result = chain.proceed()
                probeCard(method.name, chain.args)
                result
            }
        }
    }

    /**
     * 新卡片里换图标的是 `CrossFadeViewSwitcher` 内部普通的 `android.widget.ImageView`，
     * 没有插件子类可以挂，只能挂框架的 `setImageDrawable`。SystemUI 里所有图片都会走这里，
     * 所以用 trackedIcons 这张弱表做过滤：只有已经识别成流体云图标的 View 才处理。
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
            if (view != null && applying.get() != true && trackedIcons.contains(view)) {
                val incoming = chain.args.getOrNull(0)
                // 插件清空图标（传 null）时不要补：那是卡片正在收起，补上会闪出一个图标。
                if (incoming is Drawable) {
                    compensate(view, incoming)
                }
            }
            result
        }
    }

    /** 配置快照换代或主题切换后由 SystemUiRuntime 调用。 */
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

    // ------------------------------------------------------------------ 替换

    private fun onPluginViewAdded(child: View) {
        val name = child.javaClass.name
        if (PLUGIN_PACKAGE_PREFIXES.none { name.startsWith(it) }) return
        if (child.javaClass.simpleName in ROOT_VIEW_NAMES) {
            report("流体云插件 View 加入容器", mapOf("child" to name))
        }
        scheduleApply(child)
    }

    private fun scheduleApply(root: View) {
        val now = android.os.SystemClock.uptimeMillis()
        synchronized(scheduledAt) {
            val previous = scheduledAt[root]
            if (previous != null && now - previous < RESCHEDULE_GUARD_MILLIS) return
            if (scheduledAt.size > MAX_TRACKED_ROOTS) return
            scheduledAt[root] = now
        }
        roots[root] = now
        // 图标的 drawable 往往在 addView 之后才贴上（插件异步渲染），排几次补丁比死等一个时机稳。
        for (delay in APPLY_DELAYS_MILLIS) {
            mainHandler.postDelayed({ applyIcons(root) }, delay)
        }
    }

    /**
     * 把这棵子树里的流体云图标换成主题图标。主题图标与下拉栏通知行用的是同一份资源，
     * 换成它之后胶囊/卡片和通知栏看起来才是一套。
     */
    private fun applyIcons(root: View) {
        try {
            val snapshot = configuration.snapshot
            if (!fluidCloudEnabled(snapshot)) return
            val icons = collectIconViews(root)
            if (icons.isEmpty()) {
                // 插件会往里层 View 逐个 addView；只看卡片/胶囊根，避免把诊断日志刷满。
                if (root.javaClass.simpleName in ROOT_VIEW_NAMES) {
                    val images = describeImageViews(root)
                    val signature = "没有可见的应用图标控件[$images]"
                    if (lastSkip[root] != signature) {
                        lastSkip[root] = signature
                        report(
                            "流体云未替换：没有可见的应用图标控件",
                            mapOf(
                                "root" to root.javaClass.simpleName,
                                "tree" to briefTree(root),
                                "images" to images,
                            ),
                        )
                    }
                }
                return
            }
            // 插件里的 View.context 是插件自己的包装上下文，主题引擎在里面取不到桌面图标，
            // 所以优先用 SystemUI 的 Application，拿不到才退回 View 自带的上下文。
            val context = hostContext() ?: root.context?.applicationContext ?: return
            val skipped = ArrayList<String>(icons.size)
            var replaced = 0
            // 多图标的胶囊（左/右两个应用）不能拿单个包名去套，只有单图标或卡片才允许实时通知兜底。
            val allowLiveFallback = icons.size == 1 || root.javaClass.simpleName != "CapsuleView"
            for (icon in icons) {
                val idName = resourceName(icon, icon.id)
                val packageName = packageFor(icon, context, allowLiveFallback)
                if (packageName == null) {
                    val candidates = candidatePackages(icon)
                    skipped += "$idName=无包名" + if (candidates.isEmpty()) "" else "(候选:${candidates.joinToString(",")})"
                    dumpAncestorsOnce(icon, root)
                    continue
                }
                if (!isThemeablePackage(context, packageName)) {
                    skipped += "$packageName=非桌面应用"
                    continue
                }
                val drawable = replacementFor(context, packageName, snapshot)
                if (drawable == null) {
                    skipped += "$packageName=无主题图标"
                    continue
                }
                val targets = iconTargets(icon)
                var applied = false
                for (target in targets) {
                    iconPackages[target] = packageName
                    trackedIcons.add(target)
                    hookIconClass(target)
                    if (target.drawable === drawable) continue
                    setIconDrawable(target, drawable)
                    applied = true
                }
                if (!applied) {
                    skipped += "$packageName=已是主题图标"
                    continue
                }
                replaced++
                val previous = loggedPackages[icon]
                if (previous != packageName) {
                    loggedPackages[icon] = packageName
                    diagnostics.report(
                        level = DiagnosticLevel.Info,
                        event = DiagnosticEvent.PackageIconResolved,
                        message = "流体云图标已替换：$packageName",
                        attributes = mapOf(
                            "package" to packageName,
                            "id" to idName,
                            "root" to root.javaClass.simpleName,
                            "revision" to snapshot.revision,
                        ),
                        occurrence = OccurrencePolicy.Once("fluid_cloud:icon:$packageName:${snapshot.revision}"),
                    )
                }
            }
            if (skipped.isNotEmpty()) {
                reportSkip(
                    root,
                    "图标跳过：${skipped.joinToString("，")}",
                    mapOf(
                        "root" to root.javaClass.simpleName,
                        "replaced" to replaced,
                        "icons" to icons.size,
                    ),
                )
            }
        } catch (exception: Exception) {
            diagnostics.runtimeFailure(
                scope = "fluid_cloud:apply",
                message = "流体云图标替换失败，保留插件原始图标",
                cause = exception,
                revision = configuration.snapshot.revision,
            )
        }
    }

    /** 插件重绑把原图盖回来时，重新贴主题图标。 */
    private fun compensate(view: ImageView, incoming: Drawable) {
        val snapshot = configuration.snapshot
        if (!fluidCloudEnabled(snapshot)) return
        val context = hostContext() ?: view.context?.applicationContext ?: return
        val packageName = packageFor(view, context, allowLiveFallback = false)
            ?: iconPackages[view]
            ?: return
        if (!isThemeablePackage(context, packageName)) return
        val drawable = replacementFor(context, packageName, snapshot) ?: return
        if (incoming === drawable) return
        iconPackages[view] = packageName
        setIconDrawable(view, drawable)
    }

    private fun fluidCloudEnabled(snapshot: RuntimeSnapshot): Boolean =
        snapshot.config.panelIconReplacementEnabled &&
            snapshot.config.mcsNotifyIconEnabled &&
            snapshot.resolver.panelThemeIconsEnabled()

    /** 替换没发生时要能从日志看出卡在哪一步，否则只能靠猜。同一棵根同一原因只打一次。 */
    private fun reportSkip(root: View, reason: String, extra: Map<String, Any?> = emptyMap()) {
        if (lastSkip.put(root, reason) == reason) return
        report("流体云未替换：$reason", extra + ("root" to root.javaClass.simpleName))
    }

    private fun briefTree(root: View): String {
        val nodes = ArrayList<String>(8)
        collect(root, 0, nodes)
        return nodes.take(BRIEF_TREE_NODES).joinToString(" / ") { it.substringAfter('|') }
    }

    /**
     * 包名取不到时把图标往上几层的字段打出来：模型挂在哪一层、字段叫什么，只能靠这个定位。
     * 每棵树只打一次；每一层单独一条日志，避免整行超过 logcat 长度上限被截断。
     */
    private fun dumpAncestorsOnce(icon: View, root: View) {
        if (dumpedFields.put(root, true) != null) return
        try {
            var node: View? = icon
            var depth = 0
            while (depth < MODEL_ANCESTORS) {
                val current = node ?: break
                val clazz = current.javaClass
                val fields = ArrayList<String>(MODEL_FIELDS)
                try {
                    for (field in clazz.declaredFields) {
                        if (Modifier.isStatic(field.modifiers) || fields.size >= MODEL_FIELDS) continue
                        field.isAccessible = true
                        val value = runCatching { field.get(current) }.getOrNull()
                        val text = value?.let { runCatching { it.toString() }.getOrNull() }
                        fields += "${field.name}:${field.type.simpleName}=${text?.take(MODEL_VALUE_LENGTH) ?: "null"}"
                    }
                } catch (_: Exception) {
                    // 插件类字段读不到就跳过这一层，不影响其它层。
                }
                val tag = runCatching { current.tag?.toString() }.getOrNull()
                report(
                    "流体云模型字段 $depth/${root.javaClass.simpleName}",
                    mapOf(
                        "cls" to (clazz.name + if (current.id != View.NO_ID) "#${resourceName(current, current.id)}" else ""),
                        "tag" to tag?.take(MODEL_VALUE_LENGTH),
                        "fields" to fields.joinToString(", "),
                    ),
                )
                node = current.parent as? View
                depth++
            }
        } catch (exception: Exception) {
            diagnostics.runtimeFailure(
                scope = "fluid_cloud:dump_fields",
                message = "流体云模型字段探测失败",
                cause = exception,
                revision = configuration.snapshot.revision,
            )
        }
    }

    /** 诊断用：列出子树里所有 ImageView 的类名/id/图，确认是不是有没认出来的图标控件。 */
    private fun describeImageViews(root: View): String {
        val out = ArrayList<String>(6)
        fun walk(view: View, depth: Int) {
            if (out.size >= MAX_IMAGE_PROBES || depth > MAX_NODES) return
            if (view is ImageView) {
                val drawable = view.drawable
                out += buildString {
                    append(view.javaClass.simpleName)
                    if (view.id != View.NO_ID) append('#').append(resourceName(view, view.id))
                    append('=').append(drawable?.javaClass?.simpleName ?: "null")
                    if (drawable is BitmapDrawable) append(' ').append(drawable.bitmap?.width).append('x').append(drawable.bitmap?.height)
                    if (view.visibility != View.VISIBLE) append(" vis=").append(view.visibility)
                }
            }
            if (view is ViewGroup && out.size < MAX_IMAGE_PROBES) {
                for (index in 0 until view.childCount) walk(view.getChildAt(index), depth + 1)
            }
        }
        walk(root, 0)
        return out.joinToString(" / ")
    }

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
            val launcher = launcherPackageSet(context)
            when {
                launcher.contains(packageName) -> true
                pm.getLaunchIntentForPackage(packageName) != null -> true
                else -> {
                    // 包可见性受限时 queryIntentActivities 可能不全；第三方应用按非系统包放行。
                    val info = runCatching { pm.getApplicationInfo(packageName, 0) }.getOrNull()
                    info != null && (info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0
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
            val now = android.os.SystemClock.uptimeMillis()
            val single = runCatching { bundle.get("statusBarNotification") }.getOrNull()
            if (single is StatusBarNotification) recordLive(single.packageName, now)
            val list = runCatching {
                bundle.get("statusBarNotifications") ?: bundle.get("statusBarNotificationList")
            }.getOrNull()
            if (list is Iterable<*>) {
                for (item in list) if (item is StatusBarNotification) recordLive(item.packageName, now)
            }
        } catch (_: Exception) {
            // 数据格式变化不影响主流程
        }
    }

    private fun recordLive(packageName: String, now: Long) {
        synchronized(livePackages) {
            livePackages[packageName] = now
            val iterator = livePackages.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (now - entry.value > LIVE_PACKAGE_TTL_MILLIS || livePackages.size > 8) iterator.remove()
            }
        }
    }

    private fun recentSingleLivePackage(context: Context): String? {
        val now = android.os.SystemClock.uptimeMillis()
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
            val application = Class.forName("android.app.ActivityThread")
                .getDeclaredMethod("currentApplication")
                .apply { isAccessible = true }
                .invoke(null) as? Context
            if (application != null) hostApplication = application
            application
        } catch (_: Exception) {
            null
        }
    }

    private fun setIconDrawable(icon: ImageView, drawable: Drawable) {
        if (applying.get() == true) return
        applying.set(true)
        try {
            if (icon.drawable !== drawable) icon.setImageDrawable(drawable)
        } catch (exception: Exception) {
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

    /**
     * 媒体卡的 `img_top_right_icon` 是包了一层的 Lottie 容器，真图挂在它的位图子 View 上，
     * 所以这类控件连里面的第一个 ImageView 一起写；其余（img_primary、container_image_* 里
     * 的 ImageView 等）只写自己。
     */
    private fun iconTargets(icon: ImageView): List<ImageView> {
        val idName = resourceName(icon, icon.id)
        if (idName !in NESTED_ICON_IDS) return listOf(icon)
        // ImageView 与 ViewGroup 是兄弟类型，Kotlin 会把 `icon is ViewGroup` 判成常量检查，
        // 这里先退到 View 再判，运行时对插件里的 Lottie 容器才成立。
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

    /**
     * 插件重新绑定卡片时会再调一次 `setImageDrawable`，把我们贴的图标盖回原图；挂住图标控件类
     * 的这个方法，之后每次重绑都把主题图标补上去。
     */
    private fun hookIconClass(icon: ImageView) {
        val clazz = icon.javaClass
        if (!hookedClasses.add(clazz.name)) return
        val method: Method = try {
            clazz.getMethod("setImageDrawable", Drawable::class.java)
        } catch (_: NoSuchMethodException) {
            return
        }
        // 只有插件自己（或 Lottie 包装类）重写了 setImageDrawable 才值得挂；挂到框架的
        // ImageView.setImageDrawable 会重复命中 framework_drawable 钩子。
        val declaring = method.declaringClass.name
        if (declaring == "android.widget.ImageView" || declaring == "android.view.View") return
        hooks.install(method, "systemui.fluid_cloud.icon_drawable") { chain ->
            val result = chain.proceed()
            val view = chain.instanceOrNull as? ImageView
            if (view != null && applying.get() != true && trackedIcons.contains(view)) {
                val incoming = chain.args.getOrNull(0)
                if (incoming is Drawable) compensate(view, incoming)
            }
            result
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
        } catch (exception: Exception) {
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
     * 从图标 View 往上找最近的、挂得住模型的那一层；双卡胶囊的左右图标按位置取对应包名。
     *
     * 这里不能先查 `iconPackages` 的缓存：插件的卡片 View 是复用的，同一个 View 换一张卡之后
     * 旧包名还留在表里，先查缓存会一直贴错应用。缓存只在解析不出包名时兜底。
     */
    private fun packageFor(icon: View, context: Context, allowLiveFallback: Boolean): String? {
        var current: View? = icon
        var depth = 0
        while (current != null && depth < MAX_ANCESTORS) {
            val raw = packagesOf(current)
            if (raw.isNotEmpty()) {
                val valid = raw.filter { isThemeablePackage(context, it) }.distinct()
                if (valid.isNotEmpty()) {
                    val index = iconIndexIn(icon, current, valid.size)
                    // 两个图标却只解析出一个包名时不硬套：第二个图标留原样比贴错图标好。
                    return valid.getOrNull(index)
                }
            }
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
        while (current != null && depth < MAX_ANCESTORS && out.size < CANDIDATE_LIMIT) {
            for (pkg in packagesOf(current)) {
                if (out.size >= CANDIDATE_LIMIT) break
                out += pkg
            }
            current = current.parent as? View
            depth++
        }
        return out.toList()
    }

    private fun iconIndexIn(icon: View, ancestor: View, size: Int): Int {
        if (size <= 1) return 0
        val index = collectIconViews(ancestor).indexOfFirst { it === icon }
        return if (index < 0) 0 else index
    }

    /** 模型里的包名只出现在 key 上：`0|com.jingdong.app.mall|935079901|null|10489`。 */
    private fun packagesOf(view: View): List<String> {
        val result = LinkedHashSet<String>()
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        try {
            harvestFromObject(view, 0, result, visited)
            val tag = view.tag
            if (tag != null) harvestValue(tag, 0, result, visited)
        } catch (exception: Exception) {
            diagnostics.runtimeFailure(
                scope = "fluid_cloud:packages",
                message = "解析流体云卡片所属应用失败",
                cause = exception,
                revision = configuration.snapshot.revision,
            )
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
                if (Modifier.isStatic(field.modifiers)) continue
                if (field.type.isPrimitive) continue
                // String / 集合 / Map / 数组虽然是平台类型，但模型里的包名经常就放在这些字段里，
                // 不能像其它平台对象那样直接跳过。
                val fieldType = field.type
                val traversable = fieldType == String::class.java ||
                    Collection::class.java.isAssignableFrom(fieldType) ||
                    Map::class.java.isAssignableFrom(fieldType) ||
                    fieldType.isArray
                if (!traversable && isPlatformClass(fieldType.name)) continue
                val value = readField(field, target) ?: continue
                if (value is String && PACKAGE_FIELD_NAMES.matches(field.name) && looksLikePackage(value)) {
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
        // visited 集合防互相引用绕圈；即使 toString 里已有候选，也继续挖字段直到深度上限。
        if (depth >= MAX_MODEL_DEPTH) return
        harvestFromObject(value, depth + 1, out, visited)
    }

    private fun collectPackagesFromText(text: String, out: MutableSet<String>) {
        for (match in PACKAGE_IN_KEY.findAll(text)) {
            if (out.size >= MAX_PACKAGES) return
            out += match.groupValues[1]
        }
        // 模型/URL/序列化串里直接出现的包名（是否桌面应用由 isThemeablePackage 再过滤）。
        if (text.length <= 2048) {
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

    /**
     * 图标控件：
     * 1. 旧模板的固定 id（img_primary 等）；
     * 2. 新模块化卡片里 `container_image_*` / `CrossFade*` 容器内部的 ImageView；
     * 3. 胶囊里的 CircleImageView（无 id，按类名认）。
     * 只收当前真的在显示（可见或已经有图）的控件。
     */
    private fun collectIconViews(root: View): List<ImageView> {
        val result = LinkedHashSet<ImageView>()
        fun walk(view: View, depth: Int, inContainer: Boolean) {
            if (depth > MAX_NODES || result.size >= MAX_ICONS) return
            val container = inContainer || isIconContainer(view)
            if (view is ImageView) {
                val idName = resourceName(view, view.id)
                val circle = view.javaClass.simpleName.contains("CircleImage", ignoreCase = true)
                val candidate = idName in ICON_IDS || container || (circle && view.drawable != null)
                if (candidate && (view.visibility == View.VISIBLE || view.drawable != null)) {
                    result += view
                }
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) walk(view.getChildAt(index), depth + 1, container)
            }
        }
        walk(root, 0, false)
        return result.toList()
    }

    private fun isIconContainer(view: View): Boolean {
        val name = resourceName(view, view.id)
        return name.startsWith("container_image") ||
            view.javaClass.simpleName.contains("CrossFade", ignoreCase = true)
    }

    // ------------------------------------------------------------------ 探测

    private fun probeCard(callback: String, args: List<Any?>) {
        if (cardProbes.incrementAndGet() > MAX_CARD_PROBES) return
        try {
            val card = args.getOrNull(1) ?: return
            val attributes = mutableMapOf<String, Any?>(
                "callback" to callback,
                "card_class" to card.javaClass.name,
            )
            for (getter in CARD_GETTERS) {
                val method = card.javaClass.declaredMethods.firstOrNull {
                    it.name.startsWith(getter) && it.parameterTypes.isEmpty()
                } ?: continue
                method.isAccessible = true
                attributes[getter] = try {
                    method.invoke(card)?.toString()?.take(MAX_VALUE_LENGTH)
                } catch (exception: Exception) {
                    "error:${exception.javaClass.simpleName}"
                }
            }
            report("流体云卡片生命周期 $callback", attributes)
        } catch (exception: Exception) {
            diagnostics.runtimeFailure(
                scope = "fluid_cloud:probe_card",
                message = "流体云卡片信息探测失败",
                cause = exception,
                revision = configuration.snapshot.revision,
            )
        }
    }

    private fun probePlugin(args: List<Any?>) {
        if (pluginProbes.incrementAndGet() > MAX_PLUGIN_PROBES) return
        try {
            // onPluginAdded(SeedlingPlugin, ...)：第一个参数就是插件实例。
            val plugin = args.getOrNull(0)
            val loader = plugin?.javaClass?.classLoader
            report(
                "流体云插件已加载",
                mapOf(
                    "plugin" to (plugin?.javaClass?.name ?: "null"),
                    "loader" to (loader?.javaClass?.name ?: "null"),
                    "apk" to (loader?.toString()?.take(MAX_VALUE_LENGTH) ?: "null"),
                ),
            )
        } catch (exception: Exception) {
            diagnostics.runtimeFailure(
                scope = "fluid_cloud:probe_plugin",
                message = "流体云插件信息探测失败",
                cause = exception,
                revision = configuration.snapshot.revision,
            )
        }
    }

    private fun collect(view: View, depth: Int, out: MutableList<String>) {
        if (out.size >= TREE_MAX_NODES) return
        out += describe(view, depth)
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) collect(view.getChildAt(index), depth + 1, out)
        }
    }

    private fun describe(view: View, depth: Int): String = buildString {
        append(depth).append('|')
        append(view.javaClass.simpleName)
        val id = view.id
        if (id != View.NO_ID) append('#').append(resourceName(view, id))
        append(' ').append(view.width).append('x').append(view.height)
        if (view.visibility != View.VISIBLE) append(" vis=").append(view.visibility)
        when (view) {
            is ImageView -> {
                val drawable = view.drawable
                append(" drawable=").append(drawable?.javaClass?.simpleName ?: "null")
                if (drawable is BitmapDrawable) {
                    append(" bmp=").append(drawable.bitmap?.width).append('x')
                    append(drawable.bitmap?.height)
                }
            }

            is TextView -> {
                val text = view.text?.toString()?.replace('\n', ' ')
                if (!text.isNullOrEmpty()) append(" text=").append(text.take(MAX_TEXT_LENGTH))
            }
        }
    }

    private fun probeBundle(bundle: Bundle) {
        if (bundleProbes.incrementAndGet() > MAX_BUNDLE_PROBES) return
        try {
            val method = runCatching { bundle.get("method")?.toString() }.getOrNull()
            for (key in bundle.keySet().sorted()) {
                val dedupe = "$method|$key|${bundle.get(key)?.javaClass?.simpleName}"
                synchronized(seenBundleKeys) {
                    if (!seenBundleKeys.add(dedupe)) continue
                    if (seenBundleKeys.size > MAX_BUNDLE_KEYS) return
                }
                val value = bundle.get(key)
                report(
                    "流体云插件数据键 $key",
                    mapOf(
                        "key" to key,
                        "type" to (value?.javaClass?.simpleName ?: "null"),
                        "value" to value?.toString()?.take(MAX_VALUE_LENGTH),
                    ),
                )
            }
        } catch (exception: Exception) {
            diagnostics.runtimeFailure(
                scope = "fluid_cloud:probe_bundle",
                message = "流体云插件数据探测失败",
                cause = exception,
                revision = configuration.snapshot.revision,
            )
        }
    }

    private fun report(message: String, attributes: Map<String, Any?>) {
        if (probeReports.incrementAndGet() > MAX_PROBE_REPORTS) return
        diagnostics.report(
            level = DiagnosticLevel.Debug,
            event = DiagnosticEvent.FluidCloudProbe,
            message = message,
            attributes = attributes,
            occurrence = OccurrencePolicy.Always,
        )
    }

    private fun resourceName(view: View, id: Int): String = try {
        view.resources.getResourceEntryName(id)
    } catch (_: Exception) {
        id.toString()
    }

    private companion object {
        /** 插件类名前缀：只有插件自己的 View 才值得处理。 */
        val PLUGIN_PACKAGE_PREFIXES = listOf("com.oplus.systemui.plugins.seedling")

        /** 只对卡片/胶囊根打缺失诊断，插件内层 View 不刷日志。 */
        val ROOT_VIEW_NAMES = setOf("CardView", "CapsuleView", "SeedlingCardView")

        /** 流体云里代表"应用图标"的资源 id。 */
        val ICON_IDS = setOf(
            "img_primary",
            "img_secondary",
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
        val PACKAGE_FIELD_NAMES = Regex("""(?i)^(package|pkg|pkn|packageName|appPackageName|clientPackageName?)$""")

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

        /** 补丁时间点：插件渲染、重新绑定、动画结束各有延迟，多打几次。 */
        val APPLY_DELAYS_MILLIS = longArrayOf(150L, 500L, 1_200L, 2_400L)

        const val RESCHEDULE_GUARD_MILLIS = 80L
        const val MAX_TRACKED_ROOTS = 160
        const val MAX_ANCESTORS = 12
        const val MAX_BUNDLE_PROBES = 40
        const val MAX_BUNDLE_KEYS = 60
        const val MAX_PLUGIN_PROBES = 2
        const val MAX_CARD_PROBES = 10
        const val MAX_PROBE_REPORTS = 400
        const val MAX_NODES = 320
        const val TREE_MAX_NODES = 40
        const val MAX_IMAGE_PROBES = 20
        const val MAX_ICONS = 4
        const val MAX_PACKAGES = 20
        const val CANDIDATE_LIMIT = 8
        const val MAX_MODEL_DEPTH = 5
        const val MAX_MODEL_SUPER = 4
        const val MAX_VISITED_OBJECTS = 3000
        const val MAX_TEXT_LENGTH = 16
        const val MAX_VALUE_LENGTH = 120
        /** 实时通知包名兜底的有效时间：卡片的实时通知刚发出来/刚更新。 */
        const val LIVE_PACKAGE_TTL_MILLIS = 45_000L

        /** 诊断用的短输出上限：日志里一行看完，不要整棵树。 */
        const val BRIEF_TREE_NODES = 30
        const val MODEL_ANCESTORS = 12
        const val MODEL_FIELDS = 8
        const val MODEL_VALUE_LENGTH = 40

        /** `SeedlingCard` 上的关键 getter（部分带 `$seedling_...` 后缀，按前缀匹配）。 */
        val CARD_GETTERS =
            listOf("getClientName", "getServiceId", "getWidgetCode", "getHost", "getPageId")
    }
}
