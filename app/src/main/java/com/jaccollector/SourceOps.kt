package com.jaccollector

import android.content.Context

/**
 * Changes to the server list that both the TV screen and the web page make, so they follow the
 * same rules (shared-list consent, "deleted" memory, check right after adding).
 */
object SourceOps {
    enum class Level { OK, WARN, BAD, OFF, NONE }

    /**
     * Adds a server typed by the user. Returns an error to show, or null when added.
     * [shareKey]: the user confirmed sharing their server with a key with everybody (key included).
     */
    fun add(ctx: Context, input: String, own: Boolean, key: String, shareKey: Boolean = false): String? {
        if (input.isBlank()) return "Введите адрес"
        val base = baseUrl(input)
        val bare = base.substringAfter("://")
        val name = if (StremioAddon.isAddon(base)) StremioAddon.displayName(base) else bare
        val cur = Store.sources(ctx).toMutableList()
        // the same server under http and https is still the same server
        val i = cur.indexOfFirst { Store.normalizeUrl(it.url).substringAfter("://").equals(bare, true) }
        if (i >= 0) {
            // already there, and the user asked to share it: share the one in the list
            // (with the key just typed, if there is one)
            if (own && shareKey) {
                val typed = key.trim()
                if (typed.isNotEmpty() && typed != cur[i].apiKey) {
                    cur[i] = cur[i].copy(apiKey = typed)
                    Store.saveSources(ctx, cur)
                }
                return shareWithKey(ctx, cur[i].url)
            }
            return "$name уже есть в списке" +
                if (cur[i].apiKey.isNotBlank()) ". Чтобы поделиться им, откройте его в «Активных» и нажмите «Поделиться…»" else ""
        }
        Dupes.copyOf(ctx, base)?.let { return "$name отдаёт то же самое, что $it, — это копия, добавлять её не нужно" }
        val src = Source(name, base, true, if (own) key.trim() else "")
        if (!Store.shareEnabled(ctx) && !Community.isPersonal(src)) {
            return "$name — публичный адрес. Без общего списка можно добавлять только личные серверы " +
                "(домашние или с API-ключом). Общий список включается на приставке в разделе «Загрузить»."
        }
        cur.add(src)
        Store.undismiss(ctx, src.url) // added again by hand: no longer "deleted"
        Store.saveSources(ctx, cur)
        Aggregator.probeNew(ctx, listOf(src))
        if (!own) Community.shareInBackground(ctx, src)
        else if (shareKey) Community.shareInBackground(ctx, src, withKey = true)
        return null
    }

    /** Shares a server with a key that is already in the list (its owner confirmed). */
    fun shareWithKey(ctx: Context, url: String): String? {
        if (!Store.shareEnabled(ctx)) return "Общий список выключен — включите его в разделе «Загрузить»"
        val src = Store.sources(ctx).firstOrNull { Store.normalizeUrl(it.url).equals(Store.normalizeUrl(url), true) }
            ?: return "Сервер не найден"
        if (!Community.canShareWithKey(src)) return "Делиться можно только сервером с ключом на интернет-адресе (не домашним)"
        return Community.shareInBackground(ctx, src, withKey = true)
    }

    /**
     * Shares a server without a key that the user added as their own (so it was not sent then).
     * Same checks as for any public address: a working JacRed, no 18+, at most twice a day each.
     */
    fun shareOpen(ctx: Context, url: String): String? {
        if (!Store.shareEnabled(ctx)) return "Общий список выключен — включите его в разделе «Загрузить»"
        val src = Store.sources(ctx).firstOrNull { Store.normalizeUrl(it.url).equals(Store.normalizeUrl(url), true) }
            ?: return "Сервер не найден"
        if (!Community.isShareable(src)) return "Делиться можно только сервером на интернет-адресе (не домашним и не дополнением Stremio)"
        return Community.shareInBackground(ctx, src)
    }

    /** The address as it will be stored. */
    fun baseUrl(input: String): String {
        val u = StremioAddon.fixScheme(input)
        // a home address typed without "http://" is almost always plain http (Jackett at home)
        val homeHost = u.substringBefore('/').substringBefore(':').lowercase()
        val home = !u.contains("://") && (homeHost == "localhost" || homeHost.endsWith(".local") ||
            Regex("(10|127)\\.\\d+\\.\\d+\\.\\d+|192\\.168\\.\\d+\\.\\d+|172\\.(1[6-9]|2\\d|3[01])\\.\\d+\\.\\d+").matches(homeHost))
        return Store.normalizeUrl(if (home) "http://$u" else u)
    }

    /**
     * After "Add": should the user be asked whether to share the server with everybody?
     * Only for one's own server with a key on an internet address, with the shared list on.
     */
    fun asksToShare(ctx: Context, input: String, own: Boolean, key: String): Boolean =
        own && key.isNotBlank() && input.isNotBlank() && Store.shareEnabled(ctx) &&
            Community.canShareWithKey(Source("", baseUrl(input), apiKey = key.trim()))

    /** Switches a server on or off; a manual choice overrides the community mark. */
    fun toggle(ctx: Context, url: String) {
        val cur = Store.sources(ctx).map {
            if (Store.normalizeUrl(it.url).equals(Store.normalizeUrl(url), true)) {
                // switched on by hand: no longer a known copy (marked again if it still copies)
                if (it.dupOf.isNotEmpty()) Dupes.forget(ctx, it)
                it.copy(enabled = !it.enabled, communityOff = false, dupOf = "")
            } else it
        }
        Store.saveSources(ctx, cur)
    }

    /** Removes a server; the shared list will not bring it back. */
    fun remove(ctx: Context, url: String) {
        val cur = Store.sources(ctx).filterNot { Store.normalizeUrl(it.url).equals(Store.normalizeUrl(url), true) }
        Store.dismiss(ctx, url)
        Store.saveSources(ctx, cur)
    }

    /** What the state column shows for a server. */
    fun state(src: Source, now: Long = System.currentTimeMillis()): Pair<String, Level> {
        val st = Aggregator.states[src.name]
        return when {
            src.dupOf.isNotEmpty() -> "Копия ${src.dupOf}" to Level.OFF
            src.communityOff -> "Не работает у других" to Level.BAD
            !src.enabled -> "Выключен" to Level.OFF
            st != null && st.rateLimitedUntil > now ->
                "Пауза ${(st.rateLimitedUntil - now) / 60000 + 1} мин · ${if (st.lastError?.contains("403") == true) "403" else "429"}" to Level.WARN
            st == null || st.lastAt == 0L -> "Не проверялся" to Level.NONE
            st.benchedUntil > now -> "Отдыхает ${(st.benchedUntil - now) / 60000 + 1} мин" to Level.WARN
            st.lastError != null -> "Ошибка" to Level.WARN
            else -> "Работает" to Level.OK
        }
    }
}
