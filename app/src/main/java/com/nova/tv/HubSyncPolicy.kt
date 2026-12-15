package com.nova.tv

import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.pow

internal enum class SyncTrigger(val value: String) {
    AUTO_PROGRESS("auto_progress"), AUTO_FAVORITE("auto_favorite"), RETRY("retry"),
    FULL_PUSH("full_push"), LAUNCH_PULL("launch_pull"), MANUAL_PULL("manual_pull")
}

internal class HubSyncActions(
    private val push: suspend (SyncTrigger) -> SyncStatus,
    private val pull: suspend (SyncTrigger) -> SyncStatus,
    private val pushAll: suspend (SyncTrigger) -> SyncStatus
) {
    suspend fun pushOutbox(trigger: SyncTrigger): SyncStatus = push(trigger)
    suspend fun pullAndApply(trigger: SyncTrigger): SyncStatus = pull(trigger)
    suspend fun pushThenPull(): SyncStatus {
        val pushed = pushAll(SyncTrigger.FULL_PUSH)
        if (pushed.label !in setOf("推送完成", "推送部分完成")) return pushed
        val pulled = pullAndApply(SyncTrigger.MANUAL_PULL)
        if (pushed.label == "推送部分完成" && pulled.label == "已拉取") {
            return SyncStatus("同步部分完成", "云端数据已更新；部分更改暂未同步。")
        }
        return pulled
    }
}

internal suspend fun refreshCloudComponents(
    applySettings: suspend () -> Unit,
    refreshOrbit: () -> Unit,
    verifyBinding: () -> Unit
): List<String> {
    val settingsError = try {
        applySettings()
        null
    } catch (failure: HubApiException) {
        if (failure.failure == HubFailure.DeviceRevoked) throw failure
        "云端设置更新失败"
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) { "云端设置更新失败" }
    verifyBinding()
    val orbitError = try {
        refreshOrbit()
        null
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) { "Orbit 插件更新失败" }
    verifyBinding()
    return listOfNotNull(settingsError, orbitError)
}

internal fun fullPushCompletion(sent: Int, ignored: Int, failed: Int, skipped: Int): SyncStatus =
    if (skipped > 0) SyncStatus("推送部分完成", "成功 $sent 条；被忽略 $ignored 条；失败 $failed 条；跳过 $skipped 条观看记录（来源、剧集身份或待同步记录冲突），本地记录已保留")
    else SyncStatus("推送完成", "成功 $sent 条；被忽略 $ignored 条；失败 $failed 条")

internal data class PendingSinglePush(val envelope: SyncEnvelope, val trigger: SyncTrigger, val bindingInstance: String = "")

internal class PendingSinglePushes {
    private val pending = LinkedHashMap<Triple<String, String, String>, PendingSinglePush>()

    @Synchronized
    fun put(envelope: SyncEnvelope, trigger: SyncTrigger, bindingInstance: String = "") {
        pending[Triple(bindingInstance, envelope.entity, envelope.key)] = PendingSinglePush(envelope, trigger, bindingInstance)
    }

    @Synchronized
    fun isEmpty(): Boolean = pending.isEmpty()

    @Synchronized
    fun drain(): List<PendingSinglePush> = pending.values.toList().also { pending.clear() }
}

internal fun decodeOutboxPayload(raw: String?): Map<String, Any?>? = raw?.let { org.json.JSONObject(it).toMap() }

internal fun progressIntervalMillis(seconds: Int?): Long =
    (seconds?.takeIf { it in setOf(5, 10, 15, 30, 60) } ?: 10) * 1_000L

internal fun progressChanged(lastUploaded: Long?, current: Long): Boolean = lastUploaded == null || lastUploaded != current

internal fun progressPushAllowed(now: Long, lastAttemptAt: Long, intervalMillis: Long, nextAllowedAt: Long): Boolean =
    now - lastAttemptAt >= intervalMillis && now >= nextAllowedAt

internal fun canRemoveOutboxItem(sentUpdatedAt: Long, currentUpdatedAt: Long?): Boolean =
    currentUpdatedAt != null && sentUpdatedAt == currentUpdatedAt

internal fun favoriteDebounceKey(entity: String, key: String): String = "$entity:$key"

