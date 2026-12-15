package com.nova.tv

import org.junit.Assert.assertEquals
import org.junit.Test

class OrbitCoverMetadataTest {
    @Test fun extractsAndFormatsBothValues() {
        assertEquals(OrbitCoverMetadata("8.6 分", "6 集"), orbitCoverMetadata("aihuangdou", "评分 8.6 分 · 更新中 · 6集 · 简介"))
    }
    @Test fun yellowFruitItemKeyShowsProvidedRatingAndEpisodeCount() {
        val content = "评分 8.5 分 · 更新中 · 6集"
        val expected = OrbitCoverMetadata("8.5 分", "6 集")
        assertEquals(expected, orbitCoverMetadata("huangguoai", content))
        assertEquals(expected, orbitCoverMetadata("other", content, "huangguoai:latest:15326"))
        assertEquals(OrbitCoverMetadata(null, null), orbitCoverMetadata("other", content, "huangguoaix:latest:15326"))
    }
    @Test fun missingAndInvalidFieldsAreNotInvented() {
        assertEquals(OrbitCoverMetadata(null, "6 集"), orbitCoverMetadata("aihuangdou", "评分 12.1 分 · 更新中 · 6集 · 简介"))
        assertEquals(OrbitCoverMetadata("10 分", null), orbitCoverMetadata("aihuangdou", "评分 10 分 · 0集"))
        assertEquals(OrbitCoverMetadata(null, null), orbitCoverMetadata("aihuangdou", null))
        assertEquals(OrbitCoverMetadata(null, "6 集"), orbitCoverMetadata("aihuangdou", "评分 无 · 更新中 · 6集"))
        assertEquals(OrbitCoverMetadata(null, null), orbitCoverMetadata("aihuangdou", "简介提到评分 8.6 分 · 6集"))
    }
    @Test fun pluginIsolationAndIndividualLabels() {
        val content = "评分 8.6 分 · 6集"
        assertEquals(OrbitCoverMetadata(null, null), orbitCoverMetadata("other", content))
        assertEquals(OrbitCoverMetadata(null, null), orbitCoverMetadata(null, content))
        assertEquals(OrbitCoverMetadata("8.6 分", null), orbitCoverMetadata("aihuangdou", "评分 8.6 分"))
        assertEquals(OrbitCoverMetadata(null, "6 集"), orbitCoverMetadata("aihuangdou", "6集"))
    }
    @Test fun jableSummaryShowsDurationViewsAndLikes() {
        val summary = "时长 2:31:24 · 观看 8881 · 喜欢 66"
        assertEquals(OrbitCoverMetadata(null, null, "2:31:24", "观看 8881", "喜欢 66"),
            orbitCardMetadata("jable", null, "jable:latest:mfyd-226", summary))
        assertEquals(OrbitCoverMetadata(null, null, "2:00:55", "观看 31390", "喜欢 143"),
            orbitCardMetadata(null, null, "jable:latest:mfyd-224", "时长 2:00:55 · 观看 31390 · 喜欢 143"))
    }
    @Test fun jableStatsAreIsolatedAndNotInvented() {
        val summary = "时长 2:31:24 · 观看 8881 · 喜欢 66"
        assertEquals(OrbitCoverMetadata(null, null), orbitJableStats("other", "other:latest:1", summary))
        assertEquals(OrbitCoverMetadata(null, null), orbitJableStats("jable", "jable:latest:1", null))
        assertEquals(OrbitCoverMetadata(null, null, null, null, "喜欢 66"), orbitJableStats("jable", null, "喜欢 66 · 简介提到时长 1:00:00"))
        assertEquals(OrbitCoverMetadata(null, null, null, null, null), orbitJableStats("jable", null, "时长 abc · 观看 x"))
    }
    @Test fun ninetyOneDramaSummaryShowsRatingAndEpisodes() {
        assertEquals(OrbitCoverMetadata("8.3 分", "3 集"),
            orbitCardMetadata(null, null, "91crdj:duanju:duanju~15603-meihuoxiangji", "更新中 · 3集 · ★8.3 · 成人短剧 · 4万热度"))
        assertEquals(OrbitCoverMetadata("9.3 分", "3 集"),
            orbitCardMetadata("91crdj", null, "91crdj:duanju:duanju~15633-bashangqixia", "更新中 · 3集 · ★9.3 · 成人短剧 · 5万热度"))
    }
    @Test fun ninetyOneDramaIsIsolatedAndNotInvented() {
        val summary = "更新中 · 3集 · ★8.3 · 成人短剧"
        assertEquals(OrbitCoverMetadata(null, null), orbit91DramaMetadata("other", "other:duanju:1", summary))
        assertEquals(OrbitCoverMetadata(null, null), orbit91DramaMetadata("91crdj", "91crdj:duanju:1", null))
        assertEquals(OrbitCoverMetadata(null, "3 集"), orbit91DramaMetadata("91crdj", null, "更新中 · 3集 · ★99 · 成人短剧"))
        assertEquals(OrbitCoverMetadata(null, null), orbit91DramaMetadata("91crdj", null, "成人短剧 · 4万热度"))
    }
    @Test fun jablePreviewUsesOnlyHttpsPreviewUrl() {
        val raw = org.json.JSONObject("""{"preview_url":"https://assets-cdn.jable.tv/contents/videos_screenshots/64000/64017/64017_preview.mp4"}""")
        assertEquals("https://assets-cdn.jable.tv/contents/videos_screenshots/64000/64017/64017_preview.mp4",
            orbitPreviewUrl("jable", "jable:latest:mfyd-226", raw))
        assertEquals(null, orbitPreviewUrl("other", "other:latest:mfyd-226", raw))
        assertEquals(null, orbitPreviewUrl("jable", "jable:latest:mfyd-226", org.json.JSONObject("""{"preview_url":"http://example.invalid/a.mp4"}""")))
        assertEquals(null, orbitPreviewUrl("jable", "jable:latest:mfyd-226", org.json.JSONObject("{}")))
    }
}
