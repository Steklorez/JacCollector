package com.jaccollector

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** One upstream JacRed / Jackett server. */
data class Source(
    val name: String,
    val url: String,
    val enabled: Boolean = true,
    val apiKey: String = "",
    /** Audience language from the public list ("ru", "uk", "en"...); empty = added by the user. */
    val lang: String = "",
    /** Switched off because the public list marks it dead; switched back on when it recovers. */
    val communityOff: Boolean = false,
    /** Switched off as a copy of this other server (same answers, see [Dupes]); empty = unique. */
    val dupOf: String = "",
) {
    /** Came from the public list (as opposed to added by the user). */
    val isPublic get() = lang.isNotEmpty()

    fun toJson(): JSONObject = JSONObject()
        .put("name", name).put("url", url).put("enabled", enabled).put("apiKey", apiKey).put("lang", lang)
        .put("communityOff", communityOff).put("dupOf", dupOf)

    companion object {
        fun fromJson(o: JSONObject) = Source(
            name = o.optString("name"),
            url = o.optString("url"),
            enabled = o.optBoolean("enabled", true),
            apiKey = o.optString("apiKey", ""),
            lang = o.optString("lang", ""),
            communityOff = o.optBoolean("communityOff", false),
            dupOf = o.optString("dupOf", ""),
        )
    }
}

/** Settings kept in SharedPreferences. */
object Store {
    const val PORT = 9117
    private const val PREFS = "settings"

    val DEFAULT_SOURCES = listOf(
        Source("jr.maxvol.pro", "https://jr.maxvol.pro", lang = "ru"),
        Source("jacred.su", "https://jacred.su", lang = "ru"),
        Source("jac.black", "https://jac.black", lang = "ru"),
    )

    /**
     * Order of the list: the user's own additions first, then servers in the device language,
     * then Russian, Ukrainian, English, anything else. Nobody is excluded, only the order changes.
     */
    fun priority(src: Source, myLang: String): Int {
        if (src.lang.isEmpty()) return 0
        val l = src.lang.split(',').map { it.trim() }   // a server may serve several, e.g. "ru,uk"
        return when {
            myLang in l -> 1
            "ru" in l -> 2
            "uk" in l -> 3
            "en" in l -> 4
            else -> 5
        }
    }

    /** "ru,uk" -> "рус · укр" (plain words on purpose: no flags). */
    fun flags(langs: Collection<String>): String = langs.filter { it.isNotBlank() }.joinToString(" · ") {
        when (it.trim()) {
            "ru" -> "рус"; "uk" -> "укр"; "en" -> "англ"; else -> it.trim()
        }
    }

    /**
     * The longest wait: 30 s (there was a "wait for all" of 45 s, the time the slowest server may
     * take, but a player waiting that long is no use). Every choice ends at once when the last
     * server has answered; a server answering later is cached and helps the next search.
     */
    const val WAIT_ALL_MS = 30000
    val DEADLINES = listOf(1500, 2500, 4000, 7000, 12000, 17000, 25000, WAIT_ALL_MS)

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun sources(c: Context): List<Source> {
        // a new install with the shared list off starts empty (only the user's own servers)
        val raw = prefs(c).getString("sources", null)
            ?: return if (shareEnabled(c)) DEFAULT_SOURCES else emptyList()
        return try {
            val a = JSONArray(raw)
            val defaults = DEFAULT_SOURCES.associateBy { normalizeUrl(it.url).lowercase() }
            (0 until a.length()).map { Source.fromJson(a.getJSONObject(it)) }.map { s ->
                // lists saved by 1.0 have no language: tag the built-in servers
                val d = defaults[normalizeUrl(s.url).lowercase()]
                if (s.lang.isEmpty() && s.apiKey.isEmpty() && d != null) s.copy(lang = d.lang) else s
            }
        } catch (e: Exception) {
            DEFAULT_SOURCES
        }
    }

    /** Grows on every change of the list, so the screen notices changes made from the web page. */
    @Volatile var sourcesRevision = 0
        private set

    fun saveSources(c: Context, list: List<Source>) {
        val a = JSONArray()
        list.forEach { a.put(it.toJson()) }
        prefs(c).edit().putString("sources", a.toString()).apply()
        sourcesRevision++
    }

