package com.jaccollector

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/**
 * A Stremio stream add-on (Torrentio and the like) used as one more source. The user adds it by
 * its ".../manifest.json" address; here it is asked like Stremio asks it and the answer is turned
 * into a Jackett one, so the players see ordinary releases.
 *
 * Stremio add-ons search by IMDb id, the players by title. The id comes from the request when the
 * player sends one, otherwise from a title search in Cinemeta (Stremio's own catalog). When no
 * film matches the title (and the year, if given) for sure, the add-on is not asked at all:
 * better no extra releases than releases of another film.
 */
object StremioAddon {
    private const val CINEMETA = "https://v3-cinemeta.strem.io"
    private const val MANIFEST = "/manifest.json"

    fun isAddon(url: String): Boolean =
        url.trim().trimEnd('/').substringBefore('?').endsWith(MANIFEST, ignoreCase = true)

    /** "stremio://host/x/manifest.json" (the install link) is the same add-on over https. */
    fun fixScheme(input: String): String {
        val u = input.trim()
        return if (u.startsWith("stremio://", true)) "https://" + u.substring("stremio://".length) else u
    }

    /** Short name for the list: "torrentio.strem.fun · Stremio". */
    fun displayName(url: String): String {
        val host = url.substringAfter("://").substringBefore('/')
        return "$host · Stremio"
    }

    private fun addonBase(url: String): String =
        url.trim().trimEnd('/').let { it.substring(0, it.length - MANIFEST.length) }
            // Torrentio keeps its settings in the path, separated by "|"
            .replace("|", "%7C")

    /** Found ids: "movie|dune|2021" -> "tt1160419" ("" = searched, nothing sure). */
    private val ids = ConcurrentHashMap<String, String>()

    private val TT = Regex("\\btt\\d{5,10}\\b")
    private val LATIN = Regex("[A-Za-z0-9][A-Za-z0-9 :'&.,!?-]*[A-Za-z0-9!?]|[A-Za-z]")
    private val YEAR_AT_END = Regex("^(.*?)[\\s(\\[]+((?:19|20)\\d{2})[)\\]]?\\s*$")

    /** Checked manifests: url -> "" when fine, else what is wrong with it (the map takes no nulls). */
    private val checked = ConcurrentHashMap<String, String>()

    /**
     * A ".../manifest.json" link may be any Stremio add-on (catalogs, subtitles...). Only one that
     * gives streams for films or series is of use here; anything else shows as an error in the list.
     */
    private fun checkManifest(url: String, connectMs: Int) {
        checked[url]?.let { if (it.isNotEmpty()) throw RuntimeException(it); return }
        val m = try {
            JSONObject(Aggregator.httpGet(url.trim().trimEnd('/').replace("|", "%7C"), connectMs, 15000))
        } catch (e: Exception) {
            throw RuntimeException("не открывается: ${e.message}") // not remembered: may be a hiccup
        }
        val res = m.optJSONArray("resources") ?: JSONArray()
        val streams = (0 until res.length()).any { i ->
            val r = res.opt(i)
            (r as? String ?: (r as? JSONObject)?.optString("name")) == "stream"
        }
        val types = m.optJSONArray("types")?.let { t -> (0 until t.length()).map { t.optString(it) } }.orEmpty()
        val err = when {
            !streams -> "дополнение Stremio «${m.optString("name")}» не отдаёт раздачи (только каталоги/субтитры)"
            "movie" !in types && "series" !in types -> "дополнение Stremio «${m.optString("name")}» не для фильмов и сериалов"
            else -> null
        }
        checked[url] = err ?: ""
        err?.let { throw RuntimeException(it) }
    }

    /** Returns a Jackett-like JSON answer: {"Results":[...]}. */
    fun search(url: String, params: List<Pair<String, String>>, connectMs: Int): String {
        checkManifest(url, connectMs)
        val p = params.groupBy({ it.first.lowercase() }, { it.second })
        fun one(k: String) = p[k]?.firstOrNull { it.isNotBlank() }?.trim()

        var year = one("year")?.toIntOrNull()?.takeIf { it > 1800 }
        val serial = one("is_serial")
        // Lampa: 1 = film, 2 = series, 0 = other. Torznab: t=tvsearch becomes a season query.
        val kinds = when (serial) {
            "1" -> listOf("movie")
            "2" -> listOf("series")
            else -> listOf("movie", "series")
        }

        // 1. the player sent an id itself
        var id = (one("imdb_id") ?: one("imdb") ?: one("imdbid"))?.let { TT.find(it)?.value }
            ?: params.firstNotNullOfOrNull { TT.find(it.second)?.value }
        var kind = kinds.first()

        // 2. otherwise by title (original first: Cinemeta knows the English names)
        if (id == null) {
            val titles = LinkedHashSet<String>()
            for (k in listOf("title_original", "title", "query")) {
                val v = one(k) ?: continue
                val m = YEAR_AT_END.find(v)
                val t = if (m != null) {
                    if (year == null) year = m.groupValues[2].toInt()
                    m.groupValues[1].trim()
                } else v
                // NUM sends "Восставший The Uprising 2026": Cinemeta knows only the English part
                LATIN.findAll(t).map { it.value.trim() }.filter { it.any(Char::isLetter) }
                    .maxByOrNull { it.length }?.takeIf { it != t }?.let { titles.add(it) }
                titles.add(t)
            }
            loop@ for (t in titles) for (k in kinds) {
                val found = resolve(k, t, year, connectMs)
                if (found != null) { id = found; kind = k; break@loop }
            }
        }
        if (id == null) return """{"Results":[]}"""

        // a series is asked for its first episode: the answer has the season packs and S01E01
        val streamId = if (kind == "series") "$id:1:1" else id
        val body = Aggregator.httpGet("${addonBase(url)}/stream/$kind/$streamId.json", connectMs, 30000)
        val streams = JSONObject(body.ifEmpty { "{}" }).optJSONArray("streams") ?: JSONArray()
        val results = JSONArray()
        val now = isoNow()
        for (i in 0 until streams.length()) {
            val s = streams.optJSONObject(i) ?: continue
            toJackett(s, kind, now)?.let { results.put(it) }
        }
        return JSONObject().put("Results", results).toString()
    }