internal fun boundedSyncBatch(items: List<SyncEnvelope>, maxBytes: Int = 1_048_576): List<SyncEnvelope> {
    val result = mutableListOf<SyncEnvelope>()
    for (item in items.take(500)) {
        val candidate = result + item
        val bytes = org.json.JSONObject().put("items", org.json.JSONArray().apply { candidate.forEach { put(it.toJson()) } })
            .toString().toByteArray(Charsets.UTF_8).size
        if (bytes > maxBytes) break
        result += item
    }
    return result
}

internal data class SyncEnvelope(
    val entity: String,
    val key: String,
    val updatedAt: Long,
    val deleted: Boolean,
    val payload: Map<String, Any?>?,
    val deviceId: String = "",
    val generation: Long? = null,
    val baselineAt: Long? = null
)

internal data class QuarantinedSyncRecord(
    val id: Long, val entity: String, val key: String, val updatedAt: Long,
    val deleted: Boolean, val payloadJson: String?, val generation: Long?,
    val baselineAt: Long?, val previousBinding: String
)

/** A user may choose an account, but cannot make an ambiguous object identity valid. */
internal fun quarantineRestoreError(record: QuarantinedSyncRecord): String? {
    if (record.entity !in setOf("site", "favorite", "history", "progress")) return "此记录类型不支持恢复"
    if (record.deleted) return "删除记录没有足够的对象身份信息；请核对目标后在对应页面重新执行删除"
    if (record.key.isBlank() || record.key.toByteArray(Charsets.UTF_8).size > 1024 || record.updatedAt < 0) return "记录键或时间无效"
    val raw = record.payloadJson ?: return "记录缺少内容，无法确认身份"
    if (raw.toByteArray(Charsets.UTF_8).size > 16384) return "记录内容超过常用 Hub 限制，请在对应页面重新操作"
    val payload = runCatching { org.json.JSONObject(raw).toMap() }.getOrNull() ?: return "记录内容格式无效"
    if (record.entity in setOf("favorite", "history", "progress")) {
        val video = payload["video"] as? Map<*, *>
        if (listOf("id", "remoteId").any { (video?.get(it) as? String)?.startsWith("orbit:") == true })
            return "Orbit 记录不能恢复到默认同步历史"
    }
    val valid = when (record.entity) {
        "site" -> (payload["api"] as? String)?.let { runCatching { hubSourceKey(it) == record.key }.getOrDefault(false) } == true
        "favorite" -> {
            val source = payload["source_api"] as? String
            val video = payload["video"] as? Map<*, *>
            val remote = video?.get("remoteId") as? String
            source != null && !remote.isNullOrBlank() && !remote.startsWith("orbit:") &&
                runCatching { "${hubSourceKey(source)}:${syncEncode(remote)}" == record.key }.getOrDefault(false)
        }
        else -> hasTrustedWatchIdentity(SyncEnvelope(record.entity, record.key, record.updatedAt, false, payload))
    }
    return if (valid) null else "记录身份无法确认；请在对应页面重新操作"
}

/** Old unmarked watch envelopes may contain title-guessed episode indices.
 * Retain them for explicit resolution rather than sending or discarding them. */
internal fun hasTrustedWatchIdentity(item: SyncEnvelope): Boolean {
    if (item.entity !in setOf("history", "progress")) return true
    if (item.deleted) return isVerifiedHistoryDeletion(item)
    val payload = item.payload ?: return false
    if (payload["cineo_index_base"] != 0) return false
    val sourceApi = payload["source_api"] as? String ?: return false
    val video = payload["video"] as? Map<*, *> ?: return false
    val vod = (video["remoteId"] as? String)?.takeIf { it.isNotBlank() } ?: return false
    val line = (payload["line_name"] as? String)?.takeIf { it.isNotBlank() } ?: return false
    val index = (payload["episode_index"] as? Int)?.takeIf { it >= 0 } ?: return false
    val videoKey = runCatching { "${hubSourceKey(sourceApi)}:${syncEncode(vod)}" }.getOrNull() ?: return false
    return if (item.entity == "history") item.key == videoKey
        else item.key == watchProgressSyncKey(videoKey, line, PlaybackEpisode("", "", index))
}

internal fun isVerifiedHistoryDeletion(item: SyncEnvelope): Boolean {
    if (item.entity != "history" || !item.deleted) return false
    val payload = item.payload ?: return false
    if (payload["cineo_history_delete"] != 1) return false
    val api = payload["source_api"] as? String ?: return false
    val remote = (payload["remote_id"] as? String)?.takeIf { it.isNotBlank() && !it.startsWith("orbit:") } ?: return false
    return runCatching { item.key == "${hubSourceKey(api)}:${syncEncode(remote)}" && item.key.length <= 1024 }.getOrDefault(false)
}

