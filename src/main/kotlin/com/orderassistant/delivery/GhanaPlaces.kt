package com.orderassistant.delivery

import java.text.Normalizer
import kotlin.math.cos

/** A town, neighbourhood, district or landmark in Ghana, or a whole region ([isRegion]). */
data class Place(
    val name: String,
    val region: String,
    val lat: Double? = null,
    val lng: Double? = null,
    val population: Long = 0,
    val isRegion: Boolean = false,
) {
    /** How the place is shown to customers and sellers: "Takoradi, Western" or just "Volta Region". */
    val label: String get() = if (isRegion) "$name Region" else "$name, $region"
}

/** A WhatsApp location pin. */
data class Pin(val lat: Double, val lng: Double, val name: String? = null, val address: String? = null)

/**
 * P D.1: Ghana's places, bundled with the app (GeoNames CC-BY 4.0 + a hand-made neighbourhood list, see
 * resources/geo/README.md). Turns what a customer typed, or a pin, into a place and its region. Pure code,
 * nothing leaves the app. Same-name places: the larger population wins (Decision Log).
 */
class GhanaPlaces private constructor(
    private val index: Map<String, List<Place>>,
    /** Keys worth a spelling-slip match: real towns and our own list, not the thousands of unnamed hamlets. */
    private val fuzzyKeys: List<String>,
    private val located: List<Place>,
) {
    /** Finds the place a customer means, or null. Understands "Adum, Kumasi", "near Accra Mall", "Takradi", "Volta region". */
    fun lookup(text: String, allowSpellingSlips: Boolean = true): Place? = Lookup.find(this, text, allowSpellingSlips)

    /** The nearest known town to a pin. */
    fun nearest(lat: Double, lng: Double): Place? {
        val k = cos(Math.toRadians(lat))
        return located.minByOrNull { p ->
            val dLat = p.lat!! - lat
            val dLng = (p.lng!! - lng) * k
            dLat * dLat + dLng * dLng
        }
    }

    internal fun exact(key: String): List<Place> = index[key].orEmpty()
    internal fun fuzzyCandidates(): List<String> = fuzzyKeys

    companion object {
        val REGIONS = listOf(
            "Greater Accra", "Ashanti", "Western", "Central", "Eastern", "Volta", "Northern", "Upper East", "Upper West",
            "Bono", "Bono East", "Ahafo", "Oti", "North East", "Savannah", "Western North",
        )

        /** The bundled list, loaded once. */
        val default: GhanaPlaces by lazy { load() }

        fun norm(s: String): String =
            Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
                .replace(Regex("\\p{M}+"), "")
                .replace(Regex("[^a-z0-9]+"), " ")
                .trim()

        private fun load(): GhanaPlaces {
            val entries = mutableListOf<Pair<Place, List<String>>>()
            resource("geo/gh-places.tsv").forEach { line ->
                val c = line.split('\t')
                if (c.size < 5) return@forEach
                val place = Place(c[0], c[1], c[2].toDoubleOrNull(), c[3].toDoubleOrNull(), c[4].toLongOrNull() ?: 0)
                entries += place to c.getOrNull(5).orEmpty().split('|').filter { it.isNotBlank() }
            }
            resource("geo/gh-places-extra.tsv").forEach { line ->
                if (line.startsWith("#")) return@forEach
                val c = line.split('\t')
                if (c.size < 2) return@forEach
                // Our own list names well-known areas: rank them above same-name hamlets.
                entries += Place(c[0], c[1], population = EXTRA_POPULATION) to c.getOrNull(2).orEmpty().split('|').filter { it.isNotBlank() }
            }
            return of(entries)
        }

        private fun resource(path: String): List<String> =
            (GhanaPlaces::class.java.classLoader.getResourceAsStream(path) ?: error("Missing resource $path"))
                .bufferedReader(Charsets.UTF_8).readLines().filter { it.isNotBlank() }

        /** Builds the index from places and their other names (also used by tests with a small list). */
        fun of(entries: List<Pair<Place, List<String>>>): GhanaPlaces = Builder.build(entries)

        const val EXTRA_POPULATION = 10_000L
    }

    private object Builder {
        fun build(entries: List<Pair<Place, List<String>>>): GhanaPlaces {
            val map = HashMap<String, MutableList<Place>>()
            val fuzzy = LinkedHashSet<String>()
            for ((place, aliases) in entries) {
                val keys = LinkedHashSet<String>()
                (listOf(place.name) + aliases).forEach { n ->
                    val k = norm(n)
                    if (k.isNotEmpty()) keys += k
                    // "Sekondi-Takoradi" is also "Takoradi"; "Medina Estates" stays whole (parts too generic).
                    if (n.contains('-')) n.split('-').map { norm(it) }.filter { it.length >= 4 }.forEach { keys += it }
                }
                for (k in keys) {
                    map.getOrPut(k) { mutableListOf() } += place
                    if (place.population > 0 && k.length >= 5) fuzzy += k
                }
            }
            for (r in REGIONS) {
                val region = Place(r, r, isRegion = true)
                map.getOrPut(norm(r)) { mutableListOf() }.add(0, region)
                map.getOrPut(norm("$r region")) { mutableListOf() }.add(0, region)
            }
            map.values.forEach { list -> list.sortWith(compareByDescending<Place> { it.isRegion }.thenByDescending { it.population }) }
            return GhanaPlaces(map, fuzzy.toList(), entries.map { it.first }.filter { it.lat != null && it.lng != null })
        }
    }
}

