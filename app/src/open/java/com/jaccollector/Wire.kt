package com.jaccollector

/**
 * The request format for servers that understand the search only as separate fields.
 *
 * Every server gets the plain Jackett request (see Aggregator.searchBody) with the app's own
 * headers. Some JacRed servers find nothing for the merged line a player sends
 * ("Русское название Original Title 2024") but do find it given as title / title_original / year,
 * the fields JacRed documents for this. For them the line is split into those fields. Nothing
 * else is changed: no other client's headers, no retries after a refusal.
 *
 * Modes (also hinted by the shared rating, see Community.modeHint):
 *  0 — as sent by the player; 3 — split into fields.
 *  1 and 2 come from older versions and mean 0 and 3.
 */
object Wire {
    /** Servers known to need the split request. */
    private val SPLIT_HOSTS = listOf("lampa.app", "jacred.su", "jacred.freebie.tom.ru")
    private const val PATH = "/api/v2.0/indexers/all/results?"
    private val RELEASE_TAGS = Regex("\\b(bdrip|web-?dl|hdrip|dvdrip|remux|1080p|2160p|720p|480p|hevc|x264|x265|h264|h265)\\b", RegexOption.IGNORE_CASE)
    private val MERGED_QUERY = Regex("^(.+?[А-Яа-яЁё].*?)\\s+([A-Za-z0-9][^А-Яа-яЁё]*?[A-Za-z]{2,}[^А-Яа-яЁё]*?)(?:\\s+(19\\d{2}|20\\d{2}))?\\s*$")
    private val NAME_YEAR = Regex("^(.*?\\S.*?)\\s+((?:19|20)\\d{2})\\s*$")

    private fun matchHost(base: String, hosts: List<String>): Boolean {
        val host = try { java.net.URL(base).host.lowercase() } catch (_: Exception) { return false }
        return hosts.any { host == it || host.endsWith(".$it") }
    }

    /** The body of the answer, or null when the plain request is right for this server. */
    @Suppress("UNUSED_PARAMETER")
    fun search(base: String, apiKey: String, params: List<Pair<String, String>>,
               connectMs: Int, mode: Int = 0, beforeNext: () -> Boolean): String? {
        val split = mode == 2 || mode == 3 || (mode == 0 && matchHost(base, SPLIT_HOSTS))
        if (!split) return null
        val p = ArrayList(splitMerged(params) ?: return null)
        if (apiKey.isNotBlank()) p.add("apikey" to apiKey)
        val qs = p.joinToString("&") { Aggregator.enc(it.first) + "=" + Aggregator.enc(it.second) }
        return Aggregator.httpGet(base + PATH + qs, connectMs, 30000)
    }

    /** A refusal is a refusal: no other way of asking is tried. */
    @Suppress("UNUSED_PARAMETER")
    fun nextMode(base: String, current: Int): Int? = null

    private fun splitMerged(params: List<Pair<String, String>>): List<Pair<String, String>>? {
        if (params.any { it.first.equals("title", true) || it.first.equals("title_original", true) }) return null
        val q = params.firstOrNull { it.first.equals("query", true) }?.second?.trim() ?: return null
        if (RELEASE_TAGS.containsMatchIn(q)) return null
        val m = MERGED_QUERY.matchEntire(q) ?: return splitNameYear(params, q)
        val out = ArrayList<Pair<String, String>>(params.size + 3)
        out.addAll(params)
        out.add("title" to m.groupValues[1].trim())
        out.add("title_original" to m.groupValues[2].trim())
        if (m.groupValues[3].isNotBlank()) out.add("year" to m.groupValues[3].trim())
        return out
    }

    /** One name and a year ("Сердце зверя 2026"); a number that cannot be a year stays in the name. */
    private fun splitNameYear(params: List<Pair<String, String>>, q: String): List<Pair<String, String>>? {
        val m = NAME_YEAR.matchEntire(q) ?: return null
        val year = m.groupValues[2].toInt()
        if (year < 1900 || year > java.util.Calendar.getInstance().get(java.util.Calendar.YEAR) + 1) return null
        val out = ArrayList<Pair<String, String>>(params.size + 2)
        out.addAll(params)
        out.add("title" to m.groupValues[1].trim())
        out.add("year" to m.groupValues[2])
        return out
    }
}
