package com.nova.tv

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.Rule
import org.junit.Assume.assumeTrue
import java.util.UUID

/** Uses unique test-only database and preferences on an isolated emulator. */
private class IsolatedDatabaseContext(base: Context, private val prefix: String) : ContextWrapper(base) {
    override fun getApplicationContext(): Context = this
    private fun safeName(name: String) = "$prefix-$name"
    override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
        baseContext.openOrCreateDatabase(safeName(name), mode, factory)
    override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
        baseContext.openOrCreateDatabase(safeName(name), mode, factory, errorHandler)
    override fun getDatabasePath(name: String) = java.io.File(baseContext.cacheDir, safeName(name))
    override fun deleteDatabase(name: String): Boolean = SQLiteDatabase.deleteDatabase(getDatabasePath(name))
    override fun getSharedPreferences(name: String, mode: Int) = baseContext.getSharedPreferences(safeName(name), mode)
}

class WatchSnapshotInstrumentedTest {
    private lateinit var context: IsolatedDatabaseContext
    private lateinit var db: CineoDatabase
    private lateinit var repo: MacCmsRepository
    private lateinit var engine: HubSyncEngine
    private val source = VideoSource("qa-source", "QA", "https://isolation.example.test/api")
    private val episode = PlaybackEpisode("第 1 集", "https://isolation.example.test/1", 0)
    private fun video(id: String) = RemoteVideo("qa-source:$id", source.id, source.name, id, "视频 $id", "剧集", "2026", "", "", "")
    private fun key(id: String) = "${hubSourceKey(source.api)}:$id"

    @Before fun setup() {
        val instrumentationContext = InstrumentationRegistry.getInstrumentation().targetContext
        context = IsolatedDatabaseContext(instrumentationContext, "snapshot-qa-${UUID.randomUUID()}")
        check(context.getDatabasePath("cineo_tv.db").parentFile!!.let { it.isDirectory || it.mkdirs() })
        db = CineoDatabase(context)
        db.activateBinding("snapshot-test-binding", "snapshot-test-device")
        repo = MacCmsRepository(context)
        engine = HubSyncEngine(context, repo, TmdbSettingsStore(context))
        repo.saveSource(source)
        db.clearSyncOutbox()
    }

    @After fun cleanup() {
        if (::db.isInitialized) db.close()
        if (::context.isInitialized) context.deleteDatabase("cineo_tv.db")
    }

    private fun save(id: String): SyncEnvelope {
        val video = video(id)
        repo.saveWatchProgress(video, "A", episode, 12_000, 60_000)
        return requireNotNull(db.readSyncOutboxItem("progress", "${key(id)}:A:0"))
    }
    private fun count(table: String, where: String = "1", args: Array<String> = emptyArray()): Int =
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table WHERE $where", args).use { it.moveToFirst(); it.getInt(0) }
    private fun page(items: List<SyncEnvelope> = emptyList(), next: Long = 10, more: Boolean = false, generation: Long = 1): HubHttpReply {
        val data = JSONObject().put("generation", generation).put("snapshot_seq", 10).put("next_seq", next)
            .put("has_more", more).put("items", JSONArray().apply { items.forEach { put(it.toJson()) } })
        return HubHttpReply(200, HubEnvelopeResult(true, data, null), null)
    }
    private fun invalidated() = HubHttpReply(409, HubEnvelopeResult(false, null, HubFailure.ResyncRequired), null)

