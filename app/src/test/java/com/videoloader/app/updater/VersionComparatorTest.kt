package com.videoloader.app.updater

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VersionComparatorTest {

    @Test
    fun detectsNewerSemVerTags() {
        assertTrue(VersionComparator.isRemoteNewer("v1.2.1", "1.2.0"))
        assertTrue(VersionComparator.isRemoteNewer("v1.10.0", "1.2.9"))
        assertTrue(VersionComparator.isRemoteNewer("2.0.0", "1.9.9"))
    }

    @Test
    fun rejectsSameOrOlderTags() {
        assertFalse(VersionComparator.isRemoteNewer("v1.2.0", "1.2.0"))
        assertFalse(VersionComparator.isRemoteNewer("v1.1.9", "1.2.0"))
        assertFalse(VersionComparator.isRemoteNewer("v1.2", "1.2.0"))
    }

    @Test
    fun usesBuildNumberWhenVersionNameMatches() {
        assertTrue(
            VersionComparator.isRemoteNewer(
                remoteTag = "v1.2.0",
                localVersionName = "1.2.0",
                remoteBuildNumber = 4,
                localVersionCode = 3
            )
        )
        assertFalse(
            VersionComparator.isRemoteNewer(
                remoteTag = "v1.2.0",
                localVersionName = "1.2.0",
                remoteBuildNumber = 3,
                localVersionCode = 3
            )
        )
    }

    @Test
    fun extractsBuildNumberFromTagOrBody() {
        assertEquals(7, VersionComparator.extractBuildNumber("v1.2.0-b7", ""))
        assertEquals(5, VersionComparator.extractBuildNumber("v1.2.0", "Fix 403\n\nversionCode: 5"))
    }
}