    /**
     * "Use the shared list". One switch for both directions: when on, the box gets new servers
     * from the public list and in return sends the public addresses the user adds and reports
     * about dead public servers. When off, nothing is sent and nothing is fetched.
     */
    fun shareEnabled(c: Context): Boolean {
        val p = prefs(c)
        if (p.contains("share")) return p.getBoolean("share", false)
        // Off by default since 1.1.2: the user turns it on. Earlier versions had it on by default
        // without storing it, so an install that has already been used keeps it on after the update.
        val used = p.contains("sources") || p.contains("lastSync") || p.contains("catalog")
        p.edit().putBoolean("share", used).apply()
        return used
    }
    fun setShareEnabled(c: Context, v: Boolean) = prefs(c).edit().putBoolean("share", v).apply()

    /**
     * Anti-spam: true at most once per [intervalMs] for [key]. Used for buttons and network
     * actions so that hammering a button does not turn into a flood of requests.
     */
    @Synchronized
    fun allow(c: Context, key: String, intervalMs: Long): Boolean {
        val p = prefs(c)
        val now = System.currentTimeMillis()
        val last = p.getLong("t_$key", 0)
        if (now - last in 0 until intervalMs) return false
        p.edit().putLong("t_$key", now).apply()
        return true
    }

    /** Seconds left until [allow] lets [key] through again. */
    fun waitSeconds(c: Context, key: String, intervalMs: Long): Long {
        val left = intervalMs - (System.currentTimeMillis() - prefs(c).getLong("t_$key", 0))
        return if (left > 0) (left + 999) / 1000 else 0
    }

    /** Anti-spam: at most [max] uses of [key] per calendar day. */
    @Synchronized
    fun takeDaily(c: Context, key: String, max: Int): Boolean {
        val p = prefs(c)
        val day = (System.currentTimeMillis() / 86_400_000L).toString()
        val stored = p.getString("d_$key", "") ?: ""
        val count = if (stored.startsWith("$day:")) stored.substringAfter(':').toIntOrNull() ?: 0 else 0
        if (count >= max) return false
        p.edit().putString("d_$key", "$day:${count + 1}").apply()
        return true
    }

    /** Saved 429 pause of a server: (until, how many in a row). */
    fun rateLimit(c: Context, name: String): Pair<Long, Int> {
        val s = prefs(c).getString("rl_$name", null) ?: return 0L to 0
        return (s.substringBefore(':').toLongOrNull() ?: 0L) to (s.substringAfter(':').toIntOrNull() ?: 0)
    }
    fun setRateLimit(c: Context, name: String, until: Long, count: Int) =
        prefs(c).edit().putString("rl_$name", "$until:$count").apply()

    /** Learned gap between requests to a server that dislikes bursts, ms (0 = no limit). */
    /** When the server was last test-searched (automatic checks are spaced out by this). */
    fun probedAt(c: Context, name: String): Long = prefs(c).getLong("probed_$name", 0)
    fun setProbedAt(c: Context, name: String, v: Long) = prefs(c).edit().putLong("probed_$name", v).apply()

    /** The last known status of a server (see Aggregator.saveStatus), shown after a restart. */
    fun status(c: Context, name: String): String? = prefs(c).getString("st_$name", null)
    fun setStatus(c: Context, name: String, v: String) = prefs(c).edit().putString("st_$name", v).apply()

    fun gap(c: Context, name: String): Long = prefs(c).getLong("gap_$name", 0)
    fun setGap(c: Context, name: String, v: Long) = prefs(c).edit().putLong("gap_$name", v).apply()

    /** Learned request mode per normalized server URL (-1 = not yet learned). */
    fun mode(c: Context, url: String): Int = try {
        val k = normalizeUrl(url).lowercase()
        val o = JSONObject(prefs(c).getString("modes", "{}") ?: "{}")
        if (o.has(k)) o.optInt(k, -1) else -1
    } catch (e: Exception) { -1 }

    fun setMode(c: Context, url: String, mode: Int) {
        val k = normalizeUrl(url).lowercase()
        val o = try { JSONObject(prefs(c).getString("modes", "{}") ?: "{}") } catch (e: Exception) { JSONObject() }
        if (mode < 0) o.remove(k) else o.put(k, mode)
        prefs(c).edit().putString("modes", o.toString()).apply()
    }