    @Test fun isolatedHubRealTvPush() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Only run with isolated Hub arguments", args.getString("testHub") != null && args.getString("testPin") != null)
        val hub = requireNotNull(args.getString("testHub")) { "testHub instrumentation argument required" }
        val pin = requireNotNull(args.getString("testPin")) { "testPin instrumentation argument required" }
        require(hub.startsWith("http://10.0.2.2:")) { "Only isolated emulator host Hub is allowed" }
        val binding = engine.bind(hub, pin)
        assertTrue("binding failed: $binding", engine.credentials.isBound)
        if (args.getString("testDeleteOnly") == "true") {
            val record = requireNotNull(repo.watchRecord(video("42")))
            assertEquals(MacCmsRepository.WatchDeletion.QUEUED, engine.deleteWatchRecord(record))
            kotlinx.coroutines.withTimeout(10_000) {
                while (db.readSyncOutboxItem("history", key("42")) != null) kotlinx.coroutines.delay(100)
            }
            assertNull(repo.watchRecord(video("42")))
            return@runBlocking
        }
        val progress = save("42")
        engine.syncAfterPlaybackPause(progress.key)
        assertNull("progress was not accepted by Hub", db.readSyncOutboxItem("progress", progress.key))
    }

    @Test fun verifiedDeletionClearsLocalEpisodesAndSurvivesOfflineSnapshotRebuild() = runBlocking {
        val oldProgress = save("delete")
        repo.saveWatchProgress(video("delete"), "A", episode.copy(lineEpisodeIndex = 1), 15_000, 90_000)
        val selected = requireNotNull(repo.watchRecord(video("delete")))
        val (result, deletedKey) = repo.removeWatchRecord(selected, "snapshot-test-binding")
        assertEquals(MacCmsRepository.WatchDeletion.QUEUED, result)
        assertEquals(key("delete"), deletedKey)
        assertNull(repo.watchRecord(video("delete")))
        assertEquals(0, count("episode_progress", "video_id=?", arrayOf(video("delete").id)))
        val deletion = db.readSyncOutbox().single()
        assertTrue(isVerifiedHistoryDeletion(deletion))
        assertTrue(deletion.toJson().optBoolean("deleted"))
        assertTrue(deletion.toJson().isNull("payload"))
        repo.applyRemoteSyncEnvelopes(listOf(oldProgress), "snapshot-test-device")
        assertNull(repo.watchRecord(video("delete")))

        engine.rebuildSnapshot(SyncTrigger.MANUAL_PULL) { _, _, _, _ -> page(listOf(oldProgress)) }
        val rebased = db.readSyncOutbox().single()
        assertEquals(deletion.updatedAt, rebased.updatedAt)
        assertEquals(1L, rebased.generation)
        assertNull(repo.watchRecord(video("delete")))

        val newerProgress = oldProgress.copy(updatedAt = deletion.updatedAt + 1)
        engine.rebuildSnapshot(SyncTrigger.MANUAL_PULL) { _, _, _, _ -> page(listOf(newerProgress)) }
        assertNull(db.readSyncOutboxItem("history", key("delete")))
        assertEquals(newerProgress.updatedAt, repo.watchRecord(video("delete"))?.updatedAt)
    }

    @Test fun pendingDeletionRebasesAgainAfterSqliteCommitWithoutDeviceCursorWrite() = runBlocking {
        val remoteProgress = save("restart")
        val record = requireNotNull(repo.watchRecord(video("restart")))
        val binding = "snapshot-test-binding"
        assertEquals(MacCmsRepository.WatchDeletion.QUEUED, repo.removeWatchRecord(record, binding).first)
        val queued = db.readSyncOutbox().single()
        val previousDeviceGeneration = engine.credentials.generation

        try {
            db.installWatchSnapshotBaseline(7, 20, listOf(remoteProgress)) { error("interrupted during snapshot application") }
            fail("Expected snapshot application to abort")
        } catch (_: IllegalStateException) {
            assertEquals("0", db.readSyncState("generation"))
            assertEquals(queued, db.readSyncOutbox().single())
        }

        repo.database.installWatchSnapshotBaseline(7, 20, listOf(remoteProgress)) {
            repo.applyRemoteSyncEnvelopes(listOf(remoteProgress), "snapshot-test-device", isSnapshot = true)
        }
        assertEquals(7L, db.readSyncOutbox().single().generation)
        assertEquals(previousDeviceGeneration, engine.credentials.generation)

        db.close()
        repo.database.close()
        db = CineoDatabase(context)
        repo = MacCmsRepository(context)
        engine = HubSyncEngine(context, repo, TmdbSettingsStore(context))
        engine.rebuildSnapshot(SyncTrigger.MANUAL_PULL) { known, _, _, _ ->
            assertEquals(previousDeviceGeneration, known)
            page(listOf(remoteProgress), generation = 8)
        }
        val newBaseline = db.readSyncState("baseline_at").toLong()
        val available = db.readSyncOutbox(Int.MAX_VALUE, engine.credentials.generation, newBaseline).single()
        assertEquals(8L, available.generation)
        assertEquals(queued.updatedAt, available.updatedAt)
        assertTrue(isVerifiedHistoryDeletion(available))
        assertNull(repo.watchRecord(video("restart")))
    }

    @Test fun ambiguousHistoryIsPreservedAndDoesNotBlockUnrelatedDeletion() {
        save("legacy")
        val legacy = requireNotNull(repo.watchRecord(video("legacy")))
        db.clearSyncOutbox()
        db.enqueueSyncEnvelope("history", key("legacy"), legacy.updatedAt, true, null)
        save("verified")
        val verified = requireNotNull(repo.watchRecord(video("verified")))

        assertEquals(MacCmsRepository.WatchDeletion.UNVERIFIED, repo.removeWatchRecord(legacy, "snapshot-test-binding").first)
        assertEquals(legacy, repo.watchRecord(legacy.video))
        assertEquals(MacCmsRepository.WatchDeletion.QUEUED, repo.removeWatchRecord(verified, "snapshot-test-binding").first)
        val (safe, held) = partitionWatchOutbox(db.readSyncOutbox())
        assertEquals(listOf(key("verified")), safe.map { it.key })
        assertEquals(listOf(key("legacy")), held.map { it.key })
    }

    @Test fun sqliteReconcileDeletesConfirmedButPreservesPendingLegacyAndOrbit() = runBlocking {
        val confirmed = save("confirmed")
        assertEquals("2026", confirmed.payload?.get("year"))
        assertEquals("剧集", confirmed.payload?.get("category"))
        val metadata = confirmed.payload?.get("video") as Map<*, *>
        assertEquals("2026", metadata["year"])
        assertEquals("剧集", metadata["category"])
        repo.recordConfirmedWatch(listOf(confirmed))
        db.clearSyncOutbox()
        val pending = save("pending")
        save("legacy")
        db.removeSyncOutbox(listOf(requireNotNull(db.readSyncOutboxItem("progress", "${key("legacy")}:A:0"))))
        val orbit = OrbitWatchHistory(context)
        fun orbitSelection(config: String) = OrbitWatchSelection(
            config, "channel", OrbitVideoItem("42", "Orbit 视频", "简介", "", JSONObject()),
            OrbitEpisodeItem("episode", "第 1 集", JSONObject()))
        orbit.save(orbitSelection("plugin-a"), 15_000, 60_000)
        orbit.save(orbitSelection("plugin-b"), 25_000, 60_000)
        assertEquals(15_000L, orbit.entries("plugin-a").single().positionMs)
        assertEquals(25_000L, orbit.entries("plugin-b").single().positionMs)
        engine.rebuildSnapshot(SyncTrigger.MANUAL_PULL) { _, _, _, _ -> page() }
        assertEquals(0, count("watch_history", "video_id=?", arrayOf(video("confirmed").id)))
        assertEquals(0, count("episode_progress", "video_id=?", arrayOf(video("confirmed").id)))
        assertEquals(1, count("watch_history", "video_id=?", arrayOf(video("pending").id)))
        assertNotNull(db.readSyncOutboxItem("progress", pending.key))
        assertEquals(1, count("watch_history", "video_id=?", arrayOf(video("legacy").id)))
        assertEquals(15_000L, orbit.entries("plugin-a").single().positionMs)
        assertEquals(25_000L, orbit.entries("plugin-b").single().positionMs)
        assertTrue(repo.watchHistory().none { it.video.id.startsWith("orbit:") })
        assertTrue(db.readSyncState("watch_snapshot_hold:${key("legacy")}").isNotBlank())
        repo.enqueueLocalSyncSnapshot()
        assertNull(db.readSyncOutboxItem("progress", "${key("legacy")}:A:0"))
        assertTrue(db.readSyncOutbox(Int.MAX_VALUE).none { it.key.contains("orbit:") })
    }

    @Test fun interruptedSecondPageRestartsAtFirstWithoutEarlyDelete() = runBlocking {
        val confirmed = save("42")
        repo.recordConfirmedWatch(listOf(confirmed))
        db.clearSyncOutbox()
        val cursors = mutableListOf<Long>()
        engine.rebuildSnapshot(SyncTrigger.MANUAL_PULL) { _, cursor, _, _ ->
            cursors += cursor
            assertEquals(1, count("watch_history", "video_id=?", arrayOf(video("42").id)))
            when (cursors.size) {
                1 -> page(next = 5, more = true)
                2 -> invalidated()
                else -> page()
            }
        }
        assertEquals(listOf(0L, 5L, 0L), cursors)
        assertEquals(0, count("watch_history", "video_id=?", arrayOf(video("42").id)))
    }

    @Test fun syncSnapshotThenServerDeletionRebuildRemovesPreviouslyConfirmed() = runBlocking {
        val local = save("episode")
        db.clearSyncOutbox()
        engine.rebuildSnapshot(SyncTrigger.MANUAL_PULL) { _, _, _, _ -> page(listOf(local)) }
        assertEquals(1, count("watch_history", "video_id=?", arrayOf(video("episode").id)))
        assertEquals(local.updatedAt.toString(), db.readSyncState("watch_confirmed:${key("episode")}"))
        engine.rebuildSnapshot(SyncTrigger.MANUAL_PULL) { _, _, _, _ -> page() }
        assertEquals(0, count("watch_history", "video_id=?", arrayOf(video("episode").id)))
        assertEquals(0, count("episode_progress", "video_id=?", arrayOf(video("episode").id)))
    }
    @Test fun repeatedFailureNeverAppliesPartialSnapshot() = runBlocking {
        val confirmed = save("failed")
        repo.recordConfirmedWatch(listOf(confirmed))
        db.clearSyncOutbox()
        val cursors = mutableListOf<Long>()
        try {
            engine.rebuildSnapshot(SyncTrigger.MANUAL_PULL) { _, cursor, _, _ ->
                cursors += cursor
                if (cursor == 0L) page(next = 5, more = true) else invalidated()
            }
            fail("rebuild must fail after three invalidated attempts")
        } catch (error: HubApiException) {
            assertEquals(HubFailure.ResyncRequired, error.failure)
        }
        assertEquals(listOf(0L, 5L, 0L, 5L, 0L, 5L), cursors)
        assertEquals(1, count("watch_history", "video_id=?", arrayOf(video("failed").id)))
        assertEquals(1, count("episode_progress", "video_id=?", arrayOf(video("failed").id)))
    }

    @Test fun pendingNewerProgressProtectsPreviouslyConfirmedHistory() = runBlocking {
        val confirmed = save("changed")
        repo.recordConfirmedWatch(listOf(confirmed))
        db.clearSyncOutbox()
        android.os.SystemClock.sleep(5)
        val newer = save("changed")
        assertTrue(newer.updatedAt > confirmed.updatedAt)
        engine.rebuildSnapshot(SyncTrigger.MANUAL_PULL) { _, _, _, _ -> page() }
        assertEquals(1, count("watch_history", "video_id=?", arrayOf(video("changed").id)))
        assertEquals(1, count("episode_progress", "video_id=?", arrayOf(video("changed").id)))
        assertNotNull(db.readSyncOutboxItem("progress", newer.key))
        assertTrue(db.readSyncState("watch_snapshot_hold:${key("changed")}").isNotBlank())
    }

}

class WatchDeleteScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun cancelKeepsWatchRecordAndConfirmationRemovesIt() {
        val context = IsolatedDatabaseContext(
            InstrumentationRegistry.getInstrumentation().targetContext, "watch-delete-${UUID.randomUUID()}"
        )
        val repo = MacCmsRepository(context)
        val source = VideoSource("source", "Test", "https://isolation.example.test/api")
        val video = RemoteVideo("source:42", source.id, source.name, "42", "测试影片", "电影", "2026", "", "", "")
        repo.saveSource(source)
        repo.saveWatchProgress(video, "A", PlaybackEpisode("第 1 集", "https://isolation.example.test/1", 0), 12_000, 90_000)
        compose.setContent {
            val entry = remember { FocusRequester() }
            val menu = remember { FocusRequester() }
            Box {
                Box(Modifier.focusRequester(menu).focusable())
                LocalVideoListScreen(
                    repository = repo, section = "继续观看", dataRevision = 0,
                    entryFocusRequester = entry, menuFocusRequester = menu, onOpenDetail = { _, _ -> },
                    onResume = {}, onDeleteRecord = { repo.removeWatchRecord(it, null).first }
                )
            }
            LaunchedEffect(Unit) { entry.requestFocus() }
        }
        val delete = compose.onNodeWithTag("watch-delete-${video.id}")
        delete.performClick()
        compose.onNodeWithText("取消").assertIsFocused().performClick()
        delete.assertIsDisplayed().performClick()
        compose.onNodeWithTag("watch-delete-confirm").performClick()
        compose.onNodeWithText("还没有继续观看的影片").assertIsDisplayed()
        assertNull(repo.watchRecord(video))
        context.deleteDatabase("cineo_tv.db")
    }
}
