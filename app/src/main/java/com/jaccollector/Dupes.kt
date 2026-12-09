package com.jaccollector

import android.content.Context
import org.json.JSONObject

/**
 * Finds servers that are copies of each other: different addresses that give exactly the same
 * releases (one machine under several names, or a mirror that only forwards to another one).
 * A copy adds nothing to the results and only doubles the requests to the same owner, so it is
 * switched off, cannot be added again and is never sent to the shared list.
 *
 * Copies are recognised from ordinary searches, nothing extra is sent: when two servers return
 * the very same set of releases (at least [MIN_ITEMS]) for [NEEDED] different searches, the one
 * lower in the list is a copy of the one above it.
 */
object Dupes {
    private const val MIN_ITEMS = 10
    private const val NEEDED = 2

    /** The releases of one answer, as a comparable set (info-hash, else link, else title + size). */
    fun fingerprint(items: List<JSONObject>): Set<String> = items.mapTo(HashSet()) {
        Aggregator.infoHash(it.optString("MagnetUri", ""))
            ?: it.optString("Link", "").ifEmpty { null }
            ?: (it.optString("Title") + "|" + it.optLong("Size"))
    }

    /** One search: what each server answered, in list order. */
    fun observe(ctx: Context, queryKey: String, answers: List<Pair<Source, Set<String>>>) {
        val usable = answers.filter { it.second.size >= MIN_ITEMS && !StremioAddon.isAddon(it.first.url) }
        if (usable.size < 2) return
        val q = Integer.toHexString(queryKey.hashCode())
        val seen = HashSet<String>()
        for ((i, a) in usable.withIndex()) {
            if (a.first.name in seen) continue
            for (b in usable.subList(i + 1, usable.size)) {
                if (b.first.name in seen || b.second != a.second) continue
                seen.add(b.first.name)
                hit(ctx, copy = b.first, keeper = a.first, q = q)
            }
        }
    }

    private fun hit(ctx: Context, copy: Source, keeper: Source, q: String) {
        val old = Store.dupHits(ctx, copy.name).split("|", limit = 2)
        val queries = if (old.size == 2 && old[0] == keeper.name) old[1].split(",").filter { it.isNotEmpty() }.toMutableSet()
            else HashSet()
        queries.add(q)
        if (queries.size < NEEDED) {
            Store.setDupHits(ctx, copy.name, keeper.name + "|" + queries.joinToString(","))
            return
        }
        Store.setDupHits(ctx, copy.name, null)
        Store.setDupHost(ctx, host(copy.url), keeper.name)
        Store.saveSources(ctx, Store.sources(ctx).map {
            if (it.name == copy.name) it.copy(enabled = false, dupOf = keeper.name) else it
        })
        RequestLog.add("${copy.name}: same answers as ${keeper.name}, switched off as a copy")
    }

    /** The server this address was found to copy, or null. */
    fun copyOf(ctx: Context, url: String): String? = Store.dupHosts(ctx)[host(url)]

    /** The user switched a copy back on by hand: forget the mark (it comes back if it still copies). */
    fun forget(ctx: Context, src: Source) {
        Store.setDupHost(ctx, host(src.url), null)
        Store.setDupHits(ctx, src.name, null)
    }

    fun host(url: String): String = try {
        java.net.URI(Store.normalizeUrl(url)).host?.lowercase() ?: url.lowercase()
    } catch (_: Exception) { url.lowercase() }
}