/** Reading a customer's free text as a place. */
private object Lookup {
    private val filler = setOf(
        "near", "around", "at", "in", "the", "to", "by", "opposite", "behind", "close", "off", "junction", "area",
        "please", "pls", "deliver", "delivery", "send", "it", "my", "house", "side", "region", "town", "city", "of",
    )

    fun find(g: GhanaPlaces, text: String, allowSpellingSlips: Boolean): Place? {
        val whole = GhanaPlaces.norm(text)
        if (whole.isEmpty()) return null
        val regionHint = regionIn(whole)
        fun pick(list: List<Place>): Place? =
            if (regionHint != null) list.firstOrNull { it.region == regionHint } ?: list.firstOrNull { it.isRegion && it.region == regionHint }
            else list.firstOrNull()

        // 1. The whole text is a place ("Takoradi", "La", "Volta region").
        pick(g.exact(whole))?.let { return it }
        // 2. A place inside a longer text: longest run of words first, then larger population.
        val words = whole.split(' ')
        for (n in minOf(words.size, 5) downTo 1) {
            val found = (0..words.size - n).mapNotNull { i ->
                val gram = words.subList(i, i + n)
                if (n == 1 && (gram[0] in filler || gram[0].length < 3)) return@mapNotNull null
                pick(g.exact(gram.joinToString(" ")))?.takeUnless { it.isRegion && regionHint != null && n == 1 && words.size > 1 }
            }
            // The biggest town decides the region; inside it, the most specific named place wins the label
            // ("Adum, Kumasi" -> Adum, Ashanti).
            val towns = found.filterNot { it.isRegion }
            towns.maxByOrNull { it.population }?.let { top ->
                return towns.filter { it.region == top.region && it.population > 0 }.minByOrNull { it.population } ?: top
            }
            found.firstOrNull()?.let { return it }
        }
        // 3. A spelling slip ("Takradi", "Kumase"), only against real towns.
        if (!allowSpellingSlips) return regionHint?.let { r -> g.exact(GhanaPlaces.norm(r)).firstOrNull { it.isRegion } }
        val tokens = words.filter { it !in filler && it.length >= 5 }
        val candidates = (listOf(whole) + tokens).distinct()
        var best: Pair<Place, Int>? = null
        for (c in candidates) {
            val maxDistance = if (c.length >= 9) 2 else 1
            for (key in g.fuzzyCandidates()) {
                if (kotlin.math.abs(key.length - c.length) > maxDistance) continue
                val d = distance(c, key, maxDistance)
                if (d <= maxDistance) {
                    val place = pick(g.exact(key)) ?: continue
                    val b = best
                    if (b == null || d < b.second || (d == b.second && place.population > b.first.population)) best = place to d
                }
            }
        }
        best?.let { return it.first }
        // 4. Only a region was named ("somewhere in Volta").
        return regionHint?.let { r -> g.exact(GhanaPlaces.norm(r)).firstOrNull { it.isRegion } }
    }

    private fun regionIn(whole: String): String? {
        val padded = " $whole "
        return GhanaPlaces.REGIONS.sortedByDescending { it.length }.firstOrNull { padded.contains(" ${GhanaPlaces.norm(it)} ") }
    }

    /** Damerau-Levenshtein (optimal string alignment), giving up early past [max]. */
    private fun distance(a: String, b: String, max: Int): Int {
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) {
            var rowMin = Int.MAX_VALUE
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                var v = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + cost)
                if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) v = minOf(v, d[i - 2][j - 2] + 1)
                d[i][j] = v
                rowMin = minOf(rowMin, v)
            }
            if (rowMin > max) return max + 1
        }
        return d[a.length][b.length]
    }
}