    /** Last copy of the shared rating (ratings.json). */
    fun ratingsCache(c: Context): String? = prefs(c).getString("ratings", null)
    fun setRatingsCache(c: Context, v: String) = prefs(c).edit().putString("ratings", v).apply()

    fun catalogTime(c: Context): Long = prefs(c).getLong("catalogAt", 0)

    /** Last copy of the public list, for the catalog screen when offline. */
    fun catalogCache(c: Context): String? = prefs(c).getString("catalog", null)
    fun setCatalogCache(c: Context, v: String) =
        prefs(c).edit().putString("catalog", v).putLong("catalogAt", System.currentTimeMillis()).apply()

    /** When this box last reported the health of a server (url -> time), to report at most daily. */
    fun lastReport(c: Context, url: String): Long = try {
        JSONObject(prefs(c).getString("reports", "{}") ?: "{}").optLong(url, 0)
    } catch (e: Exception) { 0 }
    fun setLastReport(c: Context, url: String, t: Long) {
        val o = try { JSONObject(prefs(c).getString("reports", "{}") ?: "{}") } catch (e: Exception) { JSONObject() }
        o.put(url, t)
        prefs(c).edit().putString("reports", o.toString()).apply()
    }

    /** When this box last got an address into the shared database (to tell "already sent" at once). */
    fun sharedAt(c: Context, base: String): Long = prefs(c).getLong("sharedAt_${base.lowercase()}", 0)
    fun setSharedAt(c: Context, base: String, t: Long) = prefs(c).edit().putLong("sharedAt_${base.lowercase()}", t).apply()

    fun lastSync(c: Context): Long = prefs(c).getLong("lastSync", 0)
    fun setLastSync(c: Context, v: Long) = prefs(c).edit().putLong("lastSync", v).apply()

    /** Sources the user deleted; the public list must not bring them back. */
    fun dismissed(c: Context): Set<String> = prefs(c).getStringSet("dismissed", emptySet()) ?: emptySet()
    fun dismiss(c: Context, url: String) {
        val s = HashSet(dismissed(c))
        s.add(normalizeUrl(url).lowercase())
        prefs(c).edit().putStringSet("dismissed", s).apply()
    }
    fun clearDismissed(c: Context) = prefs(c).edit().remove("dismissed").apply()
    /** Hosts found to be copies of another server: host -> the server they copy (see [Dupes]). */
    fun dupHosts(c: Context): Map<String, String> = try {
        val o = org.json.JSONObject(prefs(c).getString("dup_hosts", "{}") ?: "{}")
        o.keys().asSequence().associateWith { o.optString(it) }
    } catch (_: Exception) { emptyMap() }
    fun setDupHost(c: Context, host: String, of: String?) {
        val m = HashMap(dupHosts(c))
        if (of == null) m.remove(host.lowercase()) else m[host.lowercase()] = of
        prefs(c).edit().putString("dup_hosts", org.json.JSONObject(m as Map<*, *>).toString()).apply()
    }
    /** Matches seen so far for a possible copy: "keeper|query1,query2". */
    fun dupHits(c: Context, name: String): String = prefs(c).getString("duphit_$name", "") ?: ""
    fun setDupHits(c: Context, name: String, v: String?) =
        prefs(c).edit().apply { if (v == null) remove("duphit_$name") else putString("duphit_$name", v) }.apply()

    fun undismiss(c: Context, url: String) {
        val s = HashSet(dismissed(c))
        s.remove(normalizeUrl(url).lowercase())
        prefs(c).edit().putStringSet("dismissed", s).apply()
    }

    // a saved 45 s "wait for all" of older versions becomes the new 30 s one
    fun deadlineMs(c: Context): Int = prefs(c).getInt("deadline", 2500).coerceAtMost(WAIT_ALL_MS)
    fun setDeadlineMs(c: Context, v: Int) = prefs(c).edit().putInt("deadline", v).apply()

    /** Turns "jacred.su", "http://x:9117/" etc. into a base URL without trailing slash. */
    fun normalizeUrl(input: String): String {
        var s = input.trim().trimEnd('/')
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "https://$s"
        val cut = s.indexOf("/api/")
        if (cut > 0) s = s.substring(0, cut)
        return s
    }
}
