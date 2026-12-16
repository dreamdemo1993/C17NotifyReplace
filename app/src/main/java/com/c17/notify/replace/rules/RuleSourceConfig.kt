package com.c17.notify.replace.rules

import android.content.Context
import com.c17.notify.replace.core.ModuleInfo
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLongArray

/**
 * Download sources for the ANIP rule catalog.
 *
 * Mirrors the source list of `fankes/ColorOSNotifyIcon`: the catalog lives in a GitHub repository,
 * and every request may be routed through one of two public GitHub proxies. `raw.githubusercontent.com`
 * is not reachable on a lot of networks, which is what the proxies are for — the proxy is simply
 * prefixed onto the full source URL (`https://cdn.gh-proxy.org/https://raw.githubusercontent.com/...`),
 * exactly like the upstream `RemoteSource.UrlResolver` does it.
 */
enum class RuleSourceType(
    val storageValue: String,
    val proxyPrefix: String?,
) {
    GhProxy1("gh_proxy_1", "https://cdn.gh-proxy.org"),
    GhProxy2("gh_proxy_2", "https://ghfast.top"),
    GitHubDirect("github_direct", null),
    Custom("custom", null),
    ;

    companion object {
        fun fromStorage(value: String?): RuleSourceType =
            entries.firstOrNull { it.storageValue == value } ?: GhProxy1
    }
}

/**
 * Where "更新规则" pulls from: the repository slug plus the route used to reach it.
 *
 * [repository] is an `owner/repository` slug so a fork or a mirror can be used as well; the branch is
 * always the upstream `main`, because every ANIP fork keeps that layout.
 */
data class RuleSourceConfig(
    val type: RuleSourceType = RuleSourceType.GhProxy1,
    val repository: String = ModuleInfo.ANIP_REPO,
    val customBaseUrl: String = "",
) {
    val branch: String get() = ModuleInfo.ANIP_BRANCH

    val isValidRepository: Boolean get() = REPOSITORY_PATTERN.matches(repository)

    /** Raw base URL of the repository branch, before any proxy is applied. */
    fun rawBaseUrl(): String = "https://raw.githubusercontent.com/$repository/$branch"

    /** Source URL of [path] inside the repository, before any proxy is applied. */
    fun rawUrl(path: String): String = "${rawBaseUrl()}/$path"

    /** jsDelivr mirrors the branch and needs no proxy, so it doubles as the last resort. */
    fun jsDelivrUrl(path: String): String = "https://cdn.jsdelivr.net/gh/$repository@$branch/$path"

    fun resolve(type: RuleSourceType, path: String): String {
        if (type == RuleSourceType.Custom) {
            val base = normalizeCustomBaseUrl(customBaseUrl)
            if (base != null) return "$base/$path"
        }
        val url = rawUrl(path)
        return type.proxyPrefix?.let { "$it/$url" } ?: url
    }

    /** User-facing name of one route, also written into the diagnostics log. */
    fun labelOf(type: RuleSourceType): String = when (type) {
        RuleSourceType.GhProxy1 -> "加速节点 1"
        RuleSourceType.GhProxy2 -> "加速节点 2"
        RuleSourceType.GitHubDirect -> "GitHub 直连"
        RuleSourceType.Custom -> "自定义线路"
    }

    companion object {
        private val REPOSITORY_PATTERN = Regex("^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$")
        private val GITHUB_REPO_PATTERN =
            Regex("^https?://github\\.com/([A-Za-z0-9._-]+)/([A-Za-z0-9._-]+)/?$")
        const val JSDELIVR_LABEL = "jsDelivr"

        fun normalizeRepository(raw: String): String? {
            val trimmed = raw.trim().removePrefix("https://github.com/").removeSuffix("/")
            return trimmed.takeIf { REPOSITORY_PATTERN.matches(it) }
        }

        /**
         * Accepts the various ways a user may paste a mirror/proxy route:
         * - a proxied raw base such as `https://proxy/https://raw.githubusercontent.com/o/r/main`
         * - a plain base such as `https://mirror.example/o/r/main`
         * - a full manifest URL; the `/icons/...` suffix is stripped back to the base
         * - a GitHub repository page, rewritten to its raw branch base
         */
        fun normalizeCustomBaseUrl(raw: String?): String? {
            var trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            if (!trimmed.startsWith("https://", ignoreCase = true) &&
                !trimmed.startsWith("http://", ignoreCase = true)
            ) {
                return null
            }
            val githubMatch = GITHUB_REPO_PATTERN.matchEntire(trimmed)
            if (githubMatch != null) {
                trimmed = "https://raw.githubusercontent.com/" +
                    "${githubMatch.groupValues[1]}/${githubMatch.groupValues[2]}/${ModuleInfo.ANIP_BRANCH}"
            }
            val marker = trimmed.indexOf("/icons/")
            if (marker >= 0) trimmed = trimmed.substring(0, marker)
            trimmed = trimmed.trimEnd('/')
            return try {
                val uri = java.net.URI(trimmed)
                trimmed.takeIf { !uri.host.isNullOrBlank() }
            } catch (_: Exception) {
                null
            }
        }
    }
}

