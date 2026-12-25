package io.github.diasjakupov.releasewatch.domain

/** The version being judged, the one before it, and every version the source knows about. */
data class VersionPair(val current: VersionCrashStats?, val previous: VersionCrashStats?, val all: List<VersionCrashStats>)

/** Picks "this version" and "the one before it" out of a crash tool's per-version list. Shared by all crash sources. */
object Versions {

    /** @param exactBuild never take another build's numbers for an Android build the tool hasn't seen yet. */
    fun pair(all: List<VersionCrashStats>, platform: Platform, version: String?, build: String?, exactBuild: Boolean = false): VersionPair {
        val strict = exactBuild && platform == Platform.ANDROID && build != null
        val candidates = if (strict) all.filter { it.buildVersion == null || it.buildVersion == build } else all
        val current = pickCurrent(candidates, platform, version, build)
        val previous = current?.let { cur -> all.filter { isOlder(it, cur, platform) }.maxWithOrNull(order(platform)) }
        return VersionPair(current, previous, all)
    }

    /**
     * For Android, a version code identifies one build. For iOS the same display version
     * may have several builds, so all of them are merged into one line.
     */
    private fun pickCurrent(all: List<VersionCrashStats>, platform: Platform, version: String?, build: String?): VersionCrashStats? {
        if (platform == Platform.ANDROID && build != null) {
            all.firstOrNull { it.buildVersion == build }?.let { return it }
        }
        if (version == null) return all.maxWithOrNull(order(platform))
        val matches = all.filter { it.displayVersion == version }
        return when (matches.size) {
            0 -> null
            1 -> matches.single()
            else -> merge(matches)
        }
    }

    /** Merges builds of one version, weighting crash-free rates by users. Users across builds may overlap, so totals are approximate. */
    private fun merge(builds: List<VersionCrashStats>): VersionCrashStats {
        val users = builds.sumOf { it.totalUsers ?: 0 }
        fun weighted(f: (VersionCrashStats) -> Double?): Double? {
            val withData = builds.filter { f(it) != null && (it.totalUsers ?: 0) > 0 }
            if (withData.isEmpty()) return builds.firstNotNullOfOrNull(f)
            val w = withData.sumOf { it.totalUsers!! }.toDouble()
            return withData.sumOf { f(it)!! * it.totalUsers!! } / w
        }
        return VersionCrashStats(
            displayName = builds.joinToString(", ") { it.displayName },
            displayVersion = builds.first().displayVersion,
            buildVersion = null,
            crashFreeUsers = weighted { it.crashFreeUsers },
            crashFreeSessions = weighted { it.crashFreeSessions },
            totalUsers = users,
            impactedUsers = builds.sumOf { it.impactedUsers ?: 0 },
        )
    }

    private fun order(platform: Platform): Comparator<VersionCrashStats> =
        if (platform == Platform.ANDROID) {
            compareBy<VersionCrashStats> { it.buildVersion?.toLongOrNull() ?: -1 }
                .thenComparator { a, b -> compare(a.displayVersion, b.displayVersion) }
        } else {
            Comparator { a, b -> compare(a.displayVersion, b.displayVersion) }
        }

    private fun isOlder(candidate: VersionCrashStats, current: VersionCrashStats, platform: Platform): Boolean =
        if (platform == Platform.IOS || current.buildVersion == null) {
            compare(candidate.displayVersion, current.displayVersion) < 0
        } else {
            order(platform).compare(candidate, current) < 0 && candidate.displayVersion != current.displayVersion
        }

    /** Compares "3.10.1" and "3.9" numerically, part by part. Non-numeric parts sort as text. */
    fun compare(a: String, b: String): Int {
        val pa = a.split('.', '-', '+')
        val pb = b.split('.', '-', '+')
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrNull(i) ?: "0"
            val y = pb.getOrNull(i) ?: "0"
            val nx = x.toLongOrNull()
            val ny = y.toLongOrNull()
            val c = if (nx != null && ny != null) nx.compareTo(ny) else x.compareTo(y)
            if (c != 0) return c
        }
        return 0
    }

    /**
     * The version name inside a Play release name. Play Console suggests "412 (3.2.0)", but the name is
     * free text, so anything that doesn't look like a version gives null rather than a guess.
     */
    fun fromPlayReleaseName(name: String?): String? {
        val text = name?.trim() ?: return null
        val inner = Regex("""^\d+\s*\((.+)\)$""").find(text)?.groupValues?.get(1)?.trim() ?: text
        return inner.takeIf { it.matches(Regex("""\d+(\.\d+)+([-+.][A-Za-z0-9.]+)*""")) }
    }
}