// Preserve uncertain old entries and prevent a different key for the same
// film from bypassing a pending deletion or ambiguous history.
internal fun partitionWatchOutbox(items: List<SyncEnvelope>): Pair<List<SyncEnvelope>, List<SyncEnvelope>> {
    val uncertain = items.filter { !hasTrustedWatchIdentity(it) }
    fun filmKey(item: SyncEnvelope): String? {
        val parts = item.key.split(":")
        return if (parts.size in setOf(2, 4) && parts[0].isNotBlank() && parts[1].isNotBlank())
            "${parts[0]}:${parts[1]}" else null
    }
    val heldFilms = uncertain.mapNotNull(::filmKey).toSet()
    return items.partition { item ->
        hasTrustedWatchIdentity(item) && (item.entity !in setOf("history", "progress") ||
            filmKey(item) !in heldFilms)
    }
}

internal class WatchSnapshotBuffer {
    private val pages = mutableListOf<List<SyncEnvelope>>()
    private var completed = false
    fun addPage(items: List<SyncEnvelope>, hasMore: Boolean) {
        check(!completed)
        pages.add(items)
        completed = !hasMore
    }
    fun completeSnapshot(): List<SyncEnvelope> {
        check(completed) { "snapshot incomplete" }
        return pages.flatten()
    }
}

internal fun watchFilmKey(key: String): String? {
    val parts = key.split(":")
    return if (parts.size in setOf(2, 4) && parts[0].isNotBlank() && parts[1].isNotBlank())
        "${parts[0]}:${parts[1]}" else null
}

internal fun mayRemoveSyncedWatch(
    filmKey: String, localUpdatedAt: Long, confirmedUpdatedAt: Long?,
    snapshotFilms: Set<String>, pending: List<SyncEnvelope>
): Boolean {
    if (confirmedUpdatedAt == null || localUpdatedAt != confirmedUpdatedAt || filmKey in snapshotFilms) return false
    val pendingWatch = pending.filter { it.entity == "history" || it.entity == "progress" }
    return pendingWatch.none { watchFilmKey(it.key) == null || watchFilmKey(it.key) == filmKey }
}

internal fun confirmedSyncCounts(data: JSONObject?, batch: List<SyncEnvelope>): Pair<Int, Int>? {
    val accepted = data?.optJSONArray("accepted") ?: return null
    val ignored = data.optJSONArray("ignored") ?: return null
    val expected = batch.map { it.entity to it.key }.toSet()
    val found = mutableSetOf<Pair<String, String>>()
    for (array in listOf(accepted, ignored)) {
        for (i in 0 until array.length()) {
            val row = array.optJSONObject(i) ?: return null
            val pair = row.optString("entity") to row.optString("key")
            if (pair !in expected || !found.add(pair)) return null
        }
    }
    return if (found == expected && expected.size == batch.size) accepted.length() to ignored.length() else null
}

internal sealed class HubFailure {
    data object ResyncRequired : HubFailure()
    data object DeviceRevoked : HubFailure()
    data class Api(val code: Int, val message: String, val retryAfterSeconds: Long? = null) : HubFailure()
    data class Transport(val message: String) : HubFailure()
}

internal data class HubEnvelopeResult(
    val successful: Boolean,
    val data: JSONObject?,
    val failure: HubFailure?
)

/** Keep failures actionable on the TV without exposing exception text, which can contain URLs. */
internal fun syncFailureMessage(failure: Exception): String = when (failure) {
    is java.net.UnknownHostException -> "无法解析 Hub 域名，请检查地址或网络"
    is java.net.ConnectException -> "无法连接 Hub 服务，请检查网络"
    is java.net.SocketTimeoutException -> "Hub 响应超时，请稍后重试"
    is javax.net.ssl.SSLException -> "Hub HTTPS 安全连接失败，请检查设备时间或证书"
    is java.io.IOException -> "Hub 网络请求失败，请稍后重试"
    is IllegalArgumentException -> when (failure.message) {
        "Hub 地址需以 http:// 或 https:// 开头" -> "Hub 地址需以 https:// 开头"
        "snapshot page did not advance its cursor", "records cursor did not advance",
        "snapshot cursor did not advance" -> "同步分页游标异常，请重试"
        // Never echo the message: it may contain values from the Hub.
        else -> "同步数据异常（IllegalArgumentException），请重试"
    }
    is IllegalStateException -> when (failure.message) {
        "绑定已变更" -> "绑定已变更，请重新尝试同步"
        "绑定已变更，忽略旧请求结果" -> "绑定已变更，已忽略旧请求结果"
        "绑定状态不一致，请重新绑定；旧数据已保留" -> failure.message!!
        "Hub 地址未设置" -> "请先设置 Hub 地址"
        else -> "同步状态异常，请重新尝试"
    }
    else -> "同步失败（${failure.javaClass.simpleName}）"
}

