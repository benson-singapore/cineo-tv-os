package com.nova.tv

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ThreadLocalRandom
import kotlin.math.min

private class UnresolvedWatchOutbox : IllegalStateException()

private const val HUANGGUO_BACKFILL = "huangguo_backfill"

internal class HubSyncEngine(
    context: Context,
    private val repository: MacCmsRepository,
    private val tmdbSettings: TmdbSettingsStore,
    private val orbitRepository: OrbitPluginRepository? = null
) {
    val credentials = DeviceCredentialStore(context.applicationContext)
    private val api = HubSyncApi(credentials)
    private val database = repository.database
    private val mutex = Mutex()
    private val isSyncing = java.util.concurrent.atomic.AtomicBoolean(false)
    private val retryScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private var retryJob: kotlinx.coroutines.Job? = null
    private var failureCount = 0
    private val pendingPush = java.util.concurrent.atomic.AtomicBoolean(false)
    private val pendingFullPush = java.util.concurrent.atomic.AtomicBoolean(false)
    private val pendingPull = java.util.concurrent.atomic.AtomicBoolean(false)
    private val pendingPullTrigger = java.util.concurrent.atomic.AtomicReference<SyncTrigger?>(null)
    private val pendingSinglePushes = PendingSinglePushes()
    private var pendingPushJob: kotlinx.coroutines.Job? = null
    private val favoritePushJobs = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()
    private val actions = HubSyncActions(::pushOutbox, ::pullAndApply) { trigger -> pushAll(trigger = trigger) }

    init {
        // Covers a configuration typed in on this TV, which no pull would otherwise follow.
        retryScope.launch {
            HuangguoCloud.revision.drop(1).collectLatest {
                if (!bindingReady()) return@collectLatest
                if (repository.shortDramaSource() == null) forgetHuangguoBackfill()
                else {
                    delay(1_000L)
                    if (huangguoBackfillMarker(credentials.bindingInstance)
                            ?.let { it != database.readSyncState(HUANGGUO_BACKFILL) } == true) {
                        retryScope.launch { pullAndApply(SyncTrigger.MANUAL_PULL) }
                    }
                }
            }
        }
    }

    private fun huangguoBackfillMarker(binding: String): String? =
        repository.shortDramaSource()?.let { "$binding|${hubSourceKey(it.api)}" }

    private fun forgetHuangguoBackfill() = database.writeSyncState(mapOf(HUANGGUO_BACKFILL to ""))

    /**
     * Records for this source that arrived before it was configured were skipped while the
     * cursor moved on, so read the Hub's current records for it once. The cursor, the
     * baseline and other sources are not touched.
     */
    private fun backfillHuangguo(trigger: SyncTrigger, binding: String) {
        val source = repository.shortDramaSource() ?: return
        val marker = huangguoBackfillMarker(binding) ?: return
        if (database.readSyncState(HUANGGUO_BACKFILL) == marker) return
        // Old Hubs without the read-only endpoint answer 404: skip without a marker, so a
        // later pull retries. Rebuild is never used here because it bumps the account generation.
        val records = fetchSourceRecords(hubSourceKey(source.api)) { cursor ->
            val reply = api.sourceRecords(hubSourceKey(source.api), cursor, trigger)
            if (reply.status == 404) return@fetchSourceRecords null
            requireSuccess(reply)
            reply.envelope.data ?: JSONObject()
        } ?: return
        check(requireBinding() == binding) { "绑定已变更" }
        repository.applyRemoteSyncEnvelopes(records, credentials.deviceId.orEmpty(), isSnapshot = true)
        repository.recordConfirmedWatch(records)
        database.writeSyncState(mapOf(HUANGGUO_BACKFILL to marker))
    }

    suspend fun bind(baseUrl: String, pin: String): SyncStatus {
        val normalizedPin = pin.filter(Char::isDigit)
        require(normalizedPin.length == 8) { "请输入完整的 8 位 PIN" }
        mutex.withLock { withContext(Dispatchers.IO) {
            val result = api.bind(baseUrl, normalizedPin, android.os.Build.MODEL.orEmpty())
            retryJob?.cancel()
            synchronized(TmdbAccessGate.lock) {
                database.beginBindingTransition()
                credentials.save(baseUrl.trim().trimEnd('/'), result.getString("device_id"), result.getString("device_token"))
                database.activateBinding(credentials.bindingInstance, result.getString("device_id"))
            }
        } }
        // Existing local data has no proven account ownership. Only changes
        // made after this binding are eligible for automatic push.
        return syncNow()
    }

    internal fun bindingReady(): Boolean = credentials.isBound && !credentials.revoked &&
        database.bindingMatches(credentials.bindingInstance)

    private fun requireBinding(): String {
        check(bindingReady()) { "绑定状态不一致，请重新绑定；旧数据已保留" }
        return credentials.bindingInstance
    }

    suspend fun syncNow(): SyncStatus = actions.pushThenPull()

    suspend fun syncOnLaunch(): Unit = withContext(Dispatchers.IO) {
        if (!bindingReady()) return@withContext
        val binding = credentials.bindingInstance
        pullAndApply(SyncTrigger.LAUNCH_PULL)
        if (!bindingReady() || credentials.bindingInstance != binding) return@withContext
        if (hasPendingPlaybackProgress()) pushOutbox(SyncTrigger.RETRY)
    }

    suspend fun pushOutbox(trigger: SyncTrigger): SyncStatus {
        if (!credentials.isBound) return SyncStatus("未绑定")
        if (credentials.revoked) return SyncStatus("已解绑", "设备已解绑，请重新绑定")
        val requestedBinding = credentials.bindingInstance
        if (!isSyncing.compareAndSet(false, true)) {
            pendingPush.set(true)
            requestPendingPush()
            return SyncStatus("推送中", "当前推送完成后继续处理待推记录")
        }
        val currentJob = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        var retryAfter: Long? = null
        val status = try {
            mutex.withLock { withContext(Dispatchers.IO) {
                try {
                    check(requireBinding() == requestedBinding) { "绑定已变更" }
                    val held = pushPending(trigger)
                    failureCount = 0
                    database.writeSyncState(mapOf("progress_next_allowed_at" to "0"))
                    retryJob?.takeIf { it != currentJob }?.cancel()
                    if (held > 0) return@withContext SyncStatus("推送部分完成", "已保留 $held 条身份不明确或存在关联冲突的待同步记录")
                    SyncStatus("已推送", "待推送记录已发送")
                } catch (_: UnresolvedWatchOutbox) {
                    SyncStatus("推送受阻", "旧观看记录的剧集身份不明确，待同步记录已保留")
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: HubApiException) {
                    when (val reason = failure.failure) {
                        HubFailure.DeviceRevoked -> {
                            credentials.markRevoked()
                            retryJob?.cancel()
                            SyncStatus("已解绑", "设备已解绑，请重新绑定")
                        }
                        is HubFailure.Api -> {
                            retryAfter = reason.retryAfterSeconds
                            failureCount++
                            SyncStatus("推送失败", userMessage(reason))
                        }
                        else -> {
                            failureCount++
                            SyncStatus("推送失败", "Hub 暂不可用，本地更改仍保留")
                        }
                    }
                } catch (failure: Exception) {
                    failureCount++
                    SyncStatus("推送失败", "${syncFailureMessage(failure)}；本地更改仍保留")
                }
            } }
        } finally {
            isSyncing.set(false)
            if (pendingPush.get() || pendingFullPush.get() || pendingPull.get() || !pendingSinglePushes.isEmpty()) requestPendingPush()
        }
        if (status.label == "推送失败") scheduleRetry(retryAfter, requestedBinding = requestedBinding)
        return status
    }

    suspend fun pullAndApply(trigger: SyncTrigger): SyncStatus {
        if (!credentials.isBound) return SyncStatus("未绑定")
        if (credentials.revoked) return SyncStatus("已解绑", "设备已解绑，请重新绑定")
        val requestedBinding = credentials.bindingInstance
        if (!isSyncing.compareAndSet(false, true)) {
            pendingPull.set(true)
            pendingPullTrigger.set(trigger)
            requestPendingPush()
            return SyncStatus("拉取已排队", "当前推送或拉取结束后执行")
        }
        val status = try {
            mutex.withLock { withContext(Dispatchers.IO) {
                try {
                    check(requireBinding() == requestedBinding) { "绑定已变更" }
                    // Pages read without the source configured drop its records.
                    if (repository.shortDramaSource() == null) forgetHuangguoBackfill()
                    // Settings (including the 红果 config) come before the history pages, so a
                    // failing page cannot keep the config from arriving.
                    val errors = refreshCloudComponents(
                        applySettings = { applyCloudSettings(trigger) },
                        refreshOrbit = { orbitRepository?.refreshPlugins() },
                        verifyBinding = {
                            if (credentials.revoked) throw HubApiException(HubFailure.DeviceRevoked)
                            check(requireBinding() == requestedBinding) { "绑定已变更" }
                        }
                    )
                    try { pullPages(trigger) } catch (failure: HubApiException) {
                        if (failure.failure != HubFailure.ResyncRequired) throw failure
                        rebuildSnapshot(trigger)
                    }
                    val deleteBaseline = database.readSyncState("baseline_at", "0").toLongOrNull() ?: 0L
                    database.readSyncOutbox(Int.MAX_VALUE, credentials.generation, deleteBaseline)
                        .filter(::isVerifiedHistoryDeletion)
                        .forEach { pendingSinglePushes.put(it, SyncTrigger.RETRY, requestedBinding) }
                    val restoreError = try {
                        backfillHuangguo(trigger, requestedBinding)
                        null
                    } catch (failure: HubApiException) {
                        if (failure.failure == HubFailure.DeviceRevoked) throw failure
                        "红果短剧记录恢复失败，下次拉取重试"
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        "红果短剧记录恢复失败，下次拉取重试"
                    }
                    val problems = errors + listOfNotNull(restoreError)
                    if (problems.isNotEmpty()) {
                        val message = problems.joinToString("；")
                        credentials.markFailure(message)
                        SyncStatus("部分更新", message)
                    } else {
                        credentials.markSuccess(System.currentTimeMillis())
                        SyncStatus("已拉取", "云端数据、设置及 Orbit 插件已更新")
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: HubApiException) {
                    if (failure.failure == HubFailure.DeviceRevoked) credentials.markRevoked()
                    val message = (failure.failure as? HubFailure.Api)?.let(::userMessage) ?: "云端拉取失败"
                    credentials.markFailure(message)
                    SyncStatus("拉取失败", message)
                } catch (failure: Exception) {
                    // Developer diagnostics: exception class and code location only, never the message (may hold URLs).
                    android.util.Log.e("HubSync", "pull failed: ${failure.javaClass.name} at ${failure.stackTrace.take(6).joinToString(" <- ")}")
                    val message = syncFailureMessage(failure)
                    credentials.markFailure(message)
                    SyncStatus("拉取失败", message)
                }
            } }
        } finally {
            isSyncing.set(false)
            if (pendingPush.get() || pendingFullPush.get() || pendingPull.get() || !pendingSinglePushes.isEmpty()) requestPendingPush()
        }
        return status
    }

    suspend fun pushAll(onProgress: (Int, Int) -> Unit = { _, _ -> }, trigger: SyncTrigger = SyncTrigger.FULL_PUSH): SyncStatus {
        val requestedBinding = credentials.bindingInstance
        if (!isSyncing.compareAndSet(false, true)) {
            pendingFullPush.set(true)
            requestPendingPush()
            return SyncStatus("全量推送已排队", "当前操作结束后执行全量入队与推送")
        }
        return try {
            mutex.withLock { withContext(Dispatchers.IO) {
                check(requireBinding() == requestedBinding) { "绑定已变更" }
                val skippedHistory = 0
                val baselineAt = database.readSyncState("baseline_at", "0").toLongOrNull() ?: 0L
                val pending = database.syncOutboxCount(credentials.generation, baselineAt)
                var sent = 0
                var ignored = 0
                var failed = 0
                while (true) {
                    val current = database.readSyncOutbox(Int.MAX_VALUE, credentials.generation, baselineAt).filter { it.entity != "setting" }
                    if (current.isEmpty()) break
                    val (safe, held) = partitionWatchOutbox(current)
                    if (safe.isEmpty()) return@withContext SyncStatus("推送部分完成", "成功 $sent 条；被忽略 $ignored 条；保留 ${held.size} 条待同步记录；另跳过 $skippedHistory 条本地观看记录")
                    val batch = boundedSyncBatch(safe)
                    if (batch.isEmpty()) return@withContext SyncStatus("推送失败", "单条记录超过 1 MB 请求限制")
                    val reply = try {
                        api.push(batch, trigger).also(::requireSuccess)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        failed = pending - sent - ignored
                        failureCount++
                        val hubFailure = (failure as? HubApiException)?.failure
                        if (hubFailure == HubFailure.DeviceRevoked) {
                            credentials.markRevoked()
                            retryJob?.cancel()
                        } else scheduleRetry((hubFailure as? HubFailure.Api)?.retryAfterSeconds)
                        val message = when (hubFailure) {
                            HubFailure.DeviceRevoked -> "设备已解绑，请重新绑定"
                            is HubFailure.Api -> userMessage(hubFailure)
                            else -> syncFailureMessage(failure)
                        }
                        return@withContext SyncStatus("推送失败", "成功 $sent 条；被忽略 $ignored 条；失败 $failed 条：$message")
                    }
                    val data = reply.envelope.data
                    val counts = confirmedSyncCounts(data, batch)
                        ?: return@withContext SyncStatus("推送失败", "服务器未确认全部记录，待同步记录已保留")
                    val (accepted, batchIgnored) = counts
                    sent += accepted
                    ignored += batchIgnored
                    repository.recordConfirmedWatch(acceptedWatchEnvelopes(data, batch))
                    database.removeSyncOutbox(batch)
                    onProgress(sent + ignored, pending)
                }
                fullPushCompletion(sent, ignored, failed, skippedHistory)
            } }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            SyncStatus("推送失败", syncFailureMessage(failure))
        } finally {
            isSyncing.set(false)
            if (pendingPush.get() || pendingFullPush.get() || pendingPull.get() || !pendingSinglePushes.isEmpty()) requestPendingPush()
        }
    }

    private fun requestPendingPush() {
        if (pendingPushJob?.isActive == true) return
        pendingPushJob = retryScope.launch {
            try {
                delay(250L)
                if (!isSyncing.get()) {
                    when {
                        pendingFullPush.getAndSet(false) -> pushAll(trigger = SyncTrigger.FULL_PUSH)
                        pendingPull.getAndSet(false) -> pullAndApply(pendingPullTrigger.getAndSet(null) ?: SyncTrigger.MANUAL_PULL)
                        !pendingSinglePushes.isEmpty() -> {
                            pendingSinglePushes.drain().forEach { entry -> pushSingle(entry.envelope, entry.trigger, entry.bindingInstance) }
                        }
                        pendingPush.getAndSet(false) -> pushOutbox(SyncTrigger.RETRY)
                    }
                }
            } finally {
                pendingPushJob = null
                if (pendingFullPush.get() || pendingPull.get() || pendingPush.get() || !pendingSinglePushes.isEmpty()) requestPendingPush()
            }
        }
    }

    private fun scheduleRetry(retryAfterSeconds: Long?, item: SyncEnvelope? = null, requestedBinding: String = credentials.bindingInstance) {
        if (credentials.bindingInstance != requestedBinding) return
        retryJob?.cancel()
        val delayMillis = nextRetryDelayMillis(retryAfterSeconds)
        retryJob = retryScope.launch {
            val valid = mutex.withLock {
                if (credentials.bindingInstance != requestedBinding || !bindingReady()) false
                else {
                    database.writeSyncState(mapOf("progress_next_allowed_at" to (System.currentTimeMillis() + delayMillis).toString()))
                    true
                }
            }
            if (!valid) return@launch
            delay(delayMillis)
            if (credentials.bindingInstance != requestedBinding) return@launch
            if (item == null || hasPendingPlaybackProgress()) pushOutbox(SyncTrigger.RETRY)
            else pushSingle(item, SyncTrigger.RETRY, requestedBinding)
        }
    }

    private fun hasPendingPlaybackProgress(): Boolean {
        val baseline = database.readSyncState("baseline_at", "0").toLongOrNull() ?: 0L
        return database.readSyncOutbox(Int.MAX_VALUE, credentials.generation, baseline).any { it.entity == "progress" }
    }

    suspend fun deleteWatchRecord(record: WatchRecord): MacCmsRepository.WatchDeletion = mutex.withLock {
        withContext(Dispatchers.IO) {
            if (credentials.isBound && !bindingReady()) return@withContext MacCmsRepository.WatchDeletion.UNVERIFIED
            val binding = credentials.bindingInstance.takeIf { bindingReady() }
            val (result, key) = repository.removeWatchRecord(record, binding)
            if (binding != null && key != null) {
                database.readSyncOutboxItem("history", key)?.let { item ->
                    pendingSinglePushes.put(item, SyncTrigger.RETRY, binding)
                    requestPendingPush()
                }
            }
            result
        }
    }

    fun scheduleFavoritePush(key: String) {
        val jobKey = favoriteDebounceKey("favorite", key)
        favoritePushJobs.remove(jobKey)?.cancel()
        favoritePushJobs[jobKey] = retryScope.launch {
            try {
                delay(2_000L)
                if (!credentials.isBound || credentials.revoked) return@launch
                val baselineAt = database.readSyncState("baseline_at", "0").toLongOrNull() ?: 0L
                val favorite = database.readSyncOutboxItem("favorite", key) ?: return@launch
                if (favorite.generation != credentials.generation || (favorite.baselineAt ?: Long.MIN_VALUE) < baselineAt) return@launch
                pushSingle(favorite, SyncTrigger.AUTO_FAVORITE)
            } finally { favoritePushJobs.remove(jobKey, kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]) }
        }
    }

    fun progressIntervalSeconds(): Int = database.readAppSetting("progress_push_interval_seconds")?.toIntOrNull()
        ?.takeIf { it in setOf(5, 10, 15, 30, 60) } ?: 10

    fun setProgressIntervalSeconds(seconds: Int) {
        require(seconds in setOf(5, 10, 15, 30, 60))
        database.writeAppSettings(mapOf("progress_push_interval_seconds" to seconds.toString()))
    }

    fun schedulePlaybackProgress(key: String?, immediate: Boolean = false) {
        if (key == null) return
        val binding = credentials.bindingInstance
        retryScope.launch {
            try {
                if (immediate) syncAfterPlaybackPause(key, binding)
                else syncProgressIfDue(key, binding)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                android.util.Log.w("HubSync", "Playback progress sync failed: ${failure.javaClass.simpleName}")
            }
        }
    }

    private suspend fun syncProgressIfDue(key: String, requestedBinding: String) {
        if (credentials.bindingInstance != requestedBinding || !bindingReady()) return
        val seconds = database.readAppSetting("progress_push_interval_seconds")?.toIntOrNull()
        val interval = progressIntervalMillis(seconds)
        val now = System.currentTimeMillis()
        val last = database.readSyncState("last_progress_upload_at").toLongOrNull() ?: 0L
        val nextAllowedAt = progressNextAllowedAt()
        if (!progressPushAllowed(now, last, interval, nextAllowedAt)) return
        val baseline = database.readSyncState("baseline_at", "0").toLongOrNull() ?: 0L
        val progress = partitionWatchOutbox(database.readSyncOutbox(Int.MAX_VALUE, credentials.generation, baseline))
            .first.firstOrNull { it.entity == "progress" && it.key == key } ?: return
        val currentPosition = (progress.payload?.get("position_ms") as? Number)?.toLong() ?: progress.updatedAt
        val lastUploaded = database.readSyncState("last_uploaded_progress_value:${progress.key}").toLongOrNull()
        if (!progressChanged(lastUploaded, currentPosition)) return
        pushSingle(progress, SyncTrigger.AUTO_PROGRESS, requestedBinding)
    }

    private fun progressNextAllowedAt(): Long =
        database.readSyncState("progress_next_allowed_at").toLongOrNull() ?: 0L

    private suspend fun pushSingle(item: SyncEnvelope, trigger: SyncTrigger, requestedBinding: String = credentials.bindingInstance): Boolean {
        if (!hasTrustedWatchIdentity(item)) return false
        if (!isSyncing.compareAndSet(false, true)) {
            pendingSinglePushes.put(item, trigger, requestedBinding)
            requestPendingPush()
            return false
        }
        return try {
            mutex.withLock { withContext(Dispatchers.IO) {
                if (requireBinding() != requestedBinding) return@withContext false
                val baseline = database.readSyncState("baseline_at", "0").toLongOrNull() ?: 0L
                val queued = database.readSyncOutbox(Int.MAX_VALUE, credentials.generation, baseline)
                if (partitionWatchOutbox(queued + item).first.none { it === item }) return@withContext false
                if (database.readSyncOutboxItem(item.entity, item.key) != item) return@withContext false
                if (item.entity == "progress") {
                    val now = System.currentTimeMillis()
                    if (now < progressNextAllowedAt()) return@withContext false
                    database.writeSyncState(mapOf("last_progress_upload_at" to now.toString()))
                }
                val reply = api.push(listOf(item), trigger)
                requireSuccess(reply)
                if (confirmedSyncCounts(reply.envelope.data, listOf(item)) == null) {
                    if (item.entity == "progress") {
                        failureCount++
                        scheduleRetry(null, requestedBinding = requestedBinding)
                    }
                    return@withContext false
                }
                repository.recordConfirmedWatch(acceptedWatchEnvelopes(reply.envelope.data, listOf(item)))
                database.removeSyncOutbox(listOf(item))
                if (item.entity == "progress") {
                    val position = (item.payload?.get("position_ms") as? Number)?.toLong() ?: item.updatedAt
                    database.writeSyncState(mapOf("last_uploaded_progress_value:${item.key}" to position.toString()))
                }
                true
            } }
        } catch (failure: HubApiException) {
            if (failure.failure == HubFailure.DeviceRevoked) {
                mutex.withLock {
                    if (credentials.bindingInstance == requestedBinding) {
                        credentials.markRevoked()
                        retryJob?.cancel()
                    }
                }
            } else {
                val retryAfter = (failure.failure as? HubFailure.Api)?.retryAfterSeconds
                failureCount++
                scheduleRetry(retryAfter, item.takeUnless { it.entity == "progress" }, requestedBinding)
            }
            false
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failureCount++
            scheduleRetry(null, item.takeUnless { it.entity == "progress" }, requestedBinding)
            false
        } finally {
            isSyncing.set(false)
            if (pendingPush.get() || pendingFullPush.get() || pendingPull.get() || !pendingSinglePushes.isEmpty()) requestPendingPush()
        }
    }

    internal data class RecoveryBinding(val instance: String, val hubUrl: String?, val deviceId: String?)

    internal fun recoveryBinding(): RecoveryBinding? = if (bindingReady())
        RecoveryBinding(credentials.bindingInstance, credentials.hubUrl, credentials.deviceId) else null

    suspend fun quarantinePage(beforeId: Long?): List<QuarantinedSyncRecord> = mutex.withLock { withContext(Dispatchers.IO) {
        if (bindingReady()) {
            val baseline = database.readSyncState("baseline_at", "0").toLongOrNull() ?: 0L
            database.quarantineStaleOutbox(credentials.generation, baseline, credentials.bindingInstance)
            database.quarantineUntrustedWatch(credentials.bindingInstance)
        } else if (database.readSyncState("binding_instance").isNotBlank()) {
            database.beginBindingTransition()
        }
        database.quarantinePage(beforeId)
    } }

    suspend fun restoreQuarantined(record: QuarantinedSyncRecord, selectedBinding: RecoveryBinding?): String? = mutex.withLock { withContext(Dispatchers.IO) {
        if (selectedBinding == null || recoveryBinding() != selectedBinding) return@withContext "绑定已变更，请重新核对当前账号"
        database.restoreQuarantined(record, selectedBinding.instance)
    } }

    fun staleOutboxCount(): Int {
        val baseline = database.readSyncState("baseline_at", "0").toLongOrNull() ?: 0L
        return database.quarantinedOutboxCount() + if (bindingReady()) {
            database.staleSyncOutboxCount(credentials.generation, baseline) + database.untrustedWatchCount(credentials.generation, baseline)
        } else database.syncOutboxTotal()
    }

    suspend fun removeLocalBinding() = mutex.withLock { withContext(Dispatchers.IO) {
        retryJob?.cancel()
        synchronized(TmdbAccessGate.lock) {
            database.beginBindingTransition()
            credentials.clearLocalBinding()
        }
    } }

    suspend fun syncAfterPlaybackPause(key: String?, requestedBinding: String = credentials.bindingInstance) {
        if (key == null) return
        if (credentials.bindingInstance != requestedBinding || !bindingReady()) return
        if (System.currentTimeMillis() < progressNextAllowedAt()) return
        val baselineAt = database.readSyncState("baseline_at", "0").toLongOrNull() ?: 0L
        val progress = partitionWatchOutbox(database.readSyncOutbox(Int.MAX_VALUE, credentials.generation, baselineAt))
            .first.firstOrNull { it.entity == "progress" && it.key == key } ?: return
        pushSingle(progress, SyncTrigger.AUTO_PROGRESS, requestedBinding)
    }

    private suspend fun pushPending(trigger: SyncTrigger): Int {
        while (true) {
            val baselineAt = database.readSyncState("baseline_at", "0").toLongOrNull() ?: 0L
            val outbox = database.readSyncOutbox(Int.MAX_VALUE, credentials.generation, baselineAt)
                .filter { it.entity != "setting" }
            if (outbox.isEmpty()) return 0
            val (safe, held) = partitionWatchOutbox(outbox)
            if (safe.isEmpty()) return held.size
            val batch = boundedSyncBatch(safe)
            if (batch.isEmpty()) throw IllegalStateException("同步记录超出请求大小限制")
            val reply = api.push(batch, trigger)
            requireSuccess(reply)
            check(confirmedSyncCounts(reply.envelope.data, batch) != null) { "服务器未确认全部记录，待同步记录已保留" }
            repository.recordConfirmedWatch(acceptedWatchEnvelopes(reply.envelope.data, batch))
            database.removeSyncOutbox(batch)
        }
    }

    private fun acceptedWatchEnvelopes(data: JSONObject?, batch: List<SyncEnvelope>): List<SyncEnvelope> {
        val accepted = data?.optJSONArray("accepted") ?: return emptyList()
        val keys = (0 until accepted.length()).mapNotNull { index ->
            val row = accepted.optJSONObject(index) ?: return@mapNotNull null
            row.optString("entity") to row.optString("key")
        }.toSet()
        return batch.filter { (it.entity to it.key) in keys }
    }

    private suspend fun pullPages(trigger: SyncTrigger) {
        var cursor = credentials.lastCursor
        while (true) {
            val reply = api.pull(cursor, trigger)
            requireSuccess(reply)
            val data = reply.envelope.data ?: JSONObject()
            val items = data.optJSONArray("items") ?: JSONArray()
            val envelopes = (0 until items.length()).map { items.getJSONObject(it).toSyncEnvelope() }
            repository.applyRemoteSyncEnvelopes(envelopes, credentials.deviceId.orEmpty())
            repository.recordConfirmedWatch(envelopes)
            val pageHasMore = data.optBoolean("has_more")
            val nextCursor = nextPageCursor(cursor, data)
            cursor = if (nextCursor != null) nextCursor else data.optLong("next_seq", cursor)
            credentials.writeCursor(cursor, data.optLong("generation", credentials.generation))
            database.writeSyncState(mapOf("cursor" to cursor.toString()))
            if (!pageHasMore) return
        }
    }

    internal suspend fun rebuildSnapshot(
        trigger: SyncTrigger,
        fetchPage: (Long, Long, Int, SyncTrigger) -> HubHttpReply = api::rebuild
    ) {
        val knownGeneration = credentials.generation
        var lastFailure: HubApiException? = null
        repeat(3) {
            var cursor = 0L
            var snapshotSeq: Long? = null
            var snapshotGeneration: Long? = null
            // Page 1 may create a new generation on the Hub (known=0 bumps it). Later pages must send
            // that generation back, otherwise the Hub bumps again and the snapshot baseline changes.
            var requestGeneration = knownGeneration
            val snapshotBuffer = WatchSnapshotBuffer()
            try {
                while (true) {
                    val reply = fetchPage(requestGeneration, cursor, 500, trigger)
                    requireSuccess(reply)
                    val data = reply.envelope.data ?: JSONObject()
                    val pageSnapshot = data.optLong("snapshot_seq", data.optLong("next_seq", cursor))
                    val pageGeneration = data.optLong("generation", requestGeneration + 1)
                    if (snapshotSeq == null) {
                        snapshotSeq = pageSnapshot
                        snapshotGeneration = pageGeneration
                        requestGeneration = pageGeneration
                    } else {
                        require(snapshotSeq == pageSnapshot && snapshotGeneration == pageGeneration) {
                            "snapshot baseline changed during pagination"
                        }
                    }
                    val items = data.optJSONArray("items") ?: JSONArray()
                    val next = nextPageCursor(cursor, data)
                    snapshotBuffer.addPage((0 until items.length()).map { items.getJSONObject(it).toSyncEnvelope() }, next != null)
                    if (next == null) {
                        cursor = data.optLong("next_seq", pageSnapshot)
                        break
                    }
                    require(next > cursor) { "snapshot cursor did not advance" }
                    cursor = next
                }
                val baselineAt = System.currentTimeMillis()
                val snapshot = snapshotBuffer.completeSnapshot()
                val newGeneration = snapshotGeneration ?: knownGeneration + 1
                database.installWatchSnapshotBaseline(newGeneration, baselineAt, snapshot) {
                    repository.applyRemoteSyncEnvelopes(snapshot, credentials.deviceId.orEmpty(), isSnapshot = true)
                    repository.recordConfirmedWatch(snapshot)
                    repository.reconcileConfirmedWatchSnapshot(snapshot)
                    database.writeSyncState(mapOf("cursor" to cursor.toString()))
                }
                credentials.writeCursor(cursor, newGeneration)
                return
            } catch (failure: HubApiException) {
                if (failure.failure != HubFailure.ResyncRequired) throw failure
                lastFailure = failure
            }
        }
        throw lastFailure ?: IllegalStateException("快照重建失败")
    }

    private suspend fun applyCloudSettings(trigger: SyncTrigger) {
        val binding = requireBinding()
        // Fail closed before network or either durable store changes. A failed
        // fetch, empty response, process death or credential write stays closed.
        tmdbSettings.beginCloudRefresh(binding)
        val reply = api.settings(trigger)
        requireSuccess(reply)
        val data = reply.envelope.data ?: throw IllegalStateException("云端设置为空")
        check(requireBinding() == binding) { "绑定已变更" }
        // Each part is applied on its own: a bad value in one must not block the other.
        val huangguo = runCatching { repository.huangguo.applyCloudSettings(binding, data) }
        tmdbSettings.applyRefreshedCloudValues(binding, data)
        huangguo.getOrThrow()
    }

    private fun requireSuccess(reply: HubHttpReply) {
        if (!reply.envelope.successful) throw HubApiException(reply.envelope.failure ?: HubFailure.Api(reply.status, "同步失败"))
    }

    private fun userMessage(failure: HubFailure.Api): String = hubApiFailureMessage(failure)

    fun nextRetryDelayMillis(retryAfterSeconds: Long? = null): Long = retryDelayMillis(
        failureCount.coerceAtLeast(1), retryAfterSeconds,
        ThreadLocalRandom.current().nextDouble(-0.2, 0.200001)
    )

    companion object {
        internal fun formatLocalTime(time: Long): String = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(time))
    }
}

/**
 * All live records the Hub holds for one source key, paged by seq through the read-only
 * records endpoint. Returns null when the Hub does not offer that endpoint (404).
 */
internal fun fetchSourceRecords(
    sourceKey: String,
    fetchPage: (cursor: Long) -> JSONObject?
): List<SyncEnvelope>? {
    val records = mutableListOf<SyncEnvelope>()
    var cursor = 0L
    while (true) {
        val data = fetchPage(cursor) ?: return null
        val items = data.optJSONArray("items") ?: JSONArray()
        (0 until items.length()).map { items.getJSONObject(it).toSyncEnvelope() }
            .filterTo(records) {
                it.entity in setOf("favorite", "history", "progress") && !it.deleted &&
                    it.key.startsWith("$sourceKey:")
            }
        if (!data.optBoolean("has_more")) return records
        val next = data.optLong("next_seq", cursor)
        require(next > cursor) { "records cursor did not advance" }
        cursor = next
    }
}
