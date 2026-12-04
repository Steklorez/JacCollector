package com.jaccollector

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.OutputStreamWriter
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/**
 * Answers of the servers, one per "server|query", kept packed (deflated JSON) instead of as
 * parsed objects: a 3 MB answer is tens of MB as JSONObjects, but a few hundred KB packed.
 * Bounded by the total packed size; entries older than [ttlMs] are dropped on every insert.
 * Every read unpacks a fresh copy, so callers may change the items freely.
 */
class ResultCache(private val maxBytes: Long, private val ttlMs: Long) {

    private class Entry(val at: Long, val count: Int, val packed: ByteArray)

    private val map = LinkedHashMap<String, Entry>(64, 0.75f, true) // access order: eldest = least used
    private var bytes = 0L

    fun put(key: String, items: List<JSONObject>) {
        val packed = if (items.isEmpty()) EMPTY else pack(items)
        synchronized(this) {
            map.remove(key)?.let { bytes -= it.packed.size }
            // one huge answer must not push out everything else
            if (packed.size > maxBytes / 4) return
            map[key] = Entry(System.currentTimeMillis(), items.size, packed)
            bytes += packed.size
            trim()
        }
    }

    /**
     * The items stored for [key] if they are younger than [maxAgeMs] ([emptyMaxAgeMs] for an
     * empty answer), else null.
     */
    fun get(key: String, maxAgeMs: Long, emptyMaxAgeMs: Long = maxAgeMs): List<JSONObject>? {
        val e = synchronized(this) { map[key] } ?: return null
        val age = System.currentTimeMillis() - e.at
        if (age >= (if (e.count == 0) emptyMaxAgeMs else maxAgeMs)) return null
        return if (e.count == 0) emptyList() else try { unpack(e.packed) } catch (_: Exception) { null }
    }

    @Synchronized fun clear() {
        map.clear()
        bytes = 0
    }

    @Synchronized fun sizeBytes() = bytes

    /** Drops expired entries, then the least used ones until the total fits. Called under the lock. */
    private fun trim() {
        val old = System.currentTimeMillis() - ttlMs
        val it = map.values.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.at < old) { bytes -= e.packed.size; it.remove() }
        }
        val lru = map.values.iterator()
        while (bytes > maxBytes && lru.hasNext()) {
            bytes -= lru.next().packed.size
            lru.remove()
        }
    }

    private companion object {
        val EMPTY = ByteArray(0)

        /** Streams the items out one by one, so the whole answer never exists as one big String. */
        fun pack(items: List<JSONObject>): ByteArray {
            val out = ByteArrayOutputStream()
            val d = Deflater(Deflater.BEST_SPEED)
            try {
                OutputStreamWriter(DeflaterOutputStream(out, d), Charsets.UTF_8).use { w ->
                    w.write("[")
                    items.forEachIndexed { i, it ->
                        if (i > 0) w.write(",")
                        w.write(it.toString())
                    }
                    w.write("]")
                }
            } finally {
                d.end() // a Deflater passed in is not freed by close(): release zlib's native memory now
            }
            return out.toByteArray()
        }

        fun unpack(packed: ByteArray): List<JSONObject> {
            val inf = Inflater()
            val text = try {
                InflaterInputStream(packed.inputStream(), inf).use { it.readBytes() }.toString(Charsets.UTF_8)
            } finally {
                inf.end()
            }
            val arr = JSONArray(text)
            val list = ArrayList<JSONObject>(arr.length())
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { list.add(it) }
            return list
        }
    }
}
