package com.jaccollector

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.net.URL

/**
 * Shared list of servers. Works only while "use the shared list" is on (Store.shareEnabled):
 *  - public addresses that users add by hand go to Firestore `submissions`
 *    (only working, non-adult JacRed servers; base URL + a few numbers);
 *  - boxes report servers of the public list that stop or start answering to Firestore `health`;
 *  - the curated public list (sources.json) is pulled once a day: recommended servers are added,
 *    dead ones switched off, removed ones deleted; the rest is in the catalog.
 */
object Community {
    private const val PROJECT = "jaccollector-e7a403"
    private const val COMMIT_URL =
        "https://firestore.googleapis.com/v1/projects/$PROJECT/databases/(default)/documents:commit"
    private const val DOC_PREFIX = "projects/$PROJECT/databases/(default)/documents/submissions/"
    val LIST_URL: String = Hidden.open(BuildConfig.LIST_URL)
    /** Shared rating, rebuilt every 6 hours from the health reports by a GitHub Action. */
    val RATINGS_URL: String = Hidden.open(BuildConfig.RATINGS_URL)
    private const val SYNC_EVERY_MS = 24 * 60 * 60 * 1000L
    private const val CATALOG_TTL_MS = 10 * 60 * 1000L

    // anti-spam limits for what one box may send per day
    private const val MAX_SHARES_PER_DAY = 10
    private const val MAX_HEALTH_PER_DAY = 30

    // ---------- sharing ----------

    /** Only public servers are shared automatically: no keys, no LAN/localhost addresses. */
    fun isShareable(src: Source): Boolean = src.apiKey.isBlank() && publicHost(src) && !StremioAddon.isAddon(src.url)

    /**
     * A server with a key on a public address: shared only when its owner asks for it and
     * confirms (the key goes into the shared list together with the address).
     */
    fun canShareWithKey(src: Source): Boolean = src.apiKey.isNotBlank() && publicHost(src) && !StremioAddon.isAddon(src.url)

