package com.orderassistant.catalog

import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue
import java.nio.file.Path

/** A product option with its values ("Length": 12 inch, 14 inch). */
data class CatalogOption(val name: String, val values: List<String>)

data class Product(
    val id: String,
    val name: String,
    val aliases: List<String> = emptyList(),
    /** Phase C.1: named options. A JSON catalog may give `variants` (colours) and `sizes` instead, as before. */
    val options: List<CatalogOption> = emptyList(),
    val variants: List<String> = emptyList(),
    val sizes: List<String> = emptyList(),
    /**
     * Not used for pricing. In eval/catalog.json it is in GHS (major units); catalogs built from the database
     * carry minor units. The app prices orders from the database only (shop.Pricing), never from here.
     */
    val price: Long,
    /** Phase C.6: how it's sold (sample catalogs per shop type); null = counted stock. */
    val selling: com.orderassistant.shop.Selling? = null,
) {
    /** [options], or the older colours/sizes as "Colour" and "Size" options. */
    val allOptions: List<CatalogOption> get() = options.ifEmpty {
        listOfNotNull(
            variants.takeIf { it.isNotEmpty() }?.let { CatalogOption("Colour", it) },
            sizes.takeIf { it.isNotEmpty() }?.let { CatalogOption("Size", it) },
        )
    }
}

data class Catalog(
    val businessName: String,
    val currency: String,
    val deliveryAreas: List<String> = emptyList(),
    val products: List<Product>,
    /** Where the shop sells and what its customers speak; filled into the prompts (Phase S, per business). */
    val country: String = "Ghana",
    val languages: List<String> = listOf("English", "Twi", "Ghanaian Pidgin"),
    /** Phase C.6: a [com.orderassistant.shop.ShopType] name; the dev seed applies its preset. */
    val shopType: String? = null,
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
            if (p.allOptions.isEmpty()) append("; no options")
            p.allOptions.forEach { append("; ${it.name.lowercase()}: ${it.values.joinToString(", ")}") }
        }
    }

    /** Short vocabulary hint for the listener: product words and place names. */
    fun vocabularyHint(): String {
        val words = products.flatMap { p -> listOf(p.name) + p.aliases + p.allOptions.flatMap { o -> o.values.filter(::isWordy) } }.distinct()
        return "Products: ${words.joinToString(", ")}. Places: ${deliveryAreas.joinToString(", ")}."
    }

    companion object {
        private val LETTER_SIZE = Regex("(?i)x{0,4}s|m|x{0,4}l|\\d?xl")

        /** Option values that are words ("black", "body wave"), not numbers ("42") or letter sizes ("M", "XL"). */
        fun isWordy(value: String): Boolean =
            value.any(Char::isLetter) && value.firstOrNull()?.isDigit() != true && !LETTER_SIZE.matches(value.trim())

        fun load(path: Path): Catalog = jacksonObjectMapper().readValue(path.toFile())
    }
}
