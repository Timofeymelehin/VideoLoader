package com.videoloader.app.updater

object VersionComparator {

    private val buildSuffixRegex = Regex("""(?i)(?:-b|build[:\s]+|versionCode[:\s]+)(\d+)""")

    /**
     * Parses numeric version components from tags like "v1.2.0", "1.10.3-b5", "release-2.0".
     */
    fun parseVersionNumbers(rawVersion: String): List<Int> {
        val cleaned = rawVersion.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')

        return cleaned.split('.')
            .mapNotNull { part -> part.filter { it.isDigit() }.toIntOrNull() }
    }

    /**
     * Extracts optional numeric build/versionCode from release tag or body.
     */
    fun extractBuildNumber(tag: String, body: String = ""): Int? {
        buildSuffixRegex.find(tag)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        buildSuffixRegex.find(body)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        return null
    }

    /**
     * Returns true when remote release is newer than the currently installed app.
     */
    fun isRemoteNewer(
        remoteTag: String,
        localVersionName: String,
        remoteBuildNumber: Int? = null,
        localVersionCode: Int = 0
    ): Boolean {
        val remoteParts = parseVersionNumbers(remoteTag)
        val localParts = parseVersionNumbers(localVersionName)

        val maxLen = maxOf(remoteParts.size, localParts.size)
        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val l = localParts.getOrElse(i) { 0 }
            if (r != l) return r > l
        }

        if (remoteBuildNumber != null && localVersionCode > 0) {
            return remoteBuildNumber > localVersionCode
        }

        return false
    }
}
