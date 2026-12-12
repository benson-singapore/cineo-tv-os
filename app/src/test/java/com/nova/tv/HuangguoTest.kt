package com.nova.tv

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class HuangguoTest {
    @Test fun addressIsNormalizedAndUnsafeValuesRejected() {
        assertEquals("https://example.com", normalizeHuangguoBaseUrl(" https://example.com/api/v1/ "))
        assertNull(normalizeHuangguoBaseUrl("example.com"))
        assertNull(normalizeHuangguoBaseUrl("https://example.com?key=1"))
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
}
