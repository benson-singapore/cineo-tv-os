package com.nova.tv

import org.junit.Assert.assertEquals
import org.junit.Test

class ResumeHeroTest {
    private val video = RemoteVideo("site:1", "site", "站点", "1", "影片", "剧集", "2026", "", "", "")
    private val episode = PlaybackEpisode("第50集", "https://example.test/50", 49)

    @Test fun homeHeroAlwaysSaysContinueWhenThereIsAHistoryEvenIfFinished() {
        assertEquals("查看详情", homeHeroPrimaryLabel(null))
        assertEquals("继续播放", homeHeroPrimaryLabel(WatchRecord(video, "A", episode, 60_000, 120_000, 1)))
        assertEquals("继续播放", homeHeroPrimaryLabel(WatchRecord(video, "A", episode, 119_000, 120_000, 1)))
    }

    @Test fun finishedRecordResumesFromZeroOfTheSavedEpisode() {
        val finished = WatchRecord(video, "A", episode, 119_000, 120_000, 1)
        assertEquals(true, finished.isComplete)
        assertEquals(0L, resumeStartPositionMs(finished))
        assertEquals(episode, finished.episode)
    }

    @Test fun huangguoSeasonRecordLoadsItsOwnSeasonDirectly() {
        val season = RemoteVideo("huangguo:S2", HUANGGUO_SOURCE_ID, "红果", "S2", "剧", "剧集", "2026", "", "", "")
        val line = savedSeasonLine(season, "第二季")
        assertEquals("S2", line?.seriesId)
        assertEquals("第二季", line?.name)
        assertEquals(null, savedSeasonLine(season.copy(remoteId = ""), "第二季"))
        assertEquals(null, savedSeasonLine(season.copy(sourceId = "site"), "第二季"))
    }

    @Test fun unfinishedRecordResumesFromSavedPosition() {
        val midway = WatchRecord(video, "A", episode, 60_000, 120_000, 1)
        assertEquals(60_000L, resumeStartPositionMs(midway))
    }

    @Test fun shortEpisodesAreNotMarkedCompleteAtTheOldFortyFiveSecondCutoff() {
        assertEquals(false, isWatchRecordComplete(45_000, 90_000))
        assertEquals(false, isWatchRecordComplete(85_499, 90_000))
        assertEquals(true, isWatchRecordComplete(85_500, 90_000))
    }

    @Test fun longVideosKeepTheFortyFiveSecondCompletionWindow() {
        val durationMs = 2 * 60 * 60 * 1_000L
        assertEquals(false, isWatchRecordComplete(durationMs - 45_001, durationMs))
        assertEquals(true, isWatchRecordComplete(durationMs - 45_000, durationMs))
    }

    @Test fun invalidDurationDoesNotMarkARecordComplete() {
        assertEquals(false, isWatchRecordComplete(100_000, 0))
        assertEquals(false, isWatchRecordComplete(100_000, -1))
    }
}
