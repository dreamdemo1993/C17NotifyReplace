package com.c17.notify.replace.hook.systemui

import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 流体云（Pantanal Seedling）**只读探针**：只观察、不写任何图标。
 *
 * 状态栏胶囊和下拉栏顶部的流体云卡片不是通知行：卡片数据由潘塔纳尔下发，SystemUI 里的
 * Seedling 插件负责渲染（插件 APK 在 OPlusPluginClassLoader 里，运行在 SystemUI 进程内），
 * 通知行的 smallIcon / IconManager 那一整套链路完全碰不到它们。
 *
 * 之前两版"直接在 View 层改 ImageView"的实现都因为结构/时机不可靠而回退。这次先只把结构
 * 打出来，用来回答三个问题：
 * 1. 17.99 上卡片/胶囊由哪些 View 渲染、图标控件的类名和 id 是什么；
 * 2. 包名挂在哪个模型对象上（还是只存在于插件 Bundle 里）；
 * 3. 插件数据 Bundle 里有哪些键、卡片生命周期回调能拿到什么。
 *
 * 所有输出都走 [DiagnosticEvent.FluidCloudProbe]，已加入 release 放行列表；每条都带上
 * 根 View 的签名去重，每个进程最多 [MAX_PROBE_REPORTS] 条，避免刷爆日志。
 */
