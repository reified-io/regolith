package io.reified.regolith.pages

/**
 * The releases being served, kept parsed while they fit in [maxBytes], the least recently asked for going
 * first. What a manifest takes is its publisher's to decide, so what all of them take has to be bounded.
 */
internal class ReleaseCache(private val maxBytes: Long) {
    private val releases = LinkedHashMap<String, Release>(16, 0.75f, true)
    private var held = 0L

    @Synchronized
    operator fun get(site: String): Release? = releases[site]

    /** Keeps [release], unless it alone would take everything there is. */
    @Synchronized
    operator fun set(site: String, release: Release) {
        remove(site)
        val weight = weigh(release)
        if (weight > maxBytes) return
        releases[site] = release
        held += weight

        while (held > maxBytes) remove(releases.keys.first())
    }

    @Synchronized
    fun remove(site: String) {
        releases.remove(site)?.let { held -= weigh(it) }
    }

    // an estimate: the strings of an entry, and the objects and the index around them.
    private fun weigh(release: Release): Long = release.manifest.files.sumOf { it.path.length * 2L + ENTRY_BYTES }

    private companion object {
        const val ENTRY_BYTES = 400L
    }
}

/**
 * The hashes a sweep must keep, each by its first 64 bits: every site's releases together can name millions,
 * which as strings would not fit in a small heap. Two that share those bits keep a blob too many, never one
 * too few.
 */
internal class HashIndex {
    private var bits = LongArray(1024)
    private var size = 0

    operator fun plusAssign(hash: String) {
        if (size == bits.size) bits = bits.copyOf(size * 2)
        bits[size++] = bitsOf(hash)
    }

    /** Called once everything is in, and before anything is looked up. */
    fun seal() = bits.sort(0, size)

    operator fun contains(hash: String): Boolean = bits.binarySearch(bitsOf(hash), 0, size) >= 0

    private fun bitsOf(hash: String): Long = hash.take(16).toULong(16).toLong()
}
