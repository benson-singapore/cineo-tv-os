package com.nova.tv

import org.junit.Assert.*
import org.junit.Test

class ReleaseUpdateTest {
    @Test fun comparesNumericVersionComponents() {
        assertTrue(isNewerRelease("v0.1.10", "0.1.2"))
        assertTrue(isNewerRelease("v1.0.0", "0.9.99"))
        assertFalse(isNewerRelease("v0.1.2", "0.1.2"))
        assertFalse(isNewerRelease("v0.1.1", "0.1.2"))
        assertFalse(isNewerRelease("v0.2.0-rc1", "0.1.2"))
        assertFalse(isNewerRelease("invalid", "0.1.2"))
    }

    @Test fun buildsDirectApkUrlOnlyFromAValidVersionTag() {
        assertEquals(
            "https://github.com/benson-singapore/cineo-tv-os/releases/download/v0.2.2/CineoTV-v0.2.2.apk",
            releaseApkDownloadUrl("v0.2.2")
        )
        assertEquals(
            "https://github.com/benson-singapore/cineo-tv-os/releases/download/v0.2.2/CineoTV-v0.2.2.apk",
            releaseApkDownloadUrl("0.2.2")
        )
        assertNull(releaseApkDownloadUrl("v0.2.2/../../other"))
    }
}
