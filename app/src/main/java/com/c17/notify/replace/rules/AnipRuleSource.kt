package com.c17.notify.replace.rules

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal object AnipRuleSource {

    /**
     * The three catalogs of the ANIP repository. [manifestSegment] is the index file, [resSegment]
     * the directory holding one PNG per package.
     */
    private enum class CatalogKind(
        val manifestSegment: String,
        val resSegment: String,
    ) {
        App("icons/app/manifest.json", "icons/app/res"),
        Game("icons/game/manifest.json", "icons/game/res"),
        ColorOs("icons/system/coloros/manifest.json", "icons/system/coloros/res"),
    }

    /** Result of one catalog sync: the serialized payload plus rules dropped for missing icons. */
    data class SyncOutput(
        val json: String,
        val skipped: Int,
    )

    fun sync(
        httpClient: OkHttpClient,
        plan: RuleSourcePlan,
        onProgress: (RuleRepository.SyncProgress) -> Unit = {},
    ): SyncOutput {
        val manifestTotal = 3
        onProgress(RuleRepository.SyncProgress(RuleRepository.SyncPhase.Manifests, 0, manifestTotal))
        val colorOsManifest = downloadManifest(
            httpClient = httpClient,
            plan = plan,
            path = CatalogKind.ColorOs.manifestSegment,
            source = "ColorOS",
        )
        onProgress(RuleRepository.SyncProgress(RuleRepository.SyncPhase.Manifests, 1, manifestTotal))
        val gameManifest = downloadManifest(
            httpClient = httpClient,
            plan = plan,
            path = CatalogKind.Game.manifestSegment,
            source = "games",
        )
        onProgress(RuleRepository.SyncProgress(RuleRepository.SyncPhase.Manifests, 2, manifestTotal))
        val appManifest = downloadManifest(
            httpClient = httpClient,
            plan = plan,
            path = CatalogKind.App.manifestSegment,
            source = "applications",
        )
        onProgress(RuleRepository.SyncProgress(RuleRepository.SyncPhase.Manifests, 3, manifestTotal))
        val entries = mergeManifests(colorOsManifest, gameManifest, appManifest)
        val inputs = downloadRuleInputs(httpClient, plan, entries, onProgress)
        check(inputs.isNotEmpty()) { "No rule entries could be downloaded from ANIP" }
        return SyncOutput(
            json = inputsToJson(inputs),
            skipped = (entries.size - inputs.size).coerceAtLeast(0),
        )
    }

    private fun downloadManifest(
        httpClient: OkHttpClient,
        plan: RuleSourcePlan,
        path: String,
        source: String,
    ): JSONObject = try {
        plan.fetch(path) { url ->
            val manifest = JSONObject(downloadText(httpClient, url, RulePayloadIO.MAX_PAYLOAD_BYTES))
            check(manifest.length() > 0) { "Empty manifest for $source at $url" }
            manifest
        }
    } catch (exception: Exception) {
        throw RuleRepository.SyncFailure.Download(source, exception)
    }

    private fun mergeManifests(
        colorOsManifest: JSONObject,
        gameManifest: JSONObject,
        appManifest: JSONObject,
    ): Map<String, CatalogEntry> {
        val merged = linkedMapOf<String, CatalogEntry>()
        fun putAll(manifest: JSONObject, kind: CatalogKind) {
            manifest.keys().forEach { packageName ->
                merged[packageName] = CatalogEntry(
                    packageName = packageName,
                    kind = kind,
                    raw = manifest.getJSONObject(packageName),
                )
            }
        }
        // Later sources override earlier ones for the same package.
        putAll(colorOsManifest, CatalogKind.ColorOs)
        putAll(gameManifest, CatalogKind.Game)
        putAll(appManifest, CatalogKind.App)
        return merged
    }

    private fun downloadRuleInputs(
        httpClient: OkHttpClient,
        plan: RuleSourcePlan,
        entries: Map<String, CatalogEntry>,
        onProgress: (RuleRepository.SyncProgress) -> Unit,
    ): List<RuleInput> {
        val total = entries.size
        onProgress(RuleRepository.SyncProgress(RuleRepository.SyncPhase.Icons, 0, total))
        val completed = AtomicInteger(0)
        val executor = Executors.newFixedThreadPool(DOWNLOAD_PARALLELISM)
        try {
            val futures = ArrayList<Future<RuleInput?>>(entries.size)
            entries.values.forEach { entry ->
                futures += executor.submit<RuleInput?> {
                    try {
                        buildRuleInput(httpClient, plan, entries, entry)
                    } finally {
                        val done = completed.incrementAndGet()
                        onProgress(RuleRepository.SyncProgress(RuleRepository.SyncPhase.Icons, done, total))
                    }
                }
            }
            return futures.mapNotNull { future ->
                try {
                    future.get(ICON_DOWNLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                } catch (_: Exception) {
                    future.cancel(true)
                    null
                }
            }
        } finally {
            executor.shutdown()
        }
    }

    private fun buildRuleInput(
        httpClient: OkHttpClient,
        plan: RuleSourcePlan,
        entries: Map<String, CatalogEntry>,
        entry: CatalogEntry,
    ): RuleInput? {
        val iconPackage = resolveIconPackage(entries, entry.packageName) ?: return null
        val iconKind = entries[iconPackage]?.kind ?: entry.kind
        val iconBytes = downloadIconBytes(httpClient, plan, iconKind, iconPackage) ?: return null
        val sourceEntry = entries[iconPackage]?.raw ?: entry.raw
        val label = readLabel(entry.raw).ifBlank { readLabel(sourceEntry) }.ifBlank { entry.packageName }
        val color = readColor(entry.raw).ifBlank { readColor(sourceEntry) }
        val contributors = entry.raw.optString("contributors")
            .ifBlank { sourceEntry.optString("contributors") }
        return RuleInput(
            appName = label,
            packageName = entry.packageName,
            iconBase64 = Base64.getEncoder().encodeToString(iconBytes),
            iconColor = normalizeColor(color),
            contributorName = contributors,
            enabledByDefault = true,
            enabledAllByDefault = entry.raw.optBoolean("overlay", sourceEntry.optBoolean("overlay", false)),
        )
    }

    private fun resolveIconPackage(
        entries: Map<String, CatalogEntry>,
        packageName: String,
    ): String? {
        val visited = linkedSetOf<String>()
        var current = packageName
        while (visited.add(current)) {
            val entry = entries[current] ?: return null
            val target = entry.raw.optString("target").trim()
            if (target.isEmpty()) return current
            if (!RuleCatalogParser.isValidPackageName(target)) return null
            current = target
        }
        return null
    }

    private fun downloadIconBytes(
        httpClient: OkHttpClient,
        plan: RuleSourcePlan,
        kind: CatalogKind,
        packageName: String,
    ): ByteArray? = try {
        plan.fetch("${kind.resSegment}/$packageName.png") { url ->
            val bytes = downloadBytes(httpClient, url, MAX_ICON_BYTES)
            // Some proxies answer blocked requests with a 200 HTML page; treat that as a bad route
            // instead of storing the page as a PNG payload.
            check(looksLikeImage(bytes)) { "Response is not an image for $url" }
            bytes
        }
    } catch (_: Exception) {
        // One missing icon must not fail the whole catalog; the app simply keeps its own artwork.
        null
    }

    private fun looksLikeImage(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        val png = bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        val jpeg = bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()
        val webp = bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        return png || jpeg || webp
    }

    private fun downloadText(
        httpClient: OkHttpClient,
        url: String,
        maxBytes: Int,
    ): String {
        val bytes = downloadBytes(httpClient, url, maxBytes)
        return bytes.toString(Charsets.UTF_8).trim()
    }

    private fun downloadBytes(
        httpClient: OkHttpClient,
        url: String,
        maxBytes: Int,
    ): ByteArray {
        val request = Request.Builder().url(url).get().build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw RuleHttpException(response.code, url)
            val contentLength = response.body.contentLength()
            require(contentLength < 0L || contentLength <= maxBytes) {
                "Response exceeds $maxBytes bytes for $url"
            }
            return response.body.byteStream().use { input ->
                RulePayloadIO.readBytes(input, maxBytes)
            }
        }
    }

    private fun readLabel(raw: JSONObject): String {
        when (val label = raw.opt("label")) {
            is String -> return label.trim()
            is JSONObject -> {
                label.optString("zh-CN").trim().takeIf(String::isNotEmpty)?.let { return it }
                label.optString("en").trim().takeIf(String::isNotEmpty)?.let { return it }
                val iterator = label.keys()
                while (iterator.hasNext()) {
                    val value = label.optString(iterator.next()).trim()
                    if (value.isNotEmpty()) return value
                }
            }
        }
        return ""
    }

    private fun readColor(raw: JSONObject): String = raw.optString("color").trim()

    private fun normalizeColor(raw: String): String {
        if (raw.isBlank()) return ""
        return if (raw.startsWith('#')) raw else "#$raw"
    }

    private fun inputsToJson(inputs: List<RuleInput>): String {
        val array = JSONArray()
        inputs.sortedBy { it.packageName }.forEach { input ->
            array.put(
                JSONObject()
                    .put("appName", input.appName)
                    .put("packageName", input.packageName)
                    .put("iconBitmap", input.iconBase64)
                    .put("iconColor", input.iconColor)
                    .put("contributorName", input.contributorName)
                    .put("isEnabled", input.enabledByDefault)
                    .put("isEnabledAll", input.enabledAllByDefault),
            )
        }
        return array.toString()
    }

    private data class CatalogEntry(
        val packageName: String,
        val kind: CatalogKind,
        val raw: JSONObject,
    )

    private const val DOWNLOAD_PARALLELISM = 8
    private const val ICON_DOWNLOAD_TIMEOUT_SECONDS = 30L
    private const val MAX_ICON_BYTES = 256 * 1024
}
