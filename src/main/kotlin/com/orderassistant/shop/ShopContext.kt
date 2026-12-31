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

/** One choice a customer makes for a product ("Colour", "Length", "Storage"), with its values in display order. */
data class ProductOption(val name: String, val values: List<String>)

data class ShopProduct(
    val id: UUID,
    val code: String,
    val name: String,
    val aliases: List<String>,
    val description: String?,
    val priceMinor: Long,
    val waRetailerId: String?,
    val variants: List<Variant>,
    /** The product's option names in order (Phase C.1); each variant has one value per name. */
    val optionNames: List<String> = emptyList(),
    /** How it's sold, custom details and quantity prices (Phase C.2). */
    val selling: Selling = Selling(),
    /** MADE_TO_ORDER: how many were ordered (confirmed) today, against [Selling.dailyCap]. */
    val orderedToday: Int = 0,
) {
    val mode: SellingMode get() = selling.mode
    val isService: Boolean get() = mode == SellingMode.SERVICE
    /** SERVICE: minutes one takes (an hour when the seller didn't say). */
    val minutes: Int get() = selling.durationMinutes ?: Slots.DEFAULT_DURATION

    /** Can [qty] of variant [v] be ordered now? Stock counts only for STOCK and ONE_OFF. */
    fun canSell(v: Variant, qty: Int = 1): Boolean = !mode.tracksStock || v.available >= qty

    /** For a made-to-order product with a daily limit: how many more can be ordered today; null = no limit. */
    val leftToday: Int? get() = selling.dailyCap?.takeIf { mode == SellingMode.MADE_TO_ORDER }?.let { (it - orderedToday).coerceAtLeast(0) }

    /** The unit price for [qty] of this product in one order (quantity prices, from the database). */
    fun unitPrice(qty: Int): Long = selling.unitPrice(priceMinor, qty)

    /** Can anything of it be ordered right now? */
    val onSale: Boolean get() = variants.any { canSell(it) } && leftToday != 0

    /** Each option with the values its variants have, in variant (display) order. */
    val options: List<ProductOption> get() = optionNames.mapIndexed { i, name ->
        ProductOption(name, variants.mapNotNull { it.values.getOrNull(i) }.distinct())
    }

    /** The variant with exactly these values (one per option, matched ignoring case). */
    fun variant(values: List<String?>): Variant? =
        if (values.size != optionNames.size || values.any { it == null }) null
        else variants.firstOrNull { v -> v.values.size == values.size && v.values.zip(values).all { (a, b) -> a.equals(b, ignoreCase = true) } }

    /**
     * What the customer chose, per option: for each option, the first of [said] that is one of its values (compared
     * with the size normaliser, so "forty two" = "42" and "body-wave" = "Body wave"); null where nothing matched.
     */
    fun chosen(said: List<String>): List<String?> = options.map { o -> said.firstNotNullOfOrNull { s -> o.match(s) } }

    fun available(): Int = variants.sumOf { it.available }

    /** "Black 41" for a variant on the seller's pages; "Stock" for a product without options. */
    fun label(v: Variant): String = v.values.joinToString(" ").ifEmpty { "Stock" }
}

/** The option's own spelling of [said], or null when it isn't one of its values. */
fun ProductOption.match(said: String?): String? {
    if (said.isNullOrBlank()) return null
    values.firstOrNull { it.equals(said.trim(), ignoreCase = true) }?.let { return it }
    val key = com.orderassistant.intent.CatalogResolver.sizeKey(said)
    return values.firstOrNull { com.orderassistant.intent.CatalogResolver.sizeKey(it) == key }
}

/**
 * "black, size 42" / "128GB storage": a variant's values for a customer. A value starting with a digit gets its
 * option's name ("size 42", "length 14 inch"), so a bare number never reads as a quantity; other values stand alone.
 */
fun describeOptions(names: List<String>, values: List<String>): String =
    values.mapIndexed { i, v ->
        val name = names.getOrNull(i)
        if (name != null && !Catalog.isWordy(v)) "${name.lowercase()} $v" else v
    }.joinToString(", ")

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
    /** When services can be booked (Phase C.3); empty = no bookings taken. */
    val hours: List<DayHours> = emptyList(),
    /** How many customers can be served at the same time. */
    val capacity: Int = 1,
    /** Confirmed bookings from now on, which take places in [Slots]. */
    val bookings: List<BusyRange> = emptyList(),
    /** When this context was loaded: "now" for free slots, so routing stays a pure function of the context. */
    val now: java.time.Instant = java.time.Instant.now(),
    /** The seller's shop rules (Phase C.4). */
    val rules: ShopRules = ShopRules(),
    /** How the assistant sounds (Phase C.5). */
    val voice: BotVoice = BotVoice(),
    /** The seller's own wording for customer messages; a missing key uses [MessageKey.default]. */
    val messages: Map<MessageKey, String> = emptyMap(),
) {
    /** The shop's voice and wording on a context built without them (pages that only send one message). */
    fun withWording(w: Wording): ShopContext = copy(voice = w.voice, messages = w.messages)
    /** Inside opening hours (always, when none are set). */
    val isOpen: Boolean get() = OpenHours.isOpen(hours, now)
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
                id = p.code, name = p.name, aliases = p.aliases, price = p.priceMinor,
                options = p.options.map { com.orderassistant.catalog.CatalogOption(it.name, it.values) },
            )
        },
    )

    /** Every amount the assistant may mention: product prices and delivery fees (output guardrail, P3.6). */
    fun knownAmountsMinor(): Set<Long> =
        (products.flatMap { p -> listOf(p.priceMinor) + p.selling.priceBreaks.map { it.priceMinor } } + zones.map { it.feeMinor } + listOfNotNull(delivery.stationFeeMinor.takeIf { nationwide }) +
            listOfNotNull(rules.minimumOrderMinor.takeIf { it > 0 })).toSet()

    private companion object {
        val resolver by lazy { DeliveryResolver() }
    }
}