internal fun hubApiFailureMessage(failure: HubFailure.Api): String = when (failure.code) {
    40001 -> "PIN 无效或已过期"
    42901 -> "操作过于频繁，请 ${retryMinutes(failure.retryAfterSeconds ?: 60)} 分钟后重试"
    42902 -> "同步配额已满"
    401, 40100 -> "设备凭证无效，请重新绑定"
    40301 -> "设备已解绑，请重新绑定"
    else -> failure.message.takeIf(String::isNotBlank)?.take(180) ?: "同步请求失败"
}

internal fun createRebuildRequest(knownGeneration: Long, cursor: Long = 0L, limit: Int = 500): JSONObject {
    require(cursor >= 0L) { "cursor must be non-negative" }
    require(limit in 1..500) { "limit must be between 1 and 500" }
    return JSONObject().put("known_generation", knownGeneration).put("cursor", cursor).put("limit", limit)
}

internal fun isUploadableOutboxItem(item: SyncEnvelope, generation: Long, baselineAt: Long): Boolean =
    item.generation == generation && (item.baselineAt ?: Long.MIN_VALUE) >= baselineAt

internal fun nextPageCursor(currentCursor: Long, page: JSONObject): Long? {
    if (!page.optBoolean("has_more")) return null
    val next = page.optLong("next_seq", currentCursor)
    require(next > currentCursor) { "snapshot page did not advance its cursor" }
    return next
}

internal fun mergeOutbox(existing: List<SyncEnvelope>, incoming: SyncEnvelope): List<SyncEnvelope> {
    val merged = LinkedHashMap<Pair<String, String>, SyncEnvelope>()
    existing.forEach { merged[it.entity to it.key] = it }
    merged[incoming.entity to incoming.key] = incoming
    return merged.values.toList()
}

/** Positive means left wins. The order matches the published API decisions. */
internal fun compareSyncState(left: SyncEnvelope, right: SyncEnvelope): Int =
    compareValues(left.updatedAt, right.updatedAt).takeIf { it != 0 }
        ?: compareValues(left.deleted, right.deleted).takeIf { it != 0 }
        ?: left.deviceId.compareTo(right.deviceId)

internal fun retryDelayMillis(failureCount: Int, retryAfterSeconds: Long?, jitter: Double): Long {
    if (retryAfterSeconds != null) return retryAfterSeconds.coerceAtLeast(0) * 1_000L
    val exponent = (failureCount - 1).coerceAtLeast(0).coerceAtMost(20)
    val base = (2.0.pow(exponent) * 1_000.0).toLong().coerceAtMost(300_000L)
    return (base * (1.0 + jitter.coerceIn(-0.2, 0.2))).toLong().coerceAtMost(300_000L)
}

internal fun parseHubEnvelope(raw: String, httpStatus: Int): HubEnvelopeResult = try {
    val json = JSONObject(raw)
    val code = json.optInt("code", httpStatus)
    val message = json.optString("message", "同步请求失败")
    val data = json.optJSONObject("data")
    when (code) {
        200 -> HubEnvelopeResult(true, data, null)
        40900 -> HubEnvelopeResult(false, null, HubFailure.ResyncRequired)
        40301 -> HubEnvelopeResult(false, null, HubFailure.DeviceRevoked)
        else -> HubEnvelopeResult(false, null, HubFailure.Api(
            code, message, data?.optLong("retry_after_seconds")?.takeIf { it > 0 }
        ))
    }
} catch (_: Exception) {
    HubEnvelopeResult(false, null, HubFailure.Api(httpStatus, "服务器返回格式无效"))
}

internal fun retryMinutes(retryAfterSeconds: Long): Long = ceil(retryAfterSeconds / 60.0).toLong()
