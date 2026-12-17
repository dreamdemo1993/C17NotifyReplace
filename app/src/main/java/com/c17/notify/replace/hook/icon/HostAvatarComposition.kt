package com.c17.notify.replace.hook.icon

import android.content.Context
import android.graphics.drawable.Drawable
import com.c17.notify.replace.hook.reflect.Reflection
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Enumeration

/**
 * Access to the composition ColorOS draws for "显示个人头像": the contact photo with the app icon as
 * a corner badge, built by `LayerDrawableWithAppIconKt.createBackgroundWithAppIcon`.
 *
 * The module deliberately does **not** redraw this picture. Two attempts at painting it locally —
 * a round-rect clip, then a sampled squircle — both looked wrong next to the stock result: the
 * mask is baked by the host together with the badge, so any copy of it changes the avatar outline
 * *and* shaves the badge (reports: 「头像形状切割的很奇怪」, then 「连带角标都被裁剪了 恢复原生通知
 * 的形状」). The only supported way to influence this picture is to swap the **badge** argument in
 * the host's own call, which leaves every pixel of geometry to the host.
 *
 * ColorOS 17.99 renamed or moved the helper: the hard-coded `...row.wrapper.LayerDrawableWithAppIconKt`
 * no longer resolves, and every `compose()` call failed with ClassNotFound (2026-12-17 11:51:20
 * `reason="找不到 com.oplus.systemui.notification.row.wrapper.LayerDrawableWithAppIconKt#createBackgroundWithAppIcon"`).
 * The composer is therefore located by walking the loaded dex names — the same technique
 * `SystemUiMembers.findClassBySimpleName` uses — and every candidate is matched by method shape
 * instead of a fixed class name. Resolution (including a miss) is cached per class loader, and
 * [probe] reports what this build actually exposes so a release log can tell "renamed again" apart
 * from "this build has no composer".
 */
internal object HostAvatarComposition {
    private const val HELPER_CLASS =
        "com.oplus.systemui.notification.row.wrapper.LayerDrawableWithAppIconKt"
    private const val HELPER_METHOD = "createBackgroundWithAppIcon"

    /**
     * Simple-name fragments the composer class has carried across ColorOS builds. A dex entry is a
     * candidate when its simple name contains any of them (case-insensitive); the method shape then
     * decides whether it really is the composer.
     */
    private val CLASS_NAME_HINTS = listOf(
        "WithAppIcon",
        "IconWithBadge",
        "BadgeWith",
        "DrawableWithBadge",
        "IconBadge",
        "BadgeDrawable",
        "AvatarBadge",
        "AvatarWith",
    )

    /** Upper bound on candidate classes returned from the dex walk, so a wide hint never stalls. */
    private const val MAX_CANDIDATES = 48
    private const val MAX_REPORTED_CANDIDATES = 12

    @Volatile
    private var cached: Cached? = null

    private class Cached(val loader: ClassLoader, val resolution: Resolution)

    /**
     * What resolution found. [detail] is a short human-readable line for the log, [candidates] the
     * dex class names the hints matched (so a renamed build shows what it *does* have).
     */
    internal class Resolution(
        val method: Method?,
        val detail: String,
        val candidates: List<String>,
    ) {
        val resolvedName: String?
            get() = method?.let { "${it.declaringClass.name}#${it.name}" }
    }

    /**
     * The host's own composer.
     *
     * `createBackgroundWithAppIcon(Context, origin: Drawable, badge: Drawable, pkg: String,
     * contentSizePx: Integer): Drawable`. Null when this ColorOS build does not expose it, in which
     * case callers leave the host completely alone.
     */
    fun method(context: Context): Method? = resolve(context).method

    /** What this build exposes, for the install-time probe log. */
    fun probe(context: Context): Resolution = resolve(context)

    /**
     * Draws the composition with the host's own helper — mask, corner badge and all.
     *
     * Needed when ColorOS decides *not* to compose a picture for a row that does carry a sender
     * photo: it only builds "avatar + badge" for senders it recognises as people, so a personal
     * WeChat message can sit on the bare green glyph indefinitely (report: 「这是个人微信啊 我肯定
     * 要头像啊」). Calling the host's function keeps every pixel of geometry with the host; the
     * module only chooses the **arguments** — the sender photo and the themed app icon for the
     * badge.
     *
     * Returns an [Attempt] that is either the picture or the reason there is none. There is
     * deliberately no local fallback: both earlier attempts at painting this picture ourselves
     * produced the wrong silhouette (「头像形状切割的很奇怪」, then 「连带角标都被裁剪了 恢复原生
     * 通知的形状」), and a caller that gets no picture keeps whatever the host put in the slot
     * instead of inventing a shape.
     */
    fun compose(
        context: Context,
        avatar: Drawable,
        badge: Drawable,
        packageName: String,
        contentSizePx: Int,
    ): Attempt {
        val resolution = resolve(context)
        val method = resolution.method
            ?: return Attempt(
                null,
                "找不到宿主合成器（$HELPER_CLASS#$HELPER_METHOD 及改名候选）：${resolution.detail}",
            )
        return try {
            val result = method.invoke(null, context, avatar, badge, packageName, contentSizePx)
            if (result is Drawable) {
                Attempt(result, null)
            } else {
                Attempt(null, "合成函数返回 ${result?.javaClass?.name ?: "null"}")
            }
        } catch (throwable: Throwable) {
            val cause = (throwable as? java.lang.reflect.InvocationTargetException)?.targetException
                ?: throwable
            Attempt(null, "合成函数抛异常 ${cause.javaClass.simpleName}: ${cause.message}")
        }
    }

