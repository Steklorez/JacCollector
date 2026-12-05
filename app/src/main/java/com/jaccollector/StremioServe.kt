package com.jaccollector

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * JacCollector as a Stremio add-on: http://127.0.0.1:9117/manifest.json.
 * Stremio asks for streams by IMDb id ("tt0133093", a series episode "tt0944947:1:3"); the
 * title and year come from Cinemeta, the releases from the usual search over all servers, and
 * releases of other films are dropped (JacRed releases carry the IMDb id and the year).
 */
object StremioServe {
    const val PATH = "/manifest.json"
    private const val CINEMETA = "https://v3-cinemeta.strem.io"

    fun manifest(): String = JSONObject()
        .put("id", "com.jaccollector")
        .put("version", BuildConfig.VERSION_NAME.split('.').take(3).joinToString("."))
        .put("name", "JacCollector")
        .put("description", "Раздачи с серверов JacRed из JacCollector на этой приставке")
        .put("resources", JSONArray().put("stream"))
        .put("types", JSONArray().put("movie").put("series"))
        .put("idPrefixes", JSONArray().put("tt"))
        .put("catalogs", JSONArray())
        .toString()

    private class Meta(val name: String, val year: Int?)
    private val metas = ConcurrentHashMap<String, Meta>()

    private fun meta(type: String, imdb: String): Meta? {
        metas["$type|$imdb"]?.let { return it }
        val body = Aggregator.httpGet("$CINEMETA/meta/$type/$imdb.json", 10000, 15000)
        val m = JSONObject(body.ifEmpty { "{}" }).optJSONObject("meta") ?: return null
        val name = m.optString("name").trim().ifEmpty { return null }
        val year = Regex("(19|20)\\d{2}").find(m.optString("releaseInfo", m.optString("year")))?.value?.toIntOrNull()
        return Meta(name, year).also {
            if (metas.size > 300) metas.clear()
            metas["$type|$imdb"] = it
        }
    }

    /** [id] as Stremio sends it, already URL-decoded. */
    fun streams(ctx: Context, type: String, id: String): String {
        val parts = id.split(':')
        val imdb = parts[0]
        val season = parts.getOrNull(1)?.toIntOrNull()
        val episode = parts.getOrNull(2)?.toIntOrNull()
        val series = type == "series"
        if (!imdb.matches(Regex("tt\\d{5,10}"))) return """{"streams":[]}"""
        val m = try { meta(type, imdb) } catch (e: Exception) { null }
        if (m == null) {
            RequestLog.add("stremio $type $id: no title in Cinemeta")
            return """{"streams":[]}"""
        }
        // like Lampa asks: the players' usual search, so cache and every server work as always
        val params = ArrayList<Pair<String, String>>()
        params.add("Query" to m.name)
        params.add("title_original" to m.name)
        if (m.year != null) params.add("year" to m.year.toString())
        params.add("is_serial" to if (series) "2" else "1")
        params.add("imdb_id" to imdb)
        val t0 = System.currentTimeMillis()
        // Stremio gives an add-on about 10 s; a late server's answer is cached for the next look
        val ans = Aggregator.search(ctx, params, maxWaitMs = 7000)
        val nm = norm(m.name)
        val out = JSONArray()
        var kept = 0
        for (it in ans.items) {
            if (!fits(it, imdb, nm, m.year, series, season)) continue
            val s = toStream(it, series, season, episode) ?: continue
            out.put(s)
            if (++kept >= 150) break
        }
        RequestLog.search("stremio ${m.name} ${m.year ?: ""} $id -> $kept of ${ans.items.size} in ${System.currentTimeMillis() - t0} ms", ans.perServer)
        return JSONObject().put("streams", out).toString()
    }

    private val YEAR = Regex("(?<!\\d)(19|20)\\d{2}(?!\\d)")

    private val CYR = Regex("[А-Яа-яЁёЇїІіЄєҐґ]")
    private val RU_TAGS = Regex("(^|[^\\p{L}])(rus|russian|ru|mvo|dvo|avo)([^\\p{L}]|$)", RegexOption.IGNORE_CASE)

