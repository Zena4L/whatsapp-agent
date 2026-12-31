package com.orderassistant.shop

import com.orderassistant.catalog.Catalog
import com.orderassistant.delivery.DeliveryChoice
import com.orderassistant.delivery.DeliveryResolver
import com.orderassistant.delivery.DeliveryCoverage
import com.orderassistant.delivery.DeliveryRules
import com.orderassistant.delivery.Pin
import com.orderassistant.domain.Business
import com.orderassistant.domain.Variant
import java.util.UUID

data class ShopProduct(
    val id: UUID,
    val code: String,
    val name: String,
    val aliases: List<String>,
    val description: String?,
    val priceMinor: Long,
    val waRetailerId: String?,
    val variants: List<Variant>,
) {
    /** Colours in catalog order; empty when the product has no colour options. */
    val colours: List<String> get() = variants.mapNotNull { it.colour }.distinct()
    val sizes: List<String> get() = variants.mapNotNull { it.size }.distinct()

    fun variant(colour: String?, size: String?): Variant? =
        variants.firstOrNull { it.colour.equals(colour, ignoreCase = true) && it.size.equals(size, ignoreCase = true) }

    fun available(): Int = variants.sumOf { it.available }
}

/** An area the shop delivers to itself ("East Legon"), with its fee. */
data class DeliveryZone(val id: UUID, val name: String, val aliases: List<String>, val feeMinor: Long)

/**
 * P3.3: everything the agent may state about the shop, loaded from the database for each message.
 * Prices, stock and fees come from here, never from the LLM.
 */
data class ShopContext(
    val business: Business,
    val description: String?,
    val policies: String?,
    val products: List<ShopProduct>,
    val zones: List<DeliveryZone>,
    /** Nationwide by bus, or only [zones] (P D.7). */
    val delivery: DeliveryRules = DeliveryRules.SPECIFIC_LOCATIONS,
) {
    fun product(code: String?): ShopProduct? = products.firstOrNull { it.code.equals(code, ignoreCase = true) }
    fun product(id: UUID): ShopProduct? = products.firstOrNull { it.id == id }

    /** Where the customer wants delivery, priced by the shop's rules; null when they haven't said. */
    fun delivery(said: String?, pin: Pin? = null): DeliveryChoice? = resolver.resolve(said, this, pin)

    /** The shop delivers nowhere: specific locations, but none listed. */
    val deliversNowhere: Boolean get() = zones.isEmpty() && delivery.coverage == DeliveryCoverage.SPECIFIC_LOCATIONS

    val nationwide: Boolean get() = delivery.coverage == DeliveryCoverage.NATIONWIDE
    val areas: List<DeliveryZone> get() = zones

    /** The same catalog shape the extractor and resolver use in the eval (product id = code). No prices. */
    fun catalog(): Catalog = Catalog(
        businessName = business.name,
        currency = business.currency,
        country = business.country,
        languages = business.languages,
        deliveryAreas = areas.map { it.name },
        products = products.map { p ->
            com.orderassistant.catalog.Product(
                id = p.code, name = p.name, aliases = p.aliases, variants = p.colours, sizes = p.sizes, price = p.priceMinor,
            )
        },
    )

    /** Every amount the assistant may mention: product prices and delivery fees (output guardrail, P3.6). */
    fun knownAmountsMinor(): Set<Long> =
        (products.map { it.priceMinor } + zones.map { it.feeMinor } + listOfNotNull(delivery.stationFeeMinor.takeIf { nationwide })).toSet()

    private companion object {
        val resolver by lazy { DeliveryResolver() }
    }
}