internal class FluidCloudProbeHooks(
    private val hooks: HookRegistrar,
    private val diagnostics: Diagnostics,
    private val configuration: SystemUiConfiguration,
    private val members: FluidCloudMembers,
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    private val reportCount = AtomicInteger()
    private val bundleProbes = AtomicInteger()
    private val pluginProbes = AtomicInteger()
    private val cardProbes = AtomicInteger()

    /** 根 View → 上次打印的签名，树没变就不重复打。 */
    private val lastSignature =
        Collections.synchronizedMap(WeakHashMap<View, String>())

    /** 同一棵根刚排过任务就不再重复排。 */
    private val scheduledAt =
        Collections.synchronizedMap(WeakHashMap<View, Long>())

    /** 已经打印过模型字段的根。 */
    private val dumpedRoots =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<View, Boolean>()))

    /** 插件数据键诊断去重：同一 method 的同名键只打一次。 */
    private val seenBundleKeys = HashSet<String>()

    fun install() {
        hooks.install(members.containerAttached, "systemui.fluid_cloud_probe.container") { chain ->
            val result = chain.proceed()
            (chain.instanceOrNull as? View)?.let { container ->
                report(
                    "流体云胶囊容器已 attach",
                    mapOf("container" to container.javaClass.name),
                )
                scheduleProbe(container)
            }
            result
        }

        members.addView?.let { method ->
            hooks.install(method, "systemui.fluid_cloud_probe.add_view") { chain ->
                val result = chain.proceed()
                val child = chain.args.getOrNull(0) as? View
                val parent = chain.instanceOrNull as? View
                if (child != null && parent != null) {
                    val parentName = parent.javaClass.name
                    val interesting = parentName.contains("CapsulePluginContainer") ||
                        parentName.contains("seedling", ignoreCase = true) ||
                        looksLikePluginView(child)
                    if (interesting) scheduleProbe(rootOf(child))
                }
                result
            }
        }

        for (method in members.pluginBundles) {
            hooks.install(method, "systemui.fluid_cloud_probe.bundle") { chain ->
                val result = chain.proceed()
                (result as? Bundle)?.let(::probeBundle)
                result
            }
        }

        members.pluginAdded?.let { method ->
            hooks.install(method, "systemui.fluid_cloud_probe.plugin") { chain ->
                val result = chain.proceed()
                probePlugin(chain.args)
                result
            }
        }

        for (method in members.cardCallbacks) {
            hooks.install(method, "systemui.fluid_cloud_probe.card_${method.name}") { chain ->
                val result = chain.proceed()
                probeCard(method.name, chain.args)
                result
            }
        }
    }

    private fun looksLikePluginView(view: View): Boolean {
        val name = view.javaClass.name
        return PLUGIN_PACKAGE_PREFIXES.any { name.startsWith(it) } ||
            name.contains("seedling", ignoreCase = true) ||
            view.javaClass.simpleName in ROOT_VIEW_NAMES
    }

    /** 往上找到容器（或最外层插件根），探针只打一棵树的根，内层 addView 不刷屏。 */
    private fun rootOf(view: View): View {
        var root: View = view
        var current: View? = view
        var depth = 0
        while (current != null && depth < MAX_ROOT_WALK) {
            val name = current.javaClass.name
            if (name.contains("CapsulePluginContainer") ||
                current.javaClass.simpleName in ROOT_VIEW_NAMES
            ) {
                root = current
            }
            current = current.parent as? View
            depth++
        }
        return root
    }

    private fun scheduleProbe(root: View) {
        val now = android.os.SystemClock.uptimeMillis()
        synchronized(scheduledAt) {
            val previous = scheduledAt[root]
            if (previous != null && now - previous < RESCHEDULE_GUARD_MILLIS) return
            if (scheduledAt.size > MAX_TRACKED_ROOTS) return
            scheduledAt[root] = now
        }
        // 插件渲染、重新绑定各有延迟：多打几次，签名变了才输出。
        for (delay in PROBE_DELAYS_MILLIS) {
            mainHandler.postDelayed({ probeRoot(root) }, delay)
        }
    }

    private fun probeRoot(root: View) {
        try {
            if (!configuration.snapshot.config.panelIconReplacementEnabled) return
            val tree = briefTree(root)
            val images = describeImageViews(root)
            val icons = iconViews(root)
            val candidatesById = icons.map { icon -> idName(icon) to candidatePackages(icon) }
            val packages = candidatesById.joinToString("; ") { (id, candidates) ->
                "$id=${candidates.joinToString(",").ifEmpty { "无" }}"
            }
            val signature = "$tree|$images|$packages"
            synchronized(lastSignature) {
                if (lastSignature[root] == signature) return
                lastSignature[root] = signature
            }
            report(
                "流体云视图结构（${root.javaClass.simpleName}）",
                mapOf(
                    "root" to root.javaClass.name,
                    "tree" to tree,
                    "images" to images,
                    "icons" to icons.size.toString(),
                    "packages" to packages,
                ),
            )
            // 包名一个都解析不出来时，把图标祖先链的字段打出来：模型挂在哪一层、字段叫什么，
            // 只能靠这个定位。每棵树只打一次。
            if (icons.isNotEmpty() && candidatesById.all { (_, candidates) -> candidates.isEmpty() }) {
                dumpAncestorsOnce(icons.first(), root)
            }
        } catch (exception: Throwable) {
            diagnostics.runtimeFailure(
                scope = "fluid_cloud_probe:root",
                message = "流体云视图结构探测失败",
                cause = exception,
                revision = configuration.snapshot.revision,
            )
        }
    }

    /** 子树里所有 ImageView（类名、id、图），不限"像图标"的，先看清插件到底用了什么控件。 */
    private fun iconViews(root: View): List<ImageView> {
        val out = ArrayList<ImageView>(4)
        fun walk(view: View, depth: Int) {
            if (depth > MAX_DEPTH || out.size >= MAX_ICONS) return
            if (view is ImageView) out += view
            if (view is ViewGroup && out.size < MAX_ICONS) {
                for (index in 0 until view.childCount) walk(view.getChildAt(index), depth + 1)
            }
        }
        walk(root, 0)
        return out
    }

    private fun describeImageViews(root: View): String {
        val out = ArrayList<String>(6)
        fun walk(view: View, depth: Int) {
            if (out.size >= MAX_IMAGE_PROBES || depth > MAX_DEPTH) return
            if (view is ImageView) {
                val drawable = view.drawable
                out += buildString {
                    append(view.javaClass.simpleName)
                    if (view.id != View.NO_ID) append('#').append(idName(view))
                    append('=').append(drawable?.javaClass?.simpleName ?: "null")
                    if (drawable is BitmapDrawable) {
                        append(' ').append(drawable.bitmap?.width).append('x')
                        append(drawable.bitmap?.height)
                    }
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

    private fun briefTree(root: View): String {
        val nodes = ArrayList<String>(8)
        fun collect(view: View, depth: Int) {
            if (nodes.size >= BRIEF_TREE_NODES || depth > MAX_DEPTH) return
            nodes += describe(view, depth)
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) collect(view.getChildAt(index), depth + 1)
            }
        }
        collect(root, 0)
        return nodes.joinToString(" / ")
    }

    private fun describe(view: View, depth: Int): String = buildString {
        append(depth).append('|')
        append(view.javaClass.simpleName)
        val id = view.id
        if (id != View.NO_ID) append('#').append(idName(view))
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

    /** 把图标往上几层的字段打出来：模型挂在哪一层、字段叫什么。每棵树只打一次。 */
    private fun dumpAncestorsOnce(icon: ImageView, root: View) {
        if (!dumpedRoots.add(root)) return
        try {
            var node: View? = icon
            var depth = 0
            while (depth < MODEL_ANCESTORS) {
                val current = node ?: break
                val fields = ArrayList<String>(MODEL_FIELDS)
                try {
                    for (field in current.javaClass.declaredFields) {
                        if (Modifier.isStatic(field.modifiers) || fields.size >= MODEL_FIELDS) continue
                        field.isAccessible = true
                        val value = runCatching { field.get(current) }.getOrNull()
                        val text = value?.let { runCatching { it.toString() }.getOrNull() }
                        fields += "${field.name}:${field.type.simpleName}=" +
                            (text?.take(MODEL_VALUE_LENGTH) ?: "null")
                    }
                } catch (_: Exception) {
                    // 插件类字段读不到就跳过这一层，不影响其它层。
                }
                val tag = runCatching { current.tag?.toString() }.getOrNull()
                report(
                    "流体云模型字段 $depth/${root.javaClass.simpleName}",
                    mapOf(
                        "cls" to (current.javaClass.name + if (current.id != View.NO_ID) {
                            "#${idName(current)}"
                        } else {
                            ""
                        }),
                        "tag" to tag?.take(MODEL_VALUE_LENGTH),
                        "fields" to fields.joinToString(", "),
                    ),
                )
                node = current.parent as? View
                depth++
            }
        } catch (exception: Throwable) {
            diagnostics.runtimeFailure(
                scope = "fluid_cloud_probe:dump_fields",
                message = "流体云模型字段探测失败",
                cause = exception,
                revision = configuration.snapshot.revision,
            )
        }
    }

    // ------------------------------------------------------------------ 包名候选（只读）

    /** 诊断：把整条祖先链上读到的候选包名都列出来（含被过滤掉的系统包）。 */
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

    private fun packagesOf(view: View): List<String> {
        val result = LinkedHashSet<String>()
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        try {
            harvestFromObject(view, 0, result, visited)
            val tag = view.tag
            if (tag != null) harvestValue(tag, 0, result, visited)
        } catch (_: Throwable) {
            // 只读探针：单个 View 反射失败不影响其它层。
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
        if (depth >= MAX_MODEL_DEPTH) return
        harvestFromObject(value, depth + 1, out, visited)
    }

    private fun collectPackagesFromText(text: String, out: MutableSet<String>) {
        for (match in PACKAGE_IN_KEY.findAll(text)) {
            if (out.size >= MAX_PACKAGES) return
            out += match.groupValues[1]
        }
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

    private fun isPlatformClass(name: String): Boolean =
        PLATFORM_PREFIXES.any { name.startsWith(it) }

    // ------------------------------------------------------------------ Bundle / 插件 / 卡片

    private fun probeBundle(bundle: Bundle) {
        if (bundleProbes.incrementAndGet() > MAX_BUNDLE_PROBES) return
        try {
            val method = runCatching { bundle.get("method")?.toString() }.getOrNull()
            for (key in bundle.keySet().sorted()) {
                val value = runCatching { bundle.get(key) }.getOrNull()
                val dedupe = "$method|$key|${value?.javaClass?.simpleName}"
                synchronized(seenBundleKeys) {
                    if (!seenBundleKeys.add(dedupe)) continue
                    if (seenBundleKeys.size > MAX_BUNDLE_KEYS) return
                }
                report(
                    "流体云插件数据键 $key",
                    mapOf(
                        "key" to key,
                        "method" to method,
                        "type" to (value?.javaClass?.simpleName ?: "null"),
                        "value" to value?.toString()?.take(MAX_VALUE_LENGTH),
                    ),
                )
            }
        } catch (exception: Throwable) {
            diagnostics.runtimeFailure(
                scope = "fluid_cloud_probe:bundle",
                message = "流体云插件数据探测失败",
                cause = exception,
                revision = configuration.snapshot.revision,
            )
        }
    }

    private fun probePlugin(args: List<Any?>) {
        if (pluginProbes.incrementAndGet() > MAX_PLUGIN_PROBES) return
        try {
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
        } catch (exception: Throwable) {
            diagnostics.runtimeFailure(
                scope = "fluid_cloud_probe:plugin",
                message = "流体云插件信息探测失败",
                cause = exception,
                revision = configuration.snapshot.revision,
            )
        }
    }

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
        } catch (exception: Throwable) {
            diagnostics.runtimeFailure(
                scope = "fluid_cloud_probe:card",
                message = "流体云卡片信息探测失败",
                cause = exception,
                revision = configuration.snapshot.revision,
            )
        }
    }

    private fun report(message: String, attributes: Map<String, Any?>) {
        if (!configuration.snapshot.config.panelIconReplacementEnabled) return
        if (reportCount.incrementAndGet() > MAX_PROBE_REPORTS) return
        diagnostics.report(
            level = DiagnosticLevel.Info,
            event = DiagnosticEvent.FluidCloudProbe,
            message = "流体云探针：$message",
            attributes = attributes,
            occurrence = OccurrencePolicy.Always,
        )
    }

    private fun idName(view: View): String = try {
        view.resources.getResourceEntryName(view.id)
    } catch (_: Exception) {
        view.id.toString()
    }

    private companion object {
        /** 插件类名前缀：只有插件自己的 View 才值得处理。 */
        val PLUGIN_PACKAGE_PREFIXES = listOf("com.oplus.systemui.plugins.seedling")

        /** 只对卡片/胶囊根打诊断，插件内层 View 不刷日志。 */
        val ROOT_VIEW_NAMES = setOf("CardView", "CapsuleView", "SeedlingCardView")

        /** 卡片模型的 key：`0|<pkg>|<id>|null|<n>`，包名一定带点。 */
        val PACKAGE_IN_KEY = Regex("""\|([A-Za-z][A-Za-z0-9_]*\.(?:[A-Za-z0-9_]+\.)*[A-Za-z0-9_]+)\|""")

        /** 模型字段 / extras 键里常见的包名字段名。 */
        val PACKAGE_FIELD_NAMES = Regex("""(?i)^(package|pkg|pkn|packageName|appPackageName|clientPackageName?)$""")

        /** 单独的包名形态字符串（model 直接存字段时兜底）。 */
        val PACKAGE_PLAIN = Regex("""^[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+)+$""")

        /** 任意字符串里出现的包名样式 token。 */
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

        /** 探针时间点：插件渲染、重新绑定、动画结束各有延迟。 */
        val PROBE_DELAYS_MILLIS = longArrayOf(150L, 600L, 1_500L)

        const val RESCHEDULE_GUARD_MILLIS = 80L
        const val MAX_TRACKED_ROOTS = 80
        const val MAX_ROOT_WALK = 8
        const val MAX_DEPTH = 12
        const val MAX_ANCESTORS = 10
        const val MAX_BUNDLE_PROBES = 40
        const val MAX_BUNDLE_KEYS = 60
        const val MAX_PLUGIN_PROBES = 2
        const val MAX_CARD_PROBES = 10
        const val MAX_PROBE_REPORTS = 300
        const val MAX_ICONS = 4
        const val MAX_IMAGE_PROBES = 20
        const val MAX_PACKAGES = 20
        const val CANDIDATE_LIMIT = 8
        const val MAX_MODEL_DEPTH = 5
        const val MAX_MODEL_SUPER = 4
        const val MAX_VISITED_OBJECTS = 3000
        const val MAX_TEXT_LENGTH = 16
        const val MAX_VALUE_LENGTH = 120
        const val BRIEF_TREE_NODES = 40
        const val MODEL_ANCESTORS = 10
        const val MODEL_FIELDS = 8
        const val MODEL_VALUE_LENGTH = 40

        /** `SeedlingCard` 上的关键 getter（部分带 `$seedling_...` 后缀，按前缀匹配）。 */
        val CARD_GETTERS =
            listOf("getClientName", "getServiceId", "getWidgetCode", "getHost", "getPageId")
    }
}