    /**
     * Russian sound or at least Russian release: dub studios listed by JacRed, a Cyrillic name
     * (Russian trackers name releases in Russian), or a RUS/MVO/DUB tag. English-only releases
     * of international trackers are not shown in Stremio.
     */
    private fun russian(it: JSONObject): Boolean {
        val title = it.optString("Title")
        val voices = it.optJSONObject("info")?.optJSONArray("voices")
        if (voices != null && voices.length() > 0) return true
        return CYR.containsMatchIn(title) || RU_TAGS.containsMatchIn(title)
    }

    /** Is this release the film (series season) Stremio asked for? */
    private fun fits(it: JSONObject, imdb: String, name: String, year: Int?, series: Boolean, season: Int?): Boolean {
        if (!russian(it)) return false
        val info = it.optJSONObject("info")
        val title = it.optString("Title")
        val relImdb = info?.optString("imdb").orEmpty()
        if (relImdb.startsWith("tt")) {
            if (relImdb != imdb) return false
        } else {
            // No id: the name must be there as whole words ("steps" is not "Two Steps From Hell"
            // unless the year agrees too), and a film must have the right year.
            val exact = listOfNotNull(info?.optString("name"), info?.optString("originalname"))
                .map(::norm).any { it == name }
            val word = Regex("(^| )" + Regex.escape(name) + "( |$)").containsMatchIn(norm(title))
            if (!exact && !word) return false
            if (!series && year != null) {
                val rel = info?.optInt("relased", 0) ?: 0
                val years = if (rel > 1800) listOf(rel) else YEAR.findAll(title).mapNotNull { it.value.toIntOrNull() }.toList()
                if (years.none { kotlin.math.abs(it - year) <= 1 }) return false
            }
        }
        if (series && season != null) {
            val seasons = info?.optJSONArray("seasons")
            if (seasons != null && seasons.length() > 0) {
                if ((0 until seasons.length()).none { i -> seasons.optInt(i) == season }) return false
            }
        }
        return true
    }

    private fun toStream(it: JSONObject, series: Boolean, season: Int?, episode: Int?): JSONObject? {
        val magnet = it.optString("MagnetUri", "")
        val hash = Aggregator.infoHash(magnet) ?: return null
        val info = it.optJSONObject("info")
        val quality = info?.optInt("quality", 0) ?: 0
        val q = when {
            quality >= 2160 -> "4K"
            quality > 0 -> "${quality}p"
            else -> Regex("(2160|1080|720|480)p", RegexOption.IGNORE_CASE).find(it.optString("Title"))?.value ?: ""
        }
        val voices = info?.optJSONArray("voices")?.let { a -> (0 until a.length()).map { a.optString(it) } }
            ?.filter { it.isNotBlank() }.orEmpty()
        val size = it.optLong("Size", 0)
        val desc = buildString {
            append(it.optString("Title"))
            if (voices.isNotEmpty()) append("\n🎙 ").append(voices.take(4).joinToString(", "))
            append("\n👤 ").append(it.optInt("Seeders", 0))
            if (size > 0) append("  💾 ").append(String.format(java.util.Locale.US, "%.2f GB", size / 1073741824.0))
            val tr = it.optString("Tracker")
            if (tr.isNotBlank()) append("  ⚙️ ").append(tr)
        }
        val trackers = Regex("[?&]tr=([^&]+)").findAll(magnet)
            .map { "tracker:" + java.net.URLDecoder.decode(it.groupValues[1], "UTF-8") }.toList()
        val s = JSONObject()
            .put("name", "JacCollector\n$q".trim())
            // only one of the two: Stremio reads "title" as an alias of "description", and both
            // at once is a "duplicate field" error that throws away the whole answer
            .put("title", desc)
            .put("infoHash", hash)
            .put("sources", JSONArray(trackers + "dht:$hash"))
            .put("behaviorHints", JSONObject().put("bingeGroup", "jaccollector|$q"))
        return s
    }

    private fun norm(s: String) = s.lowercase().replace('ё', 'е')
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
}
