package com.jaccollector

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.zip.GZIPInputStream

/** Health of one source, shown in the UI. */
class SourceState {
    @Volatile var failures = 0
    @Volatile var benchedUntil = 0L
    @Volatile var lastMs = 0L
    @Volatile var lastCount = -1
    @Volatile var lastError: String? = null
    @Volatile var lastAt = 0L
    /** Last good answer / last failure (not counting 429), for the 12-hourly health summary. */
    @Volatile var lastOkAt = 0L
    @Volatile var lastFailAt = 0L
    /** The server answered 429 "slow down": leave it alone until then, even for manual checks. */
    @Volatile var rateLimitedUntil = 0L
    /** 429 answers in a row; makes the pause longer each time, reset by a normal answer. */
    @Volatile var rateLimits = 0
    @Volatile var rateLoaded = false
    /**
     * Careful mode for servers that answer 429 to bursts: at least this many ms between two
     * requests to this server (0 = no limit). Learned from 429s, eased off after a run of good
     * answers, kept across restarts.
     */
    @Volatile var gapMs = 0L
    /** Earliest time the next request to this server may go (careful mode). */
    @Volatile var nextSlot = 0L
    /** Good answers in a row since the gap last changed. */
    @Volatile var goodStreak = 0
    /** Times of the requests sent in the last minute (own per-server budget). */
    val recent = ArrayDeque<Long>()
    /** Languages seen in this server's answers ("ru", "uk", "en"), collected over time. */
    val langs: MutableSet<String> = java.util.Collections.synchronizedSet(LinkedHashSet())
}

/**
 * Asks every enabled source at once, waits up to the deadline, merges the answers and drops
 * duplicates by info-hash. Answers that arrive after the deadline are cached and used for the
 * same query next time, so a slow source still helps.
 */
object Aggregator {
    private const val FAILS_TO_BENCH = 3
    private const val BENCH_MS = 15 * 60 * 1000L
    private const val CACHE_TTL_MS = 3 * 60 * 60 * 1000L
    private const val REPEAT_MS = 60 * 1000L
    /** Pause between two requests in a row to the same server. */
    const val QUERY_DELAY_MS = 1000L
    /** Pause after "403 Forbidden". */
    private const val REFUSED_MS = 60 * 60 * 1000L
    /** Automatic checks (app start, new servers) leave a server alone if it was checked this recently. */
    private const val AUTO_PROBE_MS = 3 * 60 * 60 * 1000L
    // Pause after 429s in a row. The first one is short: usually the server only disliked a burst,
    // and careful mode (below) already spaces the next requests out.
    private val RATE_LIMIT_STEPS_MS = longArrayOf(
        60 * 1000L, 10 * 60 * 1000L, 30 * 60 * 1000L, 2 * 60 * 60 * 1000L, 6 * 60 * 60 * 1000L)
    private const val MAX_PER_MINUTE = 12

    // Careful mode: gap after the first 429, its ceiling, and how many good answers ease it off.
    private const val GAP_START_MS = 2000L
    private const val GAP_MAX_MS = 15000L
    private const val GAP_EASE_AFTER = 30
    /** A request that would have to queue longer than this is dropped (the answer would be late anyway). */
    private const val MAX_QUEUE_MS = 6000L

    val states = ConcurrentHashMap<String, SourceState>()
    private val pool = Executors.newCachedThreadPool()

    /** Packed answers, at most 8 MB in all (the box has 2–3 GB of RAM shared with the player). */
    private val cache = ResultCache(8L * 1024 * 1024, CACHE_TTL_MS)

    /** The system is short of memory: the cache is the only thing here worth giving back. */
    fun dropCache() = cache.clear()

    fun state(name: String): SourceState = states.getOrPut(name) { SourceState() }

    /** [perServer]: what each server gave for the request log, e.g. "jac.black 1327", "jac.red ✗ ошибка". */
    class Answer(val items: List<JSONObject>, val report: List<JSONObject>, val perServer: List<String> = emptyList())