    /**
     * What the host answered: a picture, or the reason it could not produce one.
     *
     * The caller can only act on "no picture", but the log has to tell a missing helper (renamed by
     * ColorOS, or absent on this build) apart from a helper that exists and throws — those need
     * different fixes.
     */
    internal class Attempt(val drawable: Drawable?, val failure: String?)

    private fun resolve(context: Context): Resolution {
        val loader = context.classLoader
        cached?.takeIf { it.loader === loader }?.let { return it.resolution }
        synchronized(this) {
            cached?.takeIf { it.loader === loader }?.let { return it.resolution }
            val resolution = compute(context, loader)
            cached = Cached(loader, resolution)
            return resolution
        }
    }

    private fun compute(context: Context, loader: ClassLoader): Resolution {
        // 1. The name every pre-17.99 build used. Cheap, and keeps the common case a single lookup.
        loadOptional(loader, HELPER_CLASS)?.let { clazz ->
            matchMethod(clazz, context)?.let { method ->
                return Resolution(method, "命中固定类名", emptyList())
            }
        }
        // 2. The vendor moved or renamed the helper: enumerate the loaded dex names and try every
        //    class whose simple name still carries one of the composer hints.
        val names = scanDexClassNames(loader) { name ->
            val simple = name.substringAfterLast('.')
            CLASS_NAME_HINTS.any { simple.contains(it, ignoreCase = true) }
        }
        for (name in names) {
            val clazz = loadOptional(loader, name) ?: continue
            val method = matchMethod(clazz, context) ?: continue
            return Resolution(
                method = method,
                detail = "按 dex 扫描命中 ${clazz.name}#${method.name}",
                candidates = names.take(MAX_REPORTED_CANDIDATES),
            )
        }
        val detail = if (names.isEmpty()) {
            "dex 里没有类名含 ${CLASS_NAME_HINTS.joinToString("/")} 的类"
        } else {
            "dex 候选类都没有 $HELPER_METHOD(Context,Drawable,Drawable,String,int)：" +
                names.take(MAX_REPORTED_CANDIDATES).joinToString(",") { it.substringAfterLast('.') }
        }
        return Resolution(null, detail, names.take(MAX_REPORTED_CANDIDATES))
    }

    private fun loadOptional(loader: ClassLoader, name: String): Class<*>? = try {
        Class.forName(name, false, loader)
    } catch (_: Throwable) {
        null
    }

    /**
     * Matches `createBackgroundWithAppIcon` by exact name first, then by argument *shape*: the
     * function is the only static one on that class taking (Context, Drawable, Drawable, String,
     * int) and returning a Drawable.
     *
     * `contentSizePx` is an `Integer` in the Kotlin signature but the JVM sees whichever the host
     * compiler chose, so both the boxed and the primitive form have to be tried.
     */
    private fun matchMethod(clazz: Class<*>, context: Context): Method? {
        val sizeTypes = listOfNotNull(Integer::class.java, Int::class.javaPrimitiveType)
        val exact = sizeTypes.firstNotNullOfOrNull { sizeType ->
            runCatching {
                clazz.getDeclaredMethod(
                    HELPER_METHOD,
                    Context::class.java,
                    Drawable::class.java,
                    Drawable::class.java,
                    String::class.java,
                    sizeType,
                )
            }.getOrNull()
        }
        val resolved = exact ?: clazz.declaredMethods.firstOrNull { method ->
            val types = method.parameterTypes
            Modifier.isStatic(method.modifiers) &&
                Drawable::class.java.isAssignableFrom(method.returnType) &&
                types.size == 5 &&
                types[0].isAssignableFrom(context.javaClass) &&
                types[1].isAssignableFrom(Drawable::class.java) &&
                types[2].isAssignableFrom(Drawable::class.java) &&
                types[3].isAssignableFrom(String::class.java) &&
                (types[4] == Int::class.javaPrimitiveType ||
                    types[4] == Integer::class.java ||
                    types[4] == Number::class.java)
        }
        return resolved?.apply { isAccessible = true }
    }

    /**
     * Enumerates the dex class names behind [loader] and returns those [matches] accepts.
     *
     * Every type involved is framework internals, so the walk goes through reflection — no compile
     * time dependency on the hidden `dalvik.system` classes. The caller caches the result, so this
     * runs at most once per class loader.
     */
    private fun scanDexClassNames(loader: ClassLoader, matches: (String) -> Boolean): List<String> {
        val found = LinkedHashSet<String>()
        var current: ClassLoader? = loader
        while (current != null && found.size < MAX_CANDIDATES) {
            val walking = current
            try {
                val pathList = Reflection.findField(walking.javaClass, "pathList")?.get(walking)
                val elements = pathList?.let {
                    Reflection.findField(it.javaClass, "dexElements")?.get(it) as? Array<*>
                }
                elements?.forEach { element ->
                    if (element == null || found.size >= MAX_CANDIDATES) return@forEach
                    val dexFile = Reflection.findField(element.javaClass, "dexFile")
                        ?.get(element) ?: return@forEach
                    val entries = Reflection.findAnyMethod(dexFile.javaClass, "entries")
                        ?.invoke(dexFile) as? Enumeration<*> ?: return@forEach
                    while (entries.hasMoreElements() && found.size < MAX_CANDIDATES) {
                        val name = entries.nextElement() as? String ?: continue
                        if (matches(name)) found += name
                    }
                }
            } catch (_: Throwable) {
                // A loader without dex internals (boot class loader, plugin loaders): keep walking
                // the parent chain instead of aborting the scan.
            }
            current = walking.parent
        }
        return found.toList()
    }
}
