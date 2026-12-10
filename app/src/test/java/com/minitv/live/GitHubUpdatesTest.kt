package com.minitv.live

import com.minitv.live.data.GitHubUpdates.Version
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GitHubUpdatesTest {
    @Test
    fun picksNewestAndroidVersionNumerically() {
        val tags = listOf("windows-v9.0.0", "android-v1.9.9", "v2.0.0", "android-v1.10.0", "android-v2.0.0-rc.1")

        assertEquals(Version(1, 10, 0), tags.mapNotNull(Version::fromTag).maxOrNull())
    }

    @Test
    fun rejectsMalformedVersionTags() {
        listOf("android-v1.4", "android-v1.04.3", "android-v9999999999.0.0", "android-v1.4.3/other").forEach {
            assertNull(Version.fromTag(it))
        }
    }
}