    /** The address is on the internet, not in the home network. */
    fun publicHost(src: Source): Boolean {
        val host = try { URI(src.url).host?.lowercase() } catch (e: Exception) { null } ?: return false
        if (!host.contains('.')) return false
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".lan") ||
            host.endsWith(".home") || host.endsWith(".internal")) return false
        if (host.matches(Regex("[0-9.]+"))) {
            val p = host.split('.').mapNotNull { it.toIntOrNull() }
            if (p.size != 4) return false
            if (p[0] == 10 || p[0] == 127 || p[0] == 0 ||
                (p[0] == 192 && p[1] == 168) ||
                (p[0] == 172 && p[1] in 16..31) ||
                (p[0] == 169 && p[1] == 254) ||
                (p[0] == 100 && p[1] in 64..127)) return false
        }
        return true
    }

    /**
     * A personal server: one's own Jackett with a key, or anything in the home network.
     * Only these are allowed while the shared list is off.
     */
    fun isPersonal(src: Source): Boolean = src.apiKey.isNotBlank() || !isShareable(src)

    /** Leaves only personal servers (used when the shared list is switched off). */
    fun keepOnlyPersonal(ctx: Context): Int {
        val cur = Store.sources(ctx)
        val keep = cur.filter { !it.isPublic && isPersonal(it) }
        Store.saveSources(ctx, keep)
        return cur.size - keep.size
    }

    /** Brings back the built-in servers and pulls the public list (shared list switched on). */
    fun restorePublic(ctx: Context) {
        val cur = Store.sources(ctx).toMutableList()
        val have = cur.map { Store.normalizeUrl(it.url).lowercase() }.toHashSet()
        val dismissed = Store.dismissed(ctx)
        val fresh = ArrayList<Source>()
        for (d in Store.DEFAULT_SOURCES) {
            val k = Store.normalizeUrl(d.url).lowercase()
            if (k !in have && k !in dismissed) { cur.add(d); fresh.add(d) }
        }
        Store.saveSources(ctx, cur.sortedBy { Store.priority(it, deviceLang()) })
        Aggregator.probeNew(ctx, fresh)
        syncNow(ctx)
    }

    /** Base URL as sent: scheme://host[:port], lower case. */
    private fun baseOf(url: String): String? = try {
        val u = URI(Store.normalizeUrl(url))
        val port = if (u.port > 0) ":${u.port}" else ""
        "${u.scheme.lowercase()}://${u.host.lowercase()}$port"
    } catch (e: Exception) { null }

    /** The shared database takes a box's record of an address once in 12 hours (firestore.rules onceADay). */
    private const val RESUBMIT_MS = 12 * 60 * 60 * 1000L

    /**
     * Sends the address in the background if sharing is on. Never throws.
     * [withKey]: the owner of a server with a key confirmed sharing it, key included.
     * Returns null when the check and sending started, or why nothing is sent (for the buttons).
     */
    fun shareInBackground(ctx: Context, src: Source, withKey: Boolean = false): String? {
        if (!Store.shareEnabled(ctx)) return "Общий список выключен"
        if (if (withKey) !canShareWithKey(src) else !isShareable(src)) return "Этот сервер в общий список не отправляется"
        (src.dupOf.ifEmpty { null } ?: Dupes.copyOf(ctx, src.url))?.let {
            return "${src.name} — копия $it, в общий список не отправляется"
        }
        val key = if (withKey) src.apiKey.trim() else ""
        val app = ctx.applicationContext
        val base0 = baseOf(src.url) ?: return "Неверный адрес"
        // already in the shared database from this box: a repeat would only be refused (HTTP 403)
        val left = Store.sharedAt(app, base0) + RESUBMIT_MS - System.currentTimeMillis()
        if (left > 0) return "${src.name} уже отправлен в общий список, повторно — через ${(left + 3_599_999) / 3_600_000} ч"
        // the same address once every 12 hours, and at most a few addresses a day from one box
        // (sharing with a key is the owner's explicit choice: a retry after a failed check must work)
        if (!withKey && !Store.allow(app, "share:$base0", 12 * 60 * 60 * 1000L))
            return "${src.name} уже проверялся для общего списка недавно, итог в «Журнале»"
        if (!Store.takeDaily(app, "shares", MAX_SHARES_PER_DAY)) return "На сегодня отправлено достаточно серверов, попробуйте завтра"
        Thread {
            try {
                val base = base0
                // A domain that points into the home network is somebody's private server.
                if (!resolvesPublic(URI(base).host)) return@Thread
                // Quick check from this box, so the collected data says whether it worked here.
                if (ADULT_WORDS.containsMatchIn(base)) {
                    RequestLog.add("not shared $base: 18+")
                    return@Thread
                }
                var results = 0
                var ru = 0
                var adult = false
                // Only a working search server is worth sharing: it must answer a test search with
                // a Jackett/JacRed JSON that has a "Results" list. Dead hosts, ordinary websites and
                // typos are dropped here and never leave the box.
                try {
                    // a live Jackett searches the trackers right now: give it more time
                    val body = Aggregator.searchBody(base, key, listOf("Query" to "matrix"), if (withKey) 15000 else 5000)
                    val arr = JSONObject(body).get("Results") as JSONArray
                    results = arr.length()
                    adult = hasAdult(arr)
                } catch (e: Exception) {
                    RequestLog.add("not shared $base: not a working JacRed")
                    return@Thread
                }
                // How "Russian" the server is: releases with Cyrillic titles for a Russian query.
                try {
                    Thread.sleep(1000)
                    val arr = JSONObject(Aggregator.searchBody(base, key, listOf("Query" to "Матрица"), if (withKey) 15000 else 5000).ifEmpty { "{}" })
                        .optJSONArray("Results") ?: JSONArray()
                    for (i in 0 until arr.length()) {
                        if (CYRILLIC.containsMatchIn(arr.optJSONObject(i)?.optString("Title") ?: "")) ru++
                    }
                    if (hasAdult(arr)) adult = true
                } catch (_: Exception) {}
                // A query that adult trackers always answer and ordinary ones hardly ever: if an
                // adult tracker is connected to this server, it shows up here.
                if (!adult) try {
                    Thread.sleep(1000)
                    val arr = JSONObject(Aggregator.searchBody(base, key, listOf("Query" to ADULT_PROBE), if (withKey) 15000 else 5000).ifEmpty { "{}" })
                        .optJSONArray("Results") ?: JSONArray()
                    if (hasAdult(arr)) adult = true
                } catch (_: Exception) {}
                // Servers that index adult trackers are not collected (the user can still use them).
                if (adult) {
                    RequestLog.add("not shared $base: 18+ trackers")
                    return@Thread
                }
                submit(app, base, results, ru, deviceLang(), versionName(app), key)
            } catch (e: Exception) {
                RequestLog.add("share failed: ${e.message}")
            }
        }.start()
        return null
    }

    private val CYRILLIC = Regex("[А-Яа-яЁё]")

    /** Same list as in firestore.rules: such addresses are never collected. */
    private val ADULT_WORDS = Regex("porn|xxx|sex|hentai|nsfw|adult|erot", RegexOption.IGNORE_CASE)

    /** Known adult trackers (as JacRed/Jackett name them in the "Tracker" field). */
    private val ADULT_TRACKERS = Regex(
        "pornolab|empornium|pornbay|pornleech|sukebei|happyfappy|exoticaz|cheggit|xxxtor|" +
            "pornotorrent|kinkyporn|fappaizuri|pornhd|porn|xxx|hentai",
        RegexOption.IGNORE_CASE)

    /** The adult test search: a studio name every adult tracker has plenty of. */
    private const val ADULT_PROBE = "brazzers"

    /**
     * True if a test search shows releases from adult trackers. A single XXX release on an
     * ordinary tracker (The Pirate Bay has such a section) does not make a server an 18+ one.
     */
    private fun hasAdult(arr: JSONArray): Boolean {
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            if (ADULT_TRACKERS.containsMatchIn(it.optString("Tracker", ""))) return true
        }
        return false
    }

    /** System language, e.g. "ru", "en", "uk". */
    fun deviceLang(): String = java.util.Locale.getDefault().language.lowercase().take(5)

    private fun submit(ctx: Context, base: String, results: Int, ru: Int, lang: String, version: String, key: String) {
        // One record per install and address: submissions/{address}/by/{uid}. Sending the same
        // address again overwrites this install's own record, so one install cannot inflate counts.
        val fields = JSONObject()
            .put("url", JSONObject().put("stringValue", base))
            .put("v", JSONObject().put("stringValue", version.take(20)))
            .put("results", JSONObject().put("integerValue", results.coerceIn(0, 100000).toString()))
            .put("ru", JSONObject().put("integerValue", ru.coerceIn(0, 100000).toString()))
            .put("lang", JSONObject().put("stringValue", lang))
        // only when the owner confirmed sharing the server together with its key
        if (key.isNotEmpty()) fields.put("key", JSONObject().put("stringValue", key.take(200)))
        val code = upsert(ctx, { uid -> DOC_PREFIX + docId(base) + "/by/" + uid }, fields)
        val what = if (key.isNotEmpty()) "$base (with key)" else base
        if (code == 200) Store.setSharedAt(ctx, base, System.currentTimeMillis())
        RequestLog.add(when (code) {
            200 -> "shared $what"
            // the database takes one record per box and address in 12 hours
            403 -> "share $what: уже отправлен за последние 12 ч"
            else -> "share $what: HTTP $code"
        })
    }

    /** Address -> document id, e.g. https://jacred.su -> https_jacred.su */
    private fun docId(base: String) = base.replace("://", "_").replace(':', '_')

    /**
     * Create or overwrite this install's own document ([name] gets the anonymous uid);
     * "at" is set to the server time. Returns the HTTP code, -1 when not signed in.
     */
    private fun upsert(ctx: Context, name: (String) -> String, fields: JSONObject): Int {
        repeat(2) { attempt ->
            val s = Auth.session(ctx) ?: return -1
            val body = JSONObject().put("writes", JSONArray().put(JSONObject()
                .put("update", JSONObject().put("name", name(s.uid)).put("fields", fields))
                .put("updateTransforms", JSONArray()
                    .put(JSONObject().put("fieldPath", "at").put("setToServerValue", "REQUEST_TIME")))))
            val code = post(COMMIT_URL, body.toString(), s.token)
            // token expired early (clock off, revoked): refresh once and retry
            if (code != 401 || attempt == 1) return code
            Auth.invalidate(ctx)
        }
        return -1
    }

    private fun post(url: String, json: String, token: String): Int {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 8000
            c.readTimeout = 15000
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            c.setRequestProperty("Authorization", "Bearer $token")
            c.outputStream.use { it.write(json.toByteArray()) }
            val code = c.responseCode
            try { (if (code < 400) c.inputStream else c.errorStream)?.close() } catch (_: Exception) {}
            code
        } finally {
            c.disconnect()
        }
    }

    private fun versionName(ctx: Context): String = try {
        @Suppress("DEPRECATION")
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"
    } catch (e: Exception) { "?" }

    // ---------- public list ----------

    /** One server of the public list. */
    class Entry(val name: String, val url: String, val lang: String, val recommended: Boolean, val dead: Boolean,
                /** Key of a server its owner shared together with the key; empty for JacReds. */
                val apiKey: String = "")

    class Catalog(val entries: List<Entry>, val removed: Set<String>)

    private fun parse(text: String): Catalog {
        val root = JSONObject(text)
        // Servers shared with their key are kept apart from "sources": versions before 1.2.1 do not
        // know about keys, would add them without one and only collect refusals. In the published
        // file they are a scrambled string in "sig" (like the addresses in the APK, see Hidden).
        val arr = JSONArray()
        root.optJSONArray("sources")?.let { a -> for (i in 0 until a.length()) arr.put(a.opt(i)) }
        val keyed: JSONArray? = root.optString("sig").takeIf { it.isNotEmpty() }?.let {
            try { JSONArray(Hidden.open(it)) } catch (_: Exception) { null }
        }
        keyed?.let { a -> for (i in 0 until a.length()) arr.put(a.opt(i)) }
        // Stremio add-ons (".../manifest.json") are kept apart too: versions before 1.2.3 would
        // ask them like a JacRed server and only collect errors
        root.optJSONArray("addons")?.let { a -> for (i in 0 until a.length()) arr.put(a.opt(i)) }
        val list = ArrayList<Entry>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("url").isBlank()) continue
            val url = Store.normalizeUrl(o.optString("url"))
            list.add(Entry(
                name = o.optString("name").ifBlank { url.substringAfter("://") },
                url = url,
                // "ru", "uk", "en"...: decides only the order, nobody is excluded
                // one or more of "ru", "uk", "en" ("ru,uk"); decides only the order, nobody is excluded
                lang = o.optString("lang", "ru").lowercase().replace(" ", "").take(20).ifBlank { "ru" },
                recommended = o.optBoolean("recommended", false),
                dead = o.optString("status", "") == "dead",
                apiKey = o.optString("apiKey", "").trim().take(200),
            ))
        }
        val removed = HashSet<String>()
        root.optJSONArray("removed")?.let { r ->
            for (i in 0 until r.length()) removed.add(Store.normalizeUrl(r.optString(i)).lowercase())
        }
        return Catalog(list, removed)
    }

    /**
     * Rating of one server from the reports of different boxes over the last days:
     * [score] 0..10 = share of boxes where it worked, [boxes] = how many boxes reported.
     */
    class Rating(val score: Int, val boxes: Int, val mode: Int = 0)

    /** Minimum number of different boxes for a rating to be shown. */
    const val MIN_BOXES = 3

    @Volatile private var hintsRaw: String? = null
    @Volatile private var hintsMap: Map<String, Int> = emptyMap()

    /** Preferred request mode hinted by community reports (0 when unknown). */
    fun modeHint(ctx: Context, url: String): Int {
        val raw = Store.ratingsCache(ctx) ?: return 0
        if (raw !== hintsRaw && raw != hintsRaw) {
            hintsMap = try {
                val o = JSONObject(raw).optJSONObject("servers") ?: JSONObject()
                HashMap<String, Int>().apply {
                    for (k in o.keys()) {
                        val m = o.optJSONObject(k)?.optInt("m", 0) ?: 0
                        if (m > 0) put(Store.normalizeUrl(k).lowercase(), m)
                    }
                }
            } catch (_: Exception) { emptyMap() }
            hintsRaw = raw
        }
        return hintsMap[Store.normalizeUrl(url).lowercase()] ?: 0
    }

    /** url (lower case, no trailing slash) -> rating, from the last downloaded ratings.json. */
    fun ratings(ctx: Context): Map<String, Rating> = try {
        val o = JSONObject(Store.ratingsCache(ctx) ?: "{}").optJSONObject("servers") ?: JSONObject()
        val out = HashMap<String, Rating>()
        for (k in o.keys()) {
            val r = o.optJSONObject(k) ?: continue
            out[Store.normalizeUrl(k).lowercase()] = Rating(
                r.optInt("score", 0).coerceIn(0, 10),
                r.optInt("boxes", 0),
                r.optInt("m", 0).coerceAtLeast(0),
            )
        }
        out
    } catch (e: Exception) { emptyMap() }

    /** Downloads ratings.json (together with the public list). Quietly keeps the old copy on failure. */
    private fun refreshRatings(ctx: Context) {
        try {
            val t = getText(RATINGS_URL)
            JSONObject(t) // must parse
            Store.setRatingsCache(ctx, t)
        } catch (_: Exception) {}
    }

    /** The public list for the catalog screen (network, or the last copy when offline). */
    fun catalog(ctx: Context): Catalog? {
        val cached = Store.catalogCache(ctx)
        // the list changes rarely: download it at most every 10 minutes
        val fresh = cached != null && System.currentTimeMillis() - Store.catalogTime(ctx) < CATALOG_TTL_MS
        val text = if (fresh) cached else try {
            getText(LIST_URL).also { Store.setCatalogCache(ctx, it); refreshRatings(ctx) }
        } catch (e: Exception) {
            cached
        } ?: return null
        return try { parse(text) } catch (e: Exception) { null }
    }

    fun syncIfDue(ctx: Context) {
        if (!Store.shareEnabled(ctx)) return
        if (System.currentTimeMillis() - Store.lastSync(ctx) < SYNC_EVERY_MS) return
        syncNow(ctx)
    }

    /**
     * Applies the public list to the local one. Returns how many servers were added, or -1.
     *  - recommended servers that the user has never deleted are added;
     *  - public servers marked dead are switched off, and back on when the mark is gone
     *    (only those switched off this way; the user's own choice is never overridden);
     *  - public servers listed in "removed" disappear.
     * Servers the user added by hand are never touched.
     */
    fun syncNow(ctx: Context): Int {
        if (!Store.shareEnabled(ctx)) return 0
        return try {
            val text = getText(LIST_URL)
            val cat = parse(text)
            Store.setCatalogCache(ctx, text)
            refreshRatings(ctx)
            val byUrl = cat.entries.associateBy { it.url.lowercase() }
            val dismissed = Store.dismissed(ctx)
            val myLang = deviceLang()
            var changed = false
            val result = ArrayList<Source>()
            for (s in Store.sources(ctx)) {
                val key = Store.normalizeUrl(s.url).lowercase()
                if (s.isPublic && key in cat.removed) { changed = true; continue }
                val e = byUrl[key]
                var n = s
                if (s.isPublic && e != null) {
                    if (e.dead && s.enabled && !s.communityOff) n = s.copy(enabled = false, communityOff = true)
                    if (!e.dead && s.communityOff && s.dupOf.isEmpty()) n = n.copy(enabled = true, communityOff = false)
                    // the owner of a shared server changed its key
                    if (e.apiKey != s.apiKey) n = n.copy(apiKey = e.apiKey)
                }
                if (n != s) changed = true
                result.add(n)
            }
            val have = result.map { Store.normalizeUrl(it.url).lowercase() }.toHashSet()
            val copies = Store.dupHosts(ctx)
            val fresh = ArrayList<Source>()
            for (e in cat.entries) {
                val key = e.url.lowercase()
                if (!e.recommended || e.dead || key in have || key in dismissed || key in cat.removed) continue
                if (Dupes.host(e.url) in copies) continue // known copy of a server already here
                val s = Source(e.name, e.url, true, apiKey = e.apiKey, lang = e.lang)
                result.add(s)
                fresh.add(s)
                have.add(key)
            }
            val added = fresh.size
            if (added > 0 || changed) Store.saveSources(ctx, result.sortedBy { Store.priority(it, myLang) })
            Aggregator.probeNew(ctx, fresh)
            Store.setLastSync(ctx, System.currentTimeMillis())
            RequestLog.add("public list: +$added")
            added
        } catch (e: Exception) {
            RequestLog.add("public list failed: ${e.javaClass.simpleName}")
            -1
        }
    }

    /** Adds a server from the catalog (also if it was deleted earlier). */
    fun addFromCatalog(ctx: Context, e: Entry) {
        val cur = Store.sources(ctx).toMutableList()
        if (cur.any { Store.normalizeUrl(it.url).equals(e.url, true) }) return
        Store.undismiss(ctx, e.url)
        val copy = Dupes.copyOf(ctx, e.url)
        val s = Source(e.name, e.url, !e.dead && copy == null, apiKey = e.apiKey, lang = e.lang,
            communityOff = e.dead, dupOf = copy ?: "")
        cur.add(s)
        Store.saveSources(ctx, cur.sortedBy { Store.priority(it, deviceLang()) })
        Aggregator.probeNew(ctx, listOf(s))
    }

    // ---------- health reports ----------

    private const val HEALTH_PREFIX = "projects/$PROJECT/databases/(default)/documents/health/"
    private const val REPORT_EVERY_MS = 12 * 60 * 60 * 1000L

    /**
     * Tells the shared database that a server from the public list stopped (or started)
     * answering here. At most once every 12 hours per server per box; only public-list servers.
     */
    fun reportHealth(ctx: Context, src: Source, ok: Boolean) {
        // public-list servers only (some of them come with a key their owner shared)
        if (!Store.shareEnabled(ctx) || !src.isPublic || !publicHost(src)) return
        // the rating is for JacRed servers; a Stremio add-on shares its host with other configurations
        if (StremioAddon.isAddon(src.url)) return
        val base = baseOf(src.url) ?: return
        val now = System.currentTimeMillis()
        if (now - Store.lastReport(ctx, base) < REPORT_EVERY_MS) return
        if (!Store.takeDaily(ctx, "health", MAX_HEALTH_PER_DAY)) return
        Store.setLastReport(ctx, base, now)
        val app = ctx.applicationContext
        Thread {
            try {
                // One record per install and server: health/{server}/reports/{uid}. The server
                // side counts how many DIFFERENT installs see it alive or down.
                val fields = JSONObject()
                    .put("url", JSONObject().put("stringValue", base))
                    .put("ok", JSONObject().put("booleanValue", ok))
                    .put("v", JSONObject().put("stringValue", versionName(app).take(20)))
                val code = upsert(app, { uid -> HEALTH_PREFIX + docId(base) + "/reports/" + uid }, fields)
                if (code != 200) Store.setLastReport(app, base, 0) // retry later
                RequestLog.add("health ${src.name}: ${if (ok) "ok" else "down"} ${if (code == 200) "sent" else "HTTP $code"}")
            } catch (e: Exception) {
                Store.setLastReport(app, base, 0)
            }
        }.start()
    }

    private fun getText(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 8000
            c.readTimeout = 15000
            c.setRequestProperty("User-Agent", "JacCollector")
            if (c.responseCode != 200) throw RuntimeException("HTTP ${c.responseCode}")
            return c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            c.disconnect()
        }
    }

    private fun resolvesPublic(host: String): Boolean = try {
        InetAddress.getAllByName(host).none { it.isSiteLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress }
    } catch (e: Exception) { false }
}