/** HTTP failure from one download route; 404/410 means the resource itself is missing. */
internal class RuleHttpException(
    val code: Int,
    val url: String,
) : Exception("HTTP $code for $url")

/**
 * Attempt order for a single catalog resource.
 *
 * The configured route is tried first, then the remaining routes in a fixed order, and jsDelivr last.
 * Once one route succeeds it becomes the head of the list for every later request in the same sync.
 * A route that keeps failing at the transport level is put on cooldown so hundreds of icon requests
 * do not each wait out the same dead proxy timeout; resource 404s never penalize a route.
 */
internal class RuleSourcePlan(private val config: RuleSourceConfig) {

    private data class Route(val label: String, val build: (String) -> String)

    private val routes: List<Route> = buildList {
        val configured = config.type
        if (configured == RuleSourceType.Custom) {
            RuleSourceConfig.normalizeCustomBaseUrl(config.customBaseUrl)?.let { base ->
                add(Route(config.labelOf(RuleSourceType.Custom)) { path -> "$base/$path" })
            }
        } else {
            add(Route(config.labelOf(configured)) { path -> config.resolve(configured, path) })
        }
        RuleSourceType.entries
            .filter { it != RuleSourceType.Custom && it != configured }
            .forEach { type -> add(Route(config.labelOf(type)) { path -> config.resolve(type, path) }) }
        add(Route(RuleSourceConfig.JSDELIVR_LABEL) { path -> config.jsDelivrUrl(path) })
    }

    private val routeFailures = AtomicIntegerArray(routes.size)
    private val routeCooldownUntil = AtomicLongArray(routes.size)

    @Volatile
    var preferredRoute: Int = 0
        private set

    /** Route that produced the last successful download, for the diagnostics log. */
    val winningLabel: String get() = routes[preferredRoute.coerceIn(0, routes.lastIndex)].label

    val repository: String get() = config.repository

    fun <T> fetch(path: String, reader: (String) -> T): T {
        val now = System.currentTimeMillis()
        val head = preferredRoute.coerceIn(0, routes.lastIndex)
        val order = listOf(head) + routes.indices.filter { it != head }
        // Routes on cooldown are still tried, just after the healthy ones, so a burst of timeouts
        // can never shrink the catalog when at least one route still answers.
        val attempts = order.sortedBy { routeCooldownUntil.get(it) > now }
        var firstFailure: Exception? = null
        for (index in attempts) {
            try {
                val value = reader(routes[index].build(path))
                routeFailures.set(index, 0)
                routeCooldownUntil.set(index, 0L)
                preferredRoute = index
                return value
            } catch (exception: Exception) {
                if (isRouteFailure(exception)) {
                    val failures = routeFailures.incrementAndGet(index)
                    if (failures >= ROUTE_FAILURE_THRESHOLD) {
                        routeCooldownUntil.set(index, System.currentTimeMillis() + ROUTE_COOLDOWN_MS)
                    }
                }
                val previous = firstFailure
                if (previous == null) {
                    firstFailure = exception
                } else {
                    previous.addSuppressed(exception)
                }
            }
        }
        throw firstFailure ?: IllegalStateException("No route available for $path")
    }

    private fun isRouteFailure(exception: Exception): Boolean =
        (exception as? RuleHttpException)?.code !in setOf(404, 410)
}

private const val SOURCE_PREFS = "coloros_notify_enhance_rule_source_prefs"
private const val KEY_SOURCE_TYPE = "rule_source_type"
private const val KEY_REPOSITORY = "rule_source_repository"
private const val KEY_CUSTOM_BASE_URL = "rule_source_custom_base_url"
private const val ROUTE_FAILURE_THRESHOLD = 2
private const val ROUTE_COOLDOWN_MS = 20_000L

fun readRuleSourceConfig(context: Context): RuleSourceConfig {
    val prefs = context.getSharedPreferences(SOURCE_PREFS, Context.MODE_PRIVATE)
    val repository = prefs.getString(KEY_REPOSITORY, null)
        ?.takeIf { RuleSourceConfig(repository = it).isValidRepository }
        ?: ModuleInfo.ANIP_REPO
    val customBaseUrl = RuleSourceConfig.normalizeCustomBaseUrl(
        prefs.getString(KEY_CUSTOM_BASE_URL, null)
    ).orEmpty()
    return RuleSourceConfig(
        type = RuleSourceType.fromStorage(prefs.getString(KEY_SOURCE_TYPE, null)),
        repository = repository,
        customBaseUrl = customBaseUrl,
    )
}

fun writeRuleSourceConfig(context: Context, config: RuleSourceConfig) {
    context.getSharedPreferences(SOURCE_PREFS, Context.MODE_PRIVATE)
        .edit()
        .putString(KEY_SOURCE_TYPE, config.type.storageValue)
        .putString(KEY_REPOSITORY, config.repository)
        .putString(KEY_CUSTOM_BASE_URL, config.customBaseUrl)
        .apply()
}
