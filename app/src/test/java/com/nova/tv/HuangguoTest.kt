package com.nova.tv

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HuangguoTest {
    @Test fun addressIsNormalizedAndUnsafeValuesRejected() {
        assertEquals("https://example.com", normalizeHuangguoBaseUrl(" https://example.com/api/v1/ "))
        assertNull(normalizeHuangguoBaseUrl("example.com"))
        assertNull(normalizeHuangguoBaseUrl("https://example.com?key=1"))
    }

    private val ladder = listOf(
        HuangguoQuality("480p", "u480"),
        HuangguoQuality("1080p", "u1080"),
        HuangguoQuality("720p", "u720")
    )

    @Test fun recognisedResolutionsAreOrderedHighestFirstWhateverTheDefault() {
        assertEquals(listOf("1080p", "720p", "480p"), orderHuangguoQualities(ladder, "720p").map { it.name })
        assertEquals(listOf("1080p", "720p", "480p"), orderHuangguoQualities(ladder, "missing").map { it.name })
    }

    @Test fun unknownLabelsFollowAndAreNeverRankedByGuess() {
        val mixed = listOf(HuangguoQuality("HD", "uhd"), HuangguoQuality("720p", "u720"), HuangguoQuality("4K", "u4k"))
        assertEquals(listOf("720p", "HD", "4K"), orderHuangguoQualities(mixed, "HD").map { it.name })
        assertNull(huangguoHeight("4K"))
        assertNull(huangguoHeight("720"))
        assertEquals(720, huangguoHeight("720P"))
    }

    @Test fun noRecognisedLabelsKeepTheServiceDefaultFirst() {
        // The player always receives the ordered list, so the service default is first.
        val unknown = orderHuangguoQualities(listOf(HuangguoQuality("SD", "usd"), HuangguoQuality("HD", "uhd")), "HD")
        assertEquals(listOf("HD", "SD"), unknown.map { it.name })
        assertEquals("usd", chooseHuangguoQuality(unknown, "SD").url)
        assertEquals("uhd", chooseHuangguoQuality(unknown, null).url)
    }

    @Test fun withoutAPickTheHighestAvailableIsPlayed() {
        assertEquals("u1080", chooseHuangguoQuality(ladder, null).url)
        assertEquals("u1080", chooseHuangguoQuality(ladder, "4K").url)
    }

    @Test fun anExactPickWins() {
        assertEquals("u480", chooseHuangguoQuality(ladder, "480p").url)
    }

    @Test fun aMissingPickFallsBackToTheClosestLowerThenHigher() {
        // 1440p is not offered: the closest lower one is 1080p.
        assertEquals("u1080", chooseHuangguoQuality(ladder, "1440p").url)
        // 360p is below every offer: the closest higher one, 480p.
        assertEquals("u480", chooseHuangguoQuality(ladder, "360p").url)
        // 720p pick on an episode that only has 480p and 1080p: 480p is the closest lower.
        val sparse = listOf(HuangguoQuality("480p", "u480"), HuangguoQuality("1080p", "u1080"))
        assertEquals("u480", chooseHuangguoQuality(sparse, "720p").url)
        // 240p pick on an episode with 480p and 1080p only: nothing lower, so 480p.
        assertEquals("u480", chooseHuangguoQuality(sparse, "240p").url)
    }

    @Test fun aPickThatCannotBeComparedFallsBackToTheHighest() {
        assertEquals("u1080", chooseHuangguoQuality(ladder, "HD").url)
    }

    @Test fun picksAreKeptPerSeriesOnlyAndCanBeCleared() {
        HuangguoPlaybackQuality.choose("series-a", "480p")
        assertEquals("480p", HuangguoPlaybackQuality.preferred("series-a"))
        assertNull(HuangguoPlaybackQuality.preferred("series-b"))
        HuangguoPlaybackQuality.choose("series-a", null)
        assertNull(HuangguoPlaybackQuality.preferred("series-a"))
    }

    @Test fun aSeriesPickCarriesAcrossEpisodesThatOfferIt() {
        HuangguoPlaybackQuality.choose("series-c", "480p")
        val episodeOne = ladder
        val episodeTwo = listOf(HuangguoQuality("480p", "e2-480"), HuangguoQuality("1080p", "e2-1080"))
        assertEquals("u480", chooseHuangguoQuality(episodeOne, HuangguoPlaybackQuality.preferred("series-c")).url)
        assertEquals("e2-480", chooseHuangguoQuality(episodeTwo, HuangguoPlaybackQuality.preferred("series-c")).url)
        HuangguoPlaybackQuality.choose("series-c", null)
    }

    @Test fun pageKeepsLargeIdsAndStopsWithoutMore() {
        val json = """{"items":[{"id":"7712756416481610777","title":"示例","episodeCount":2}],"cursor":"2","hasMore":true}"""
        val page = huangguoPage(JSONObject(json))
        assertEquals("7712756416481610777", page.videos.single().remoteId)
        assertEquals("全2集", page.videos.single().episodeBadge)
        assertEquals("2", page.cursor)
        assertNull(huangguoPage(JSONObject(json.replace("true", "false"))).cursor)
    }

    @Test fun seasonsTolerateMissingDataAndKeepEachSeasonId() {
        assertEquals(emptyList<HuangguoSeason>(), huangguoSeasons("null"))
        assertEquals(emptyList<HuangguoSeason>(), huangguoSeasons("[]"))
        assertEquals(emptyList<HuangguoSeason>(), huangguoSeasons("{\"items\":[]}"))
        val seasons = huangguoSeasons("""[{"seriesId":"s1","label":"第1季","title":"一"},""" +
            """{"seriesId":"s2","label":"","title":"第二季","upcoming":true},{"seriesId":""}]""")
        assertEquals(listOf("s1", "s2"), seasons.map { it.seriesId })
        assertEquals(listOf("第1季", "第二季"), seasons.map { it.displayName })
        assertEquals(true, seasons.last().upcoming)
    }

    @Test fun episodesUseStableReferencesAndZeroBasedSyncIndex() {
        val episodes = huangguoEpisodes("10", JSONArray("""[{"videoId":"22","index":2},{"videoId":"21","index":1}]"""))
        assertEquals(listOf(0, 1), episodes.map { it.lineEpisodeIndex })
        assertEquals("huangguo://10/21", episodes.first().url)
        assertEquals("10" to "21", huangguoEpisodeIds(episodes.first().url))
        assertNull(huangguoEpisodeIds("https://example.com/a.mp4"))
    }

    @Test fun hubRecordResolvesBackToTheShortDramaSource() {
        val source = VideoSource(HUANGGUO_SOURCE_ID, HUANGGUO_NAME, "https://example.com")
        val payload = JSONObject().put("source_api", source.api).put("title", "示例")
        val (video, _) = decodeHubVideo("${hubSourceKey(source.api)}:10", payload, listOf(source))!!
        assertEquals("huangguo:10", video.id)
    }

    @Test fun hubFieldSeparatesMissingNullAndValue() {
        assertEquals(HuangguoCloudUpdate.Keep, huangguoCloudUpdate(JSONObject("""{"tmdb_key":null}""")))
        assertEquals(HuangguoCloudUpdate.Remove, huangguoCloudUpdate(JSONObject("""{"huangguo":null}""")))
        assertEquals(HuangguoCloudUpdate.Replace(HuangguoConfig("https://example.com", "k")),
            huangguoCloudUpdate(JSONObject("""{"huangguo":{"base_url":"https://example.com/api/v1/","api_key":" k "}}""")))
    }

    @Test fun malformedHubValueThrowsWithoutEchoingIt() {
        listOf(""""text"""", "{}", """{"base_url":"ftp://x","api_key":"secret"}""",
            """{"base_url":"https://example.com","api_key":null}""").forEach { value ->
            val error = runCatching { huangguoCloudUpdate(JSONObject("""{"huangguo":$value}""")) }.exceptionOrNull()
            assertEquals("Hub 下发的红果短剧配置无效", error?.message)
        }
    }

    @Test fun apiKeyIsRedactedFromFailureMessages() {
        listOf("api_key=secret", """{"api_key":"secret"}""", "api_key: 'secret'").forEach {
            assertFalse(safeFailureMessage(it).contains("secret"))
        }
    }

    @Test fun skipsLockedEpisodes() {
        val items = org.json.JSONArray(
            """[{"videoId":"1","index":1},{"videoId":"2","index":2,"locked":true},{"videoId":"3","index":3,"locked":false}]"""
        )
        assertEquals(listOf(0, 2), huangguoEpisodes("s", items).map { it.lineEpisodeIndex })
    }

    @Test fun retriesBadGatewayOnlyOnce() {
        var calls = 0
        assertEquals(200, retryOnBadGateway { (if (++calls == 1) 502 else 200) to "" }.first)
        assertEquals(2, calls)
        calls = 0
        assertEquals(502, retryOnBadGateway { calls++; 502 to "" }.first)
        assertEquals(2, calls)
        calls = 0
        retryOnBadGateway { calls++; 401 to "" }
        assertEquals(1, calls)
    }

    @Test fun renewsAStaleMediaAddressOnce() {
        var address = 0
        var discarded = 0
        val opened = openWithFreshAddress(
            resolve = { ++address },
            open = { if (it == 1) throw java.io.IOException("404") else it.toLong() },
            isStale = { true }, discard = { discarded++ }
        )
        assertEquals(2L, opened)
        assertEquals(1, discarded)
        var attempts = 0
        org.junit.Assert.assertThrows(java.io.IOException::class.java) {
            openWithFreshAddress({ 1 }, { attempts++; throw java.io.IOException("403") }, { false }, {})
        }
        assertEquals(1, attempts)
        assertEquals(listOf(true, true, true, false, false), listOf(404, 410, 502, 403, 401).map(::isStaleMediaStatus))
    }

    @Test fun dropsCursorsWhenTheAddressChanges() {
        val cursors = HuangguoCursors()
        cursors.put("https://a.test", null, 2, "next")
        assertEquals("next", cursors.get("https://a.test", null, 2))
        assertEquals(null, cursors.get("https://b.test", null, 2))
        assertEquals(null, cursors.get("https://a.test", null, 2))
    }

    private fun recordItem(entity: String, key: String, deleted: Boolean = false) =
        org.json.JSONObject().put("entity", entity).put("key", key).put("updated_at", 1)
            .put("deleted", deleted).put("payload", org.json.JSONObject())

    @Test fun backfillPagesReadOnlyRecordsAndKeepsOnlyThisSource() {
        val cursors = mutableListOf<Long>()
        val records = fetchSourceRecords("hg") { cursor ->
            cursors += cursor
            val items = JSONArray()
            if (cursor == 0L) items.put(recordItem("history", "hg:1")).put(recordItem("history", "other:1"))
                .put(recordItem("site", "hg")).put(recordItem("history", "hg:9", deleted = true))
            else items.put(recordItem("favorite", "hg:2")).put(recordItem("progress", "hg:1:line:0"))
            JSONObject().put("items", items).put("next_seq", if (cursor == 0L) 3 else 5)
                .put("has_more", cursor == 0L)
        }
        assertEquals(listOf("hg:1", "hg:2", "hg:1:line:0"), records?.map { it.key })
        assertEquals(listOf(0L, 3L), cursors)
    }

    @Test fun backfillSkipsWhenOldHubHasNoRecordsEndpoint() {
        var calls = 0
        // The lambda answers null for a 404: no retry, no rebuild, and the caller writes no marker.
        val records = fetchSourceRecords("hg") { calls++; null }
        assertNull(records)
        assertEquals(1, calls)
    }

    @Test fun backfillStopsWithoutCursorWhenNoMorePages() {
        val records = fetchSourceRecords("hg") { JSONObject().put("items", JSONArray()).put("has_more", false) }
        assertEquals(emptyList<Any>(), records)
    }

    @Test fun rankBoardIdsRoundTripAndRejectGenres() {
        assertEquals("rank:all:ranklist_hot_sc", rankCategoryId("all", "ranklist_hot_sc"))
        assertEquals("all" to "ranklist_hot_sc", parseRankCategoryId("rank:all:ranklist_hot_sc"))
        assertNull(parseRankCategoryId("genre-real-person"))
        assertNull(parseRankCategoryId("rank::sub"))
        assertNull(parseRankCategoryId("rank:all:"))
    }

    @Test fun rankTabsAreOnlyMangaRealAndAi() {
        val panel = JSONArray(
            """[
              {"id":"all","name":"短剧榜","subs":[{"id":"ranklist_hot_sc","name":"热播榜","panel":[]}]},
              {"id":"comic","name":"漫剧榜","subs":[{"id":"hot","name":"热播榜","panel":[]}]},
              {"id":"real","name":"真人剧榜","subs":[{"id":"hot2","name":"热播榜","panel":[]}]},
              {"id":"ai","name":"AI剧榜","subs":[{"id":"p","name":"热播榜","panel":[{"id":"x"}]},{"id":"hot3","name":"热播榜","panel":[]}]}
            ]"""
        )
        val tabs = rankBoardsFrom(panel)
        assertEquals(listOf("排行榜·漫剧", "排行榜·真人剧", "排行榜·AI剧"), tabs.map { it.name })
        assertEquals(listOf("rank:comic:hot", "rank:real:hot2", "rank:ai:hot3"), tabs.map { it.id })
    }

    @Test fun seasonsOfOneSeriesWithTheSameTitleKeepSeparateHistory() {
        fun season(id: String) = RemoteVideo(
            id = "$HUANGGUO_SOURCE_ID:$id", sourceId = HUANGGUO_SOURCE_ID, sourceName = "红果短剧",
            remoteId = id, title = "同名剧", category = "短剧", year = "", description = "",
            posterUrl = "", rating = ""
        )
        val first = season("100")
        val second = season("200")
        assertFalse(sameHistoryVideo(first, second))
        assertTrue(sameHistoryVideo(first, first.copy()))
    }

    @Test fun choosingAnotherSeasonRecordsProgressUnderThatSeason() {
        val series = RemoteVideo(
            id = "$HUANGGUO_SOURCE_ID:100", sourceId = HUANGGUO_SOURCE_ID, sourceName = "红果短剧",
            remoteId = "100", title = "同名剧", category = "短剧", year = "", description = "",
            posterUrl = "", rating = ""
        )
        val second = huangguoSeasonVideo(series, PlaybackLine("第二季", emptyList(), seriesId = "200"))
        assertEquals("$HUANGGUO_SOURCE_ID:200", second.id)
        assertEquals("200", second.remoteId)
        assertEquals("同名剧", second.title)
        // Playing back to the first season is recorded under that season again, not the second.
        val back = huangguoSeasonVideo(second, PlaybackLine("第一季", emptyList(), seriesId = "100"))
        assertEquals("$HUANGGUO_SOURCE_ID:100", back.id)
        // Without a season id, the video is unchanged; so is any non-红果 video.
        assertEquals(series, huangguoSeasonVideo(series, PlaybackLine("无季", emptyList())))
        val plain = series.copy(id = "maccms:9", sourceId = "maccms", remoteId = "9")
        assertEquals(plain, huangguoSeasonVideo(plain, PlaybackLine("线路", emptyList(), seriesId = "200")))
    }

    @Test fun unusableEntriesAreSkippedAndOrderedHighestFirst() {
        val info = JSONObject("""{"default":"720p","qualities":[{"name":"480p","url":"/m/480"},{"name":"","url":"/x"},{"name":"1080p","url":"/m/1080"},{"name":"720p"},{"name":"4K","url":"/m/4k"}]}""")
        val parsed = parseHuangguoQualities(info, "https://example.com/api")
        assertEquals(listOf("1080p", "480p", "4K"), parsed.map { it.name })
        assertEquals("https://example.com/m/1080", parsed.first().url)
    }

    // Shape of a play response as the user reported it (no key, no host): four H.264 renditions.
    @Test fun reportedPlayResponseYieldsEveryRenditionHighestFirst() {
        val info = JSONObject("""{"default":"720p","duration":207.169,"expiresAt":"2026-12-13T12:47:34Z",
            "qualities":[
              {"codec":"h264","height":360,"name":"360p","url":"/api/v1/cenc/NXRN","width":640},
              {"codec":"h264","height":720,"name":"720p","url":"/api/v1/cenc/_8fd","width":1280},
              {"codec":"h264","height":540,"name":"540p","url":"/api/v1/cenc/2eh3","width":960},
              {"codec":"h264","height":480,"name":"480p","url":"/api/v1/cenc/lMOQ","width":854}],
            "videoId":"7705809687681190936"}""")
        val parsed = parseHuangguoQualities(info, "https://example.com")
        assertEquals(listOf("720p", "540p", "480p", "360p"), parsed.map { it.name })
        assertEquals("https://example.com/api/v1/cenc/_8fd", parsed.first().url)
        assertEquals(4, (loadHuangguoQualityStatus { parsed } as HuangguoQualityStatus.Ready).qualities.size)
        assertEquals("720p", chooseHuangguoQuality(parsed, null).name)
    }

    @Test fun noUsableEntryIsAnErrorNotAGuess() {
        val none = JSONObject("""{"qualities":[{"name":"","url":"/x"},{"name":"720p"}]}""")
        assertTrue(runCatching { parseHuangguoQualities(none, "https://example.com") }.isFailure)
        assertTrue(runCatching { parseHuangguoQualities(JSONObject("{}"), "https://example.com") }.isFailure)
    }

    @Test fun statusReportsMultipleSingleFailedAndRetriedLoads() {
        val multi = loadHuangguoQualityStatus { ladder }
        assertEquals(3, (multi as HuangguoQualityStatus.Ready).qualities.size)
        val single = loadHuangguoQualityStatus { listOf(HuangguoQuality("720p", "u720")) }
        assertEquals(1, (single as HuangguoQualityStatus.Ready).qualities.size)
        var calls = 0
        val load: () -> List<HuangguoQuality> = {
            calls++
            if (calls == 1) throw java.io.IOException("红果短剧服务异常（HTTP 500）")
            ladder
        }
        assertEquals(HuangguoQualityStatus.Failed("红果短剧服务异常（HTTP 500）"), loadHuangguoQualityStatus(load))
        // The retry runs the same load again and succeeds; the failure leaves no state behind.
        assertEquals(3, (loadHuangguoQualityStatus(load) as HuangguoQualityStatus.Ready).qualities.size)
        assertEquals(2, calls)
    }

    @Test fun retryStartsOnlyFromAFailedLoadAndShowsLoadingAtOnce() {
        assertEquals(HuangguoQualityStatus.Loading, retryHuangguoQualityStatus(HuangguoQualityStatus.Failed("x")))
        // A tap while a load is running (or after it succeeded) starts no request.
        assertNull(retryHuangguoQualityStatus(HuangguoQualityStatus.Loading))
        assertNull(retryHuangguoQualityStatus(HuangguoQualityStatus.Ready(ladder)))
    }

    @Test fun focusHandoffBelongsOnlyToTheRetryThatSetIt() {
        val failed = HuangguoQualityStatus.Failed("x")
        val ready = HuangguoQualityStatus.Ready(ladder)
        // The retry's own result takes focus.
        assertTrue(shouldHandOffQualityFocus(pendingAttempt = 2, currentAttempt = 2, status = ready, viewerMovedFocus = false))
        assertTrue(shouldHandOffQualityFocus(pendingAttempt = 2, currentAttempt = 2, status = failed, viewerMovedFocus = false))
        // No mark, or a mark from an earlier attempt, never takes focus: nothing residual leaks into a later load.
        assertFalse(shouldHandOffQualityFocus(pendingAttempt = -1, currentAttempt = 0, status = ready, viewerMovedFocus = false))
        assertFalse(shouldHandOffQualityFocus(pendingAttempt = 1, currentAttempt = 2, status = ready, viewerMovedFocus = false))
        // Still loading: wait for the result.
        assertFalse(shouldHandOffQualityFocus(pendingAttempt = 2, currentAttempt = 2, status = HuangguoQualityStatus.Loading, viewerMovedFocus = false))
        // The viewer moved focus with the remote: their position wins.
        assertFalse(shouldHandOffQualityFocus(pendingAttempt = 2, currentAttempt = 2, status = ready, viewerMovedFocus = true))
    }

    @Test fun oneQualityControlStaysOnScreenWhileLoadingAndOnFailure() {
        // The control keeps focus through a retry (same place in the panel); a ready list needs none of its own.
        assertEquals("正在加载清晰度…", qualityActionLabel(HuangguoQualityStatus.Loading))
        assertEquals("重试清晰度", qualityActionLabel(HuangguoQualityStatus.Failed("x")))
        assertNull(qualityActionLabel(HuangguoQualityStatus.Ready(ladder)))
    }

    @Test fun repeatedNameKeepsOneButtonPreferringH264() {
        // Reported: four entries all named 720p (different codecs/sources). One button per name, H.264 kept.
        val info = JSONObject(
            """{"default":"720p","qualities":[
              {"name":"720p","codec":"h265","url":"/api/v1/cenc/a","height":720},
              {"name":"720p","codec":"h264","url":"/api/v1/cenc/b","height":720},
              {"name":"720p","codec":"h265","url":"/api/v1/cenc/c","height":720},
              {"name":"360p","codec":"h264","url":"/api/v1/cenc/d","height":360}]}"""
        )
        val parsed = parseHuangguoQualities(info, "https://svc.example.com")
        assertEquals(listOf("720p", "360p"), parsed.map { it.name })
        assertEquals("https://svc.example.com/api/v1/cenc/b", parsed.first().url)
    }

    @Test fun repeatedNameWithoutH264KeepsTheFirstEntry() {
        val info = JSONObject(
            """{"default":"720p","qualities":[
              {"name":"720p","codec":"hevc","url":"/api/v1/cenc/a"},
              {"name":"720p","codec":"av1","url":"/api/v1/cenc/b"}]}"""
        )
        val parsed = parseHuangguoQualities(info, "https://svc.example.com")
        assertEquals(listOf("https://svc.example.com/api/v1/cenc/a"), parsed.map { it.url })
    }

    @Test fun leftOrRightWithNoFocusChangeStillHandsFocusBack() {
        // A direction press with no target does not change focus, so no move is recorded and the result takes focus.
        val moved = viewerMovedQualityFocus(mounted = true, false, 2, 2, HuangguoQualityStatus.Loading, controlFocused = true)
        assertFalse(moved)
        assertTrue(shouldHandOffQualityFocus(2, 2, HuangguoQualityStatus.Ready(ladder), moved))
    }

    @Test fun realFocusLeavingTheControlDuringLoadIsNotPulledBack() {
        val moved = viewerMovedQualityFocus(mounted = true, false, 2, 2, HuangguoQualityStatus.Loading, controlFocused = false)
        assertTrue(moved)
        assertFalse(shouldHandOffQualityFocus(2, 2, HuangguoQualityStatus.Ready(ladder), moved))
        assertFalse(shouldHandOffQualityFocus(2, 2, HuangguoQualityStatus.Failed("x"), moved))
    }

    @Test fun returningToTheControlBeforeTheResultClearsTheMove() {
        val left = viewerMovedQualityFocus(mounted = true, false, 2, 2, HuangguoQualityStatus.Loading, controlFocused = false)
        val back = viewerMovedQualityFocus(mounted = true, left, 2, 2, HuangguoQualityStatus.Loading, controlFocused = true)
        assertFalse(back)
        assertTrue(shouldHandOffQualityFocus(2, 2, HuangguoQualityStatus.Ready(ladder), back))
    }

    @Test fun theControlLeavingTheTreeAtReadyIsNotAMove() {
        // The result removes the control; that focus loss must not be read as the viewer moving.
        val atReady = viewerMovedQualityFocus(mounted = true, false, 2, 2, HuangguoQualityStatus.Ready(ladder), controlFocused = false)
        assertFalse(atReady)
        assertTrue(shouldHandOffQualityFocus(2, 2, HuangguoQualityStatus.Ready(ladder), atReady))
    }

    @Test fun focusLossFromAControlAlreadyLeavingTheCompositionIsNotAMove() {
        // Callback delivered after the control was removed: it must not mark the viewer as moving.
        val afterRemoval = viewerMovedQualityFocus(
            mounted = false, moved = false, pendingAttempt = 2, currentAttempt = 2,
            status = HuangguoQualityStatus.Loading, controlFocused = false
        )
        assertFalse(afterRemoval)
        assertTrue(shouldHandOffQualityFocus(2, 2, HuangguoQualityStatus.Ready(ladder), afterRemoval))
    }

    @Test fun focusEventsWithoutAPendingRetryOfThisAttemptAreIgnored() {
        // No retry pending, or a mark from an earlier attempt: the move flag is left alone.
        assertFalse(viewerMovedQualityFocus(mounted = true, false, -1, 0, HuangguoQualityStatus.Loading, controlFocused = false))
        assertTrue(viewerMovedQualityFocus(mounted = true, true, -1, 0, HuangguoQualityStatus.Loading, controlFocused = true))
        assertFalse(viewerMovedQualityFocus(mounted = true, false, 1, 2, HuangguoQualityStatus.Loading, controlFocused = false))
    }

    @Test fun cancellationIsNotReportedAsAFailedLoad() {
        val cancelled = runCatching {
            loadHuangguoQualityStatus { throw kotlinx.coroutines.CancellationException("cancelled") }
        }
        assertTrue(cancelled.exceptionOrNull() is kotlinx.coroutines.CancellationException)
    }

    @Test fun episodeSwitchKeepsTheSeriesPickAndFallsBackPerEpisode() {
        HuangguoPlaybackQuality.choose("series-switch", "480p")
        try {
            val nextEpisode = listOf(HuangguoQuality("480p", "n480"), HuangguoQuality("1080p", "n1080"))
            assertEquals("n480", chooseHuangguoQuality(nextEpisode, HuangguoPlaybackQuality.preferred("series-switch")).url)
            // An episode that lacks the pick falls back to the closest resolution, as before.
            val sparse = listOf(HuangguoQuality("1080p", "s1080"))
            assertEquals("s1080", chooseHuangguoQuality(sparse, HuangguoPlaybackQuality.preferred("series-switch")).url)
        } finally {
            HuangguoPlaybackQuality.choose("series-switch", null)
        }
    }
}
