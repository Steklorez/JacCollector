package com.jaccollector

/**
 * Place for servers that need to be asked in their own way. This public version knows none:
 * every server gets the plain Jackett request (see Aggregator.searchBody). A private build may
 * put its own Wire.kt into app/src/hidden (not in git), which then replaces this file.
 */
object Wire {
    /** The body of the answer, or null when the server needs no special treatment. */
    @Suppress("UNUSED_PARAMETER")
    fun search(base: String, apiKey: String, params: List<Pair<String, String>>,
               connectMs: Int, beforeNext: () -> Boolean): String? = null
}
