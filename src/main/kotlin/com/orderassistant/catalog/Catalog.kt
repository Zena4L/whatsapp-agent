package com.orderassistant.catalog

import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue
import java.nio.file.Path

data class Product(
    val id: String,
    val name: String,
    val aliases: List<String> = emptyList(),
    val variants: List<String> = emptyList(),
    val sizes: List<String> = emptyList(),
    /**
     * Not used for pricing. In eval/catalog.json it is in GHS (major units); catalogs built from the database
     * carry minor units. The app prices orders from the database only (shop.Pricing), never from here.
     */
    val price: Long,
)

data class Catalog(
    val businessName: String,
    val currency: String,
    val deliveryAreas: List<String> = emptyList(),
    val products: List<Product>,
    /** Where the shop sells and what its customers speak; filled into the prompts (Phase S, per business). */
    val country: String = "Ghana",
    val languages: List<String> = listOf("English", "Twi", "Ghanaian Pidgin"),
) {
    /** "English, Twi and Ghanaian Pidgin". */
    fun languagesText(): String = when (languages.size) {
        0 -> "English"
        1 -> languages[0]
        else -> languages.dropLast(1).joinToString(", ") + " and " + languages.last()
    }

    fun product(id: String?): Product? = products.firstOrNull { it.id == id }

    /** Compact text for LLM prompts: ids, names, options. No prices (the LLM never decides them). */
    fun promptText(): String = products.joinToString("\n") { p ->
        buildString {
            append("- ${p.id}: ${p.name}")
            if (p.aliases.isNotEmpty()) append(" (also called: ${p.aliases.joinToString(", ")})")
            if (p.variants.isNotEmpty()) append("; colours/variants: ${p.variants.joinToString(", ")}")
            append(if (p.sizes.isNotEmpty()) "; sizes: ${p.sizes.joinToString(", ")}" else "; no sizes")
        }
    }

    /** Short vocabulary hint for the listener: product words and place names. */
    fun vocabularyHint(): String {
        val words = products.flatMap { listOf(it.name) + it.aliases + it.variants }.distinct()
        return "Products: ${words.joinToString(", ")}. Places: ${deliveryAreas.joinToString(", ")}."
    }

    companion object {
        fun load(path: Path): Catalog = jacksonObjectMapper().readValue(path.toFile())
    }
}