    /** Cinemeta title search; an id only for an exact title match (and the year, if known). */
    private fun resolve(kind: String, title: String, year: Int?, connectMs: Int): String? {
        val nt = norm(title)
        if (nt.isEmpty()) return null
        val key = "$kind|$nt|${year ?: ""}"
        ids[key]?.let { return it.ifEmpty { null } }
        val body = try {
            Aggregator.httpGet("$CINEMETA/catalog/$kind/top/search=${Aggregator.enc(title).replace("+", "%20")}.json",
                connectMs, 15000)
        } catch (e: Exception) {
            return null // not remembered: a network hiccup is not "no such film"
        }
        val metas = JSONObject(body.ifEmpty { "{}" }).optJSONArray("metas") ?: JSONArray()
        var best: String? = null
        for (i in 0 until metas.length()) {
            val m = metas.optJSONObject(i) ?: continue
            val mid = m.optString("imdb_id").ifEmpty { m.optString("id") }
            if (!mid.startsWith("tt")) continue
            if (norm(m.optString("name")) != nt) continue
            if (year != null) {
                val y = Regex("(19|20)\\d{2}").find(m.optString("releaseInfo", m.optString("year")))
                    ?.value?.toIntOrNull()
                // a series runs for years: its start year is what players send
                if (y == null || kotlin.math.abs(y - year) > 1) continue
            }
            best = mid
            break
        }
        ids[key] = best ?: ""
        if (ids.size > 500) ids.clear()
        return best
    }

    private val SEEDS = Regex("👤\\s*(\\d+)")
    private val SIZE = Regex("💾\\s*([\\d.,]+)\\s*(TB|GB|MB|KB)", RegexOption.IGNORE_CASE)
    private val SITE = Regex("⚙️?\\s*([^\\n]+)")

    private fun toJackett(s: JSONObject, kind: String, now: String): JSONObject? {
        val hash = s.optString("infoHash").lowercase()
        if (!hash.matches(Regex("[0-9a-f]{40}"))) return null // debrid links and the like: not a torrent
        val text = s.optString("title").ifEmpty { s.optString("description") }
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        // Torrentio marks the audio languages with flags on the last line; keep "Russian" in the
        // name, so the players (and the Russian-only filter for Stremio) can see it
        val name = (lines.firstOrNull { !it.startsWith("👤") } ?: hash) +
            if (text.contains("🇷🇺") && !Regex("[А-Яа-яЁё]").containsMatchIn(lines.firstOrNull().orEmpty())) " [RUS]" else ""
        val seeders = SEEDS.find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val size = SIZE.find(text)?.let { m ->
            val n = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: 0.0
            val mul = when (m.groupValues[2].uppercase()) {
                "TB" -> 1L shl 40; "GB" -> 1L shl 30; "MB" -> 1L shl 20; else -> 1L shl 10
            }
            (n * mul).toLong()
        } ?: 0L
        val site = SITE.find(text)?.groupValues?.get(1)?.trim()?.substringBefore("  ")
        val addon = s.optString("name").lines().firstOrNull()?.trim().orEmpty().ifEmpty { "Stremio" }
        val trackers = s.optJSONArray("sources")?.let { a ->
            (0 until a.length()).map { a.optString(it) }.filter { it.startsWith("tracker:") }
                .map { it.substringAfter("tracker:") }
        } ?: emptyList()
        val magnet = buildString {
            append("magnet:?xt=urn:btih:").append(hash).append("&dn=").append(Aggregator.enc(name))
            trackers.take(20).forEach { append("&tr=").append(Aggregator.enc(it)) }
        }
        return JSONObject()
            .put("Title", name)
            .put("Tracker", if (site.isNullOrBlank()) addon else "$addon · $site")
            .put("TrackerId", addon.lowercase())
            .put("Size", size)
            .put("Seeders", seeders)
            .put("Peers", 0)
            .put("MagnetUri", magnet)
            .put("Link", JSONObject.NULL)
            .put("Guid", magnet)
            .put("Details", "")
            .put("PublishDate", now)
            .put("Category", JSONArray().put(if (kind == "series") 5000 else 2000))
    }

    private fun norm(s: String) = s.lowercase().replace('ё', 'е')
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    private fun isoNow(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())
}