    /** [params] are the client's query params without the api key, in a stable order. */
    fun search(ctx: Context, params: List<Pair<String, String>>, maxWaitMs: Int = Int.MAX_VALUE): Answer {
        val now = System.currentTimeMillis()
        val all = Store.sources(ctx).filter { it.enabled && it.url.isNotBlank() }
        var active = all.filter { state(it.name).benchedUntil < now }
        if (active.isEmpty()) active = all // everything benched: try anyway
        val queryKey = params.sortedWith(compareBy({ it.first }, { it.second }))
            .joinToString("&") { it.first + "=" + it.second }

        val app = ctx.applicationContext
        // Easy on the servers: an answer with releases is kept for 3 hours and the server is not
        // asked again for the same search. An empty answer is kept for a minute (players often repeat).
        val futures = active.map { src ->
            val recent = fresh(src, queryKey)
            val f: Future<List<JSONObject>> = if (recent != null)
                java.util.concurrent.FutureTask { recent }.also { it.run() } // ready at once (API 21-safe)
            else pool.submit<List<JSONObject>> { fetch(app, src, params, queryKey) }
            src to f
        }
        val deadline = now + minOf(Store.deadlineMs(ctx), maxWaitMs)

        val merged = LinkedHashMap<String, JSONObject>()
        val report = ArrayList<JSONObject>()
        val perServer = ArrayList<String>()
        val prints = ArrayList<Pair<Source, Set<String>>>()
        // servers resting after failures are not asked: say so, so the log explains a missing one
        all.filter { it !in active }.forEach { perServer.add("${it.name} — отдыхает") }
        for ((src, f) in futures) {
            val left = deadline - System.currentTimeMillis()
            var items: List<JSONObject>? = null
            var status = "ok"
            try {
                items = f.get(left.coerceAtLeast(1), TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                items = fromCache(src, queryKey)
                status = if (items != null) "late, cached" else "late"
            } catch (e: Exception) {
                items = fromCache(src, queryKey)
                // "slow down" (429) or our own per-server budget: a pause, not a breakdown
                val c = e.cause ?: e
                status = if (c is RateLimited || c is LocalLimit) "paused" else "error"
            }
            items?.forEach { mergeInto(merged, it) }
            if (status == "ok" && items != null) prints.add(src to Dupes.fingerprint(items))
            perServer.add(src.name + " " + when (status) {
                "ok" -> "${items?.size ?: 0}"
                "late, cached" -> "${items?.size ?: 0} (не успел, из прошлого ответа)"
                "late" -> "не успел"
                "paused" -> if (items != null) "${items.size} (пауза, из прошлого ответа)" else "пауза"
                else -> if (items != null) "${items.size} (ошибка, из прошлого ответа)" else "✗ ошибка"
            })
            report.add(JSONObject()
                .put("ID", src.name).put("Name", src.name)
                .put("Status", if (status == "ok") 2 else 1)
                .put("Results", items?.size ?: 0)
                .put("Error", if (status == "ok") JSONObject.NULL else status))
        }
        val sorted = merged.values.sortedByDescending { it.optInt("Seeders", 0) }
        healthSummary(app, all)
        try { Dupes.observe(app, queryKey, prints) } catch (_: Exception) {}
        return Answer(sorted, report, perServer)
    }

    /**
     * Feeds the shared rating: for each public server in use, "worked here" if it gave a good
     * answer in the last 12 hours, "down here" if it is failing now and gave none. Each server is
     * reported at most every 12 hours (Community.reportHealth), so this is cheap to call on every search.
     */
    private fun healthSummary(ctx: Context, sources: List<Source>) {
        val since = System.currentTimeMillis() - 12 * 60 * 60 * 1000L
        for (src in sources) {
            if (!src.isPublic) continue
            val st = states[src.name] ?: continue
            when {
                st.lastOkAt > since -> Community.reportHealth(ctx, src, true)
                st.lastFailAt > since && st.failures >= FAILS_TO_BENCH -> Community.reportHealth(ctx, src, false)
            }
        }
    }

    private fun fromCache(src: Source, queryKey: String): List<JSONObject>? =
        cache.get(src.name + "|" + queryKey, CACHE_TTL_MS)

    /** An answer that makes a new request unnecessary: with releases for 3 hours, empty for a minute. */
    private fun fresh(src: Source, queryKey: String): List<JSONObject>? =
        cache.get(src.name + "|" + queryKey, CACHE_TTL_MS, REPEAT_MS)

    /** The server answered with an HTTP error. */
    class HttpStatus(val code: Int) : RuntimeException("HTTP $code")

    /**
     * One search on one server; returns the body of the answer. A server may need to be asked
     * in its own way ([Wire]); all the others get the plain Jackett request. [beforeNext] is
     * called before every request after the first one and may refuse it.
     */
    fun searchBody(base: String, apiKey: String, params: List<Pair<String, String>>,
                   connectMs: Int, mode: Int = 0, beforeNext: () -> Boolean = { true }): String =
        if (StremioAddon.isAddon(base)) StremioAddon.search(base, params, connectMs)
        else Wire.search(base, apiKey, params, connectMs, mode, beforeNext) ?: run {
            val p = ArrayList(params)
            if (apiKey.isNotBlank()) p.add("apikey" to apiKey)
            val qs = p.joinToString("&") { enc(it.first) + "=" + enc(it.second) }
            httpGet("$base/api/v2.0/indexers/all/results?$qs", connectMs, 30000)
        }

    /** The answer has nothing to do with the query (a canned list for bots). */
    class Decoy : Exception("decoy answer")

    private val WORD = Regex("[\\p{L}\\p{N}]+")

    private fun norm(s: String) = s.lowercase().replace('ё', 'е')

    /**
     * True when a sizeable answer has not a single release whose name contains any word of the
     * query. A real search always matches something; a canned list never does.
     */
    fun isDecoy(params: List<Pair<String, String>>, items: List<JSONObject>): Boolean {
        if (items.size < 5) return false
        val words = params.filter { (k, _) ->
            k.equals("query", true) || k.equals("title", true) || k.equals("title_original", true)
        }.flatMap { (_, v) -> WORD.findAll(norm(v)).map { it.value }.toList() }
            .filter { it.length >= 3 && !it.all(Char::isDigit) }
            .toSet()
        if (words.isEmpty()) return false
        return items.none { it ->
            val info = it.optJSONObject("info")
            val hay = norm(it.optString("Title") + " " + it.optString("Details") + " " +
                (info?.optString("name") ?: "") + " " + (info?.optString("originalname") ?: ""))
            words.any { w -> hay.contains(w) }
        }
    }

    /** The server said "too many requests"; [retryAfterSec] from its Retry-After header, 0 if none. */
    class RateLimited(val retryAfterSec: Long) : Exception("HTTP 429")

    /** We hold back ourselves: this box already sent enough requests to the server this minute. */
    class LocalLimit : Exception("local limit")

    /**
     * Own budget per server: at most MAX_PER_MINUTE requests in any 60 seconds, fewer in
     * careful mode (one per gap).
     */
    private fun takeToken(st: SourceState): Boolean = synchronized(st.recent) {
        val now = System.currentTimeMillis()
        while (st.recent.isNotEmpty() && now - st.recent.first() > 60_000) st.recent.removeFirst()
        val max = if (st.gapMs > 0) minOf(MAX_PER_MINUTE.toLong(), 60_000 / st.gapMs).toInt() else MAX_PER_MINUTE
        if (st.recent.size >= max) return false
        st.recent.addLast(now)
        true
    }

    /**
     * Careful mode: requests to the server go one at a time with [SourceState.gapMs] between
     * them. Returns how long to wait before sending, or -1 to drop the request (too long a queue:
     * several searches at once, e.g. a player asking for the title, the original title and the year).
     */
    private fun takeSlot(st: SourceState): Long = synchronized(st) {
        if (st.gapMs <= 0) return 0
        val now = System.currentTimeMillis()
        val at = maxOf(now, st.nextSlot)
        if (at - now > MAX_QUEUE_MS) return -1
        st.nextSlot = at + st.gapMs
        at - now
    }

    private fun fetch(ctx: Context, src: Source, params: List<Pair<String, String>>, queryKey: String): List<JSONObject> {
        val st = state(src.name)
        // the 429 pause survives restarts of the app and reboots of the box
        if (!st.rateLoaded) {
            st.rateLoaded = true
            val (until, count) = Store.rateLimit(ctx, src.name)
            if (until > st.rateLimitedUntil) { st.rateLimitedUntil = until; st.benchedUntil = maxOf(st.benchedUntil, until) }
            st.rateLimits = maxOf(st.rateLimits, count)
            st.gapMs = maxOf(st.gapMs, Store.gap(ctx, src.name))
        }
        if (st.rateLimitedUntil > System.currentTimeMillis()) throw LocalLimit()
        val wait = takeSlot(st)
        if (wait < 0) throw LocalLimit()
        if (wait > 0) Thread.sleep(wait)
        if (st.rateLimitedUntil > System.currentTimeMillis()) throw LocalLimit() // 429 while queued
        if (!takeToken(st)) throw LocalLimit()
        val t0 = System.currentTimeMillis()
        val wasDown = st.failures >= FAILS_TO_BENCH
        val base = Store.normalizeUrl(src.url)
        val savedMode = Store.mode(ctx, base)
        var mode = if (savedMode >= 0) savedMode else Community.modeHint(ctx, base)
        val tried = HashSet<Int>()
        try {
            var out: List<JSONObject>
            while (true) {
                try {
                    val body = searchBody(base, src.apiKey, params, 15000, mode) {
                        // the second request waits out the careful-mode gap and counts in the budget too
                        val w = takeSlot(st)
                        if (w > 0) Thread.sleep(w)
                        w >= 0 && st.rateLimitedUntil <= System.currentTimeMillis() && takeToken(st)
                    }
                    val results = (if (body.isEmpty()) null else JSONObject(body).optJSONArray("Results")) ?: JSONArray()
                    val parsed = ArrayList<JSONObject>(results.length())
                    for (i in 0 until results.length()) {
                        val it = results.optJSONObject(i) ?: continue
                        normalizeItem(it, src.name)
                        parsed.add(it)
                    }
                    // a Stremio add-on answers for the film found, under release names that may
                    // share no word with a Russian query
                    if (!StremioAddon.isAddon(base) && isDecoy(params, parsed)) throw Decoy()
                    out = parsed
                    break
                } catch (e: Exception) {
                    // no usable answer this way: try the server's next request mode, if it has one,
                    // and remember the one that works
                    val unusable = e is Decoy || (e is HttpStatus && e.code == 403)
                    if (!unusable) throw e
                    tried.add(mode)
                    val next = Wire.nextMode(base, mode)?.takeIf { it !in tried } ?: throw e
                    val w = takeSlot(st)
                    if (w < 0 || st.rateLimitedUntil > System.currentTimeMillis() || !takeToken(st)) throw e
                    Thread.sleep(maxOf(QUERY_DELAY_MS, w))
                    if (st.rateLimitedUntil > System.currentTimeMillis()) throw e
                    mode = next
                }
            }
            if (mode != savedMode && (mode != 0 || savedMode >= 0)) Store.setMode(ctx, base, mode)
            cache.put(src.name + "|" + queryKey, out)
            st.langs.addAll(detectLangs(out))
            st.failures = 0
            st.lastOkAt = System.currentTimeMillis()
            if (st.rateLimits != 0) { st.rateLimits = 0; Store.setRateLimit(ctx, src.name, 0, 0) }
            // careful mode eases off slowly: after a long run of good answers the gap shrinks a bit
            if (st.gapMs > 0 && ++st.goodStreak >= GAP_EASE_AFTER) {
                st.goodStreak = 0
                st.gapMs = (st.gapMs * 3 / 4).let { if (it < 1000) 0 else it }
                Store.setGap(ctx, src.name, st.gapMs)
            }
            st.lastError = null
            st.lastCount = out.size
            if (wasDown) Community.reportHealth(ctx, src, true)
            return out
        } catch (e: RateLimited) {
            // The server asks us to slow down. Back off, longer each time in a row
            // (10 min, 30 min, 2 h, 6 h), and never less than its Retry-After. Not a failure:
            // it never turns into a "dead server" report.
            st.rateLimits++
            // from now on space the requests to this server out (wider after each 429)
            st.gapMs = if (st.gapMs <= 0) GAP_START_MS else minOf(st.gapMs * 2, GAP_MAX_MS)
            st.goodStreak = 0
            Store.setGap(ctx, src.name, st.gapMs)
            val step = RATE_LIMIT_STEPS_MS[minOf(st.rateLimits - 1, RATE_LIMIT_STEPS_MS.size - 1)]
            val wait = maxOf(step, e.retryAfterSec * 1000)
            st.benchedUntil = System.currentTimeMillis() + wait
            st.rateLimitedUntil = st.benchedUntil
            st.lastError = "просит подождать (HTTP 429)"
            Store.setRateLimit(ctx, src.name, st.rateLimitedUntil, st.rateLimits)
            throw e
        } catch (e: Exception) {
            if (e is Decoy) {
                // Some servers hand every non-browser client the same canned list, whatever the
                // query (jac.black: "Горбатая гора" for anything). Treated like a 403 refusal:
                // the server is alive, just not for us; drop the answer, pause, no dead report.
                st.rateLimitedUntil = System.currentTimeMillis() + REFUSED_MS
                st.benchedUntil = st.rateLimitedUntil
                st.lastError = "отдаёт подставную выдачу, не по запросу (как 403), пауза 1 час"
                st.lastCount = -1
                Store.setRateLimit(ctx, src.name, st.rateLimitedUntil, st.rateLimits)
                throw e
            }
            if (e is HttpStatus && e.code == 403) {
                // "403 Forbidden" is a refusal, not a breakdown: the server works, just not for this
                // box, and knocking again only makes it worse. Leave it alone for an hour (kept
                // across restarts, also for manual checks) and never report it as dead.
                st.rateLimitedUntil = System.currentTimeMillis() + REFUSED_MS
                st.benchedUntil = st.rateLimitedUntil
                st.lastError = "сервер отказал (HTTP 403), пауза 1 час"
                st.lastCount = -1
                Store.setRateLimit(ctx, src.name, st.rateLimitedUntil, st.rateLimits)
                throw e
            }
            st.failures++
            st.lastFailAt = System.currentTimeMillis()
            st.lastError = (e.javaClass.simpleName + ": " + (e.message ?: "")).take(140)
            st.lastCount = -1
            if (st.failures >= FAILS_TO_BENCH) st.benchedUntil = System.currentTimeMillis() + BENCH_MS
            // three failures in a row: tell the shared list (public-list servers only, at most daily)
            if (st.failures == FAILS_TO_BENCH) Community.reportHealth(ctx, src, false)
            throw e
        } finally {
            st.lastMs = System.currentTimeMillis() - t0
            st.lastAt = System.currentTimeMillis()
            saveStatus(ctx, src.name, st)
        }
    }

    // What the last answer of a server looked like is kept across restarts, so opening the app
    // shows the known status at once and sends nothing to the servers.
    private fun saveStatus(ctx: Context, name: String, st: SourceState) {
        val langs = synchronized(st.langs) { st.langs.joinToString(",") }
        Store.setStatus(ctx, name, listOf(st.lastAt, st.lastMs, st.lastCount, st.lastOkAt, st.lastFailAt, langs)
            .joinToString("|") + "|" + (st.lastError ?: ""))
    }

    @Volatile private var restored = false

    /** Loads the saved statuses once per process (cheap: local settings only, no network). */
    fun restore(ctx: Context) {
        if (restored) return
        synchronized(this) {
            if (restored) return
            val now = System.currentTimeMillis()
            for (src in Store.sources(ctx)) {
                val st = state(src.name)
                if (st.lastAt != 0L) continue
                val (until, count) = Store.rateLimit(ctx, src.name)
                if (until > now && until > st.rateLimitedUntil) {
                    st.rateLimitedUntil = until; st.benchedUntil = maxOf(st.benchedUntil, until)
                    st.rateLimits = maxOf(st.rateLimits, count)
                }
                val p = (Store.status(ctx, src.name) ?: continue).split("|", limit = 7)
                if (p.size < 7) continue
                st.lastMs = p[1].toLongOrNull() ?: 0L
                st.lastCount = p[2].toIntOrNull() ?: -1
                st.lastOkAt = p[3].toLongOrNull() ?: 0L
                st.lastFailAt = p[4].toLongOrNull() ?: 0L
                st.langs.addAll(p[5].split(",").filter { it.isNotBlank() })
                st.lastError = p[6].ifEmpty { null }
                st.lastAt = p[0].toLongOrNull() ?: 0L
            }
            restored = true
        }
    }

    /** One test request per source, used by the "check" button. */
    fun probe(ctx: Context) {
        val app = ctx.applicationContext
        val list = Store.sources(ctx).filter { it.enabled || it.communityOff }
        val now = System.currentTimeMillis()
        list.forEach { val st = state(it.name); if (st.rateLimitedUntil <= now) st.benchedUntil = 0 }
        val fs: List<Future<*>> = list.map { src -> pool.submit { probeOne(app, src) } }
        fs.forEach { try { it.get(30, TimeUnit.SECONDS) } catch (_: Exception) {} }
        // a manual check is a good health sample: report what this box sees
        list.forEach { src ->
            val st = state(src.name)
            // a rate-limited server is alive, it just asked us to wait: no report either way
            // (the same for a server that refused us with 403: it works, just not for this box)
            if (st.lastError?.contains("429") != true && st.lastError?.contains("403") != true) Community.reportHealth(app, src, st.lastError == null)
        }
    }

    /**
     * "Check" for one server (its menu, or POST /jc/probe1 on the web page). At most once a minute
     * per server; returns a message to show when refused, null when started. [done] runs on the
     * worker thread after the check (the server's state then holds the result).
     */
    fun probeSingle(ctx: Context, src: Source, done: () -> Unit = {}): String? {
        val app = ctx.applicationContext
        if (!Store.allow(app, "probe1:${src.name}", 60_000))
            return "${src.name} только что проверялся, снова можно через ${Store.waitSeconds(app, "probe1:${src.name}", 60_000)} с"
        val st = state(src.name)
        if (st.rateLimitedUntil > System.currentTimeMillis())
            return "${src.name} просил подождать (${st.lastError ?: "пауза"}), проверка позже"
        st.benchedUntil = 0
        pool.submit {
            try { probeOne(app, src) } finally { done() }
        }
        return null
    }

    /** Checks freshly added servers right away (in the background), so their status shows at once. */
    fun probeNew(ctx: Context, list: List<Source>) {
        if (list.isEmpty()) return
        val app = ctx.applicationContext
        val now = System.currentTimeMillis()
        list.forEach { src ->
            // automatic: not more often than every 3 hours per server, also across restarts
            if (now - Store.probedAt(app, src.name) < AUTO_PROBE_MS) return@forEach
            val st = state(src.name)
            if (st.rateLimitedUntil <= now) st.benchedUntil = 0
            pool.submit { probeOne(app, src) }
        }
    }

    /**
     * Test search: a Russian and a Latin query, so the languages of the server show up
     * (Russian JacReds return little for "matrix", international ones nothing for "Матрица").
     */
    private fun probeOne(ctx: Context, src: Source) {
        if (state(src.name).rateLimitedUntil > System.currentTimeMillis()) return
        Store.setProbedAt(ctx, src.name, System.currentTimeMillis())
        val (en, ru) = Probes.random()
        // what the check found goes to the request log ("Журнал"), one line per server
        fun log(s: String) = RequestLog.add("проверка ${src.name}: $s")
        fun err(e: Exception) = state(src.name).lastError ?: (e.message ?: e.javaClass.simpleName)
        // a refusal or a failure on the first search: do not send the second one
        val a = try { fetch(ctx, src, listOf("Query" to en), "probe-en-$en").size } catch (e: Exception) {
            log("«$en» — ошибка: ${err(e)}"); return
        }
        // a Stremio add-on finds films by their English name (Cinemeta): a Russian test is always empty
        if (StremioAddon.isAddon(src.url)) { log("«$en» $a за ${state(src.name).lastMs} мс"); return }
        val ms = state(src.name).lastMs
        try { Thread.sleep(QUERY_DELAY_MS) } catch (_: InterruptedException) { return }
        val b = try { "${fetch(ctx, src, listOf("Query" to ru), "probe-ru-$ru").size}" } catch (e: Exception) { "ошибка: ${err(e)}" }
        log("«$en» $a за $ms мс · «$ru» $b")
    }

    private val UK_TRACKERS = Regex("toloka|mazepa|hurtom|uakino|uaserial", RegexOption.IGNORE_CASE)
    private val INTL_TRACKERS = Regex(
        "piratebay|yts|1337x|eztv|nyaa|knaben|torrentgalaxy|tgx|limetorrents|rarbg|bitsearch|" +
            "solidtorrents|kickass|torlock|magnetdl|zooqle|glodls", RegexOption.IGNORE_CASE)
    private val UK_LETTERS = Regex("[ЇїІіЄєҐґ]")
    private val CYR = Regex("[А-Яа-яЁё]")

    /** Which audiences a set of releases serves, judged by trackers and title letters. */
    fun detectLangs(items: List<JSONObject>): Set<String> {
        val out = LinkedHashSet<String>()
        for (it in items) {
            val tracker = it.optString("Tracker", "")
            val title = it.optString("Title", "")
            if (UK_TRACKERS.containsMatchIn(tracker) || UK_LETTERS.containsMatchIn(title)) out.add("uk")
            else if (CYR.containsMatchIn(title)) out.add("ru")
            if (INTL_TRACKERS.containsMatchIn(tracker)) out.add("en")
            if (out.size == 3) break
        }
        return out
    }

    private val PLAIN_HEADERS = listOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android) JacCollector/1.0",
        "Accept" to "application/json")

    /**
     * A GET with exactly the given [headers], in the given order (Android adds Host and, when
     * they are not given, Connection and Accept-Encoding). Redirects are followed with the same headers.
     */
    fun httpGet(url: String, connectMs: Int, readMs: Int,
                headers: List<Pair<String, String>> = PLAIN_HEADERS): String {
        var u = URL(url)
        repeat(5) {
            val c = u.openConnection() as HttpURLConnection
            try {
                c.connectTimeout = connectMs
                c.readTimeout = readMs
                c.instanceFollowRedirects = false
                for ((k, v) in headers) c.setRequestProperty(k, v)
                val code = c.responseCode
                if (code == 429) {
                    val ra = c.getHeaderField("Retry-After")?.trim()?.toLongOrNull() ?: 0L
                    throw RateLimited(ra.coerceIn(0, 24 * 60 * 60))
                }
                val loc = if (code in 300..308 && code != 304) c.getHeaderField("Location") else null
                if (loc != null) {
                    u = URL(u, loc)
                    return@repeat
                }
                if (code != 200) throw HttpStatus(code)
                // when the caller asks for gzip itself, Android does not unpack it for us
                val raw = if ("gzip".equals(c.contentEncoding, true)) GZIPInputStream(c.inputStream) else c.inputStream
                val text = raw.use { it.readBytes().toString(Charsets.UTF_8) }
                if (text.isNotBlank() && !text.trimStart().startsWith("{")) throw RuntimeException("not JSON")
                return text
            } finally {
                c.disconnect()
            }
        }
        throw RuntimeException("too many redirects")
    }

    fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    // ---------- merging ----------

    private fun normalizeItem(it: JSONObject, sourceName: String) {
        val m = it.optString("MagnetUri", "")
        if (m.isNotEmpty() && m != "null") {
            val fixed = normalizeMagnet(m)
            if (fixed != null) it.put("MagnetUri", fixed) else it.put("MagnetUri", JSONObject.NULL)
        }
        if (it.optString("Tracker", "").isEmpty()) it.put("Tracker", sourceName)
    }

    private fun mergeInto(map: LinkedHashMap<String, JSONObject>, it: JSONObject) {
        val key = infoHash(it.optString("MagnetUri", ""))
            ?: it.optString("Guid", "").ifEmpty { null }
            ?: it.optString("Link", "").ifEmpty { null }
            ?: (it.optString("Title") + "|" + it.optLong("Size"))
        val old = map[key]
        if (old == null) {
            map[key] = it
            return
        }
        val oldHasMagnet = infoHash(old.optString("MagnetUri", "")) != null
        val newHasMagnet = infoHash(it.optString("MagnetUri", "")) != null
        val better = (newHasMagnet && !oldHasMagnet) ||
            (newHasMagnet == oldHasMagnet && it.optInt("Seeders", 0) > old.optInt("Seeders", 0))
        if (better) map[key] = it
    }

    private val HEX = Regex("xt=urn:btih:([0-9a-fA-F]{40})")
    private val B32 = Regex("xt=urn:btih:([A-Za-z2-7]{32})")

    fun infoHash(magnet: String): String? {
        HEX.find(magnet)?.let { return it.groupValues[1].lowercase() }
        B32.find(magnet)?.let { return base32ToHex(it.groupValues[1]) }
        return null
    }

    /** Some players only accept a 40-char hex btih, so base32 hashes are converted. */
    fun normalizeMagnet(magnet: String): String? {
        if (HEX.containsMatchIn(magnet)) return magnet
        val m = B32.find(magnet) ?: return null
        return magnet.replace(m.groupValues[1], base32ToHex(m.groupValues[1]))
    }

    private fun base32ToHex(s: String): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        var buffer = 0L
        var bits = 0
        val sb = StringBuilder()
        for (ch in s.uppercase()) {
            buffer = (buffer shl 5) or alphabet.indexOf(ch).toLong()
            bits += 5
            if (bits >= 8) {
                bits -= 8
                sb.append(String.format("%02x", (buffer shr bits) and 0xFF))
            }
        }
        return sb.toString()
    }
}
