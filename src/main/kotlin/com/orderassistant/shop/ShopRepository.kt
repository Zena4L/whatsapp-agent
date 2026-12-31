package com.orderassistant.shop

import com.orderassistant.sql.strings

import com.orderassistant.delivery.DeliveryCoverage
import com.orderassistant.delivery.DeliveryRules
import com.orderassistant.catalog.Catalog
import com.orderassistant.domain.Business
import com.orderassistant.domain.Variant
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@Repository
@Profile("!eval")
@Transactional
class ShopRepository(private val jdbc: JdbcClient) {

    /** The kind of shop the seller started from (Phase C.6), or null for shops from before presets. */
    fun shopType(businessId: UUID): ShopType? =
        jdbc.sql("SELECT shop_type FROM business WHERE id = :b").param("b", businessId).query(String::class.java).optional().orElse(null).let(ShopType::of)

    /** Just the voice and wording (Phase C.5), for pages that send one message to a customer. */
    fun wording(businessId: UUID): Wording =
        jdbc.sql("SELECT voice::text AS voice, messages::text AS messages FROM business WHERE id = :b").param("b", businessId)
            .query { rs, _ -> wording(rs.getString("voice"), rs.getString("messages")) }.optional().orElse(Wording())

    /** Just the shop rules (Phase C.4), for pages that need one rule and not the whole shop. */
    fun rules(businessId: UUID): ShopRules =
        rules(jdbc.sql("SELECT rules::text FROM business WHERE id = :b").param("b", businessId).query(String::class.java).optional().orElse(null))

    /** Loads the shop's profile, active products with their variants, and delivery zones. */
    fun load(business: Business): ShopContext {
        data class Profile(val description: String?, val policies: String?, val delivery: DeliveryRules, val hours: List<DayHours>, val capacity: Int, val rules: ShopRules, val wording: Wording)
        val profile = jdbc.sql(
            "SELECT description, policies, delivery_coverage, station_fee_minor, opening_hours::text AS hours, service_capacity, rules::text AS rules, voice::text AS voice, messages::text AS messages FROM business WHERE id = :b",
        )
            .param("b", business.id)
            .query { rs, _ ->
                Profile(
                    rs.getString("description"), rs.getString("policies"),
                    DeliveryRules(DeliveryCoverage.valueOf(rs.getString("delivery_coverage")), rs.getLong("station_fee_minor")),
                    hours(rs.getString("hours")), rs.getInt("service_capacity"), rules(rs.getString("rules")),
                    wording(rs.getString("voice"), rs.getString("messages")),
                )
            }
            .single()
        val now = java.time.Instant.now()
        val bookings = jdbc.sql(
            """
            SELECT scheduled_at, scheduled_end FROM customer_order
            WHERE business_id = :b AND status IN (:confirmed) AND scheduled_end > :now AND scheduled_at < :until
            """.trimIndent(),
        ).param("b", business.id).param("confirmed", CONFIRMED_STATUSES)
            .param("now", java.sql.Timestamp.from(now)).param("until", java.sql.Timestamp.from(now.plus(java.time.Duration.ofDays(Slots.HORIZON_DAYS + 1))))
            .query { rs, _ -> BusyRange(rs.getTimestamp("scheduled_at").toInstant(), rs.getTimestamp("scheduled_end").toInstant()) }.list()
        val variants = jdbc.sql(
            "SELECT id, business_id, product_id, option_values, stock, reserved FROM variant WHERE business_id = :b AND active",
        ).param("b", business.id)
            .query { rs, _ ->
                Variant(
                    rs.getObject("id", UUID::class.java), rs.getObject("business_id", UUID::class.java),
                    rs.getObject("product_id", UUID::class.java), rs.strings("option_values"),
                    rs.getInt("stock"), rs.getInt("reserved"),
                )
            }.list().groupBy { it.productId }
        // Made-to-order quantities confirmed today (Ghana time is UTC), for daily limits.
        val today = jdbc.sql(
            """
            SELECT v.product_id, sum(i.qty) AS qty
            FROM order_item i JOIN variant v ON v.id = i.variant_id JOIN customer_order o ON o.id = i.order_id
            WHERE i.business_id = :b AND o.status IN (:confirmed) AND o.created_at >= date_trunc('day', now() AT TIME ZONE 'Africa/Accra') AT TIME ZONE 'Africa/Accra'
            GROUP BY v.product_id
            """.trimIndent(),
        ).param("b", business.id).param("confirmed", CONFIRMED_STATUSES)
            .query { rs, _ -> rs.getObject("product_id", UUID::class.java) to rs.getInt("qty") }.list().toMap()
        val products = jdbc.sql(
            """
            SELECT id, code, name, aliases, description, price_minor, wa_retailer_id, option_names, $SELLING_COLUMNS
            FROM product WHERE business_id = :b AND active ORDER BY created_at, code
            """.trimIndent(),
        ).param("b", business.id)
            .query { rs, _ ->
                val id = rs.getObject("id", UUID::class.java)
                @Suppress("UNCHECKED_CAST")
                val aliases = (rs.getArray("aliases").array as Array<String>).toList()
                ShopProduct(
                    id, rs.getString("code"), rs.getString("name"), aliases, rs.getString("description"),
                    rs.getLong("price_minor"), rs.getString("wa_retailer_id"), sortVariants(variants[id].orEmpty()),
                    rs.strings("option_names"), selling(rs), today[id] ?: 0,
                )
            }.list()
        val zones = jdbc.sql("SELECT id, name, aliases, fee_minor FROM delivery_zone WHERE business_id = :b AND active ORDER BY name")
            .param("b", business.id)
            .query { rs, _ ->
                @Suppress("UNCHECKED_CAST")
                val aliases = (rs.getArray("aliases").array as Array<String>).toList()
                DeliveryZone(rs.getObject("id", UUID::class.java), rs.getString("name"), aliases, rs.getLong("fee_minor"))
            }.list()
        return ShopContext(business, profile.description, profile.policies, products, zones, profile.delivery, profile.hours, profile.capacity, bookings, now, profile.rules, profile.wording.voice, profile.wording.messages)
    }

    /**
     * Dev only: fills an empty shop from a catalog file (eval/catalog.json, prices in GHS).
     * Every combination of option values gets [stockPerVariant]; every delivery area gets [deliveryFeeMinor].
     * Does nothing if the business already has products.
     */
    @Transactional
    fun seedIfEmpty(businessId: UUID, catalog: Catalog, stockPerVariant: Int, deliveryFeeMinor: Long, description: String?, policies: String?): Boolean {
        val existing = jdbc.sql("SELECT count(*) FROM product WHERE business_id = :b").param("b", businessId).query(Long::class.java).single()
        if (existing > 0) return false
        jdbc.sql("UPDATE business SET description = :d, policies = :p WHERE id = :b")
            .param("d", description).param("p", policies).param("b", businessId).update()
        for (p in catalog.products) {
            val productId = UUID.randomUUID()
            val options = p.allOptions
            jdbc.sql(
                "INSERT INTO product (id, business_id, code, name, aliases, price_minor, option_names) VALUES (:id, :b, :code, :name, :aliases, :price, :names)",
            ).param("id", productId).param("b", businessId).param("code", p.id).param("name", p.name)
                .param("aliases", p.aliases.toTypedArray()).param("price", p.price * 100)
                .param("names", options.map { it.name }.toTypedArray()).update()
            p.selling?.let { s ->
                jdbc.sql(
                    """
                    UPDATE product SET selling_mode = :m, lead_days = :lead, daily_cap = :cap, arrives_in_days = :days, deposit_percent = :dep,
                                       detail_names = :details, duration_minutes = :mins, service_at = :at WHERE id = :id
                    """.trimIndent(),
                ).param("m", s.mode.name).param("lead", s.leadDays).param("cap", s.dailyCap).param("days", s.arrivesInDays)
                    .param("dep", s.depositPercent).param("details", s.details.toTypedArray()).param("mins", s.durationMinutes)
                    .param("at", s.serviceAt.name).param("id", productId).update()
            }
            val stock = if (p.selling == null || p.selling.mode == SellingMode.STOCK) stockPerVariant else if (p.selling.mode == SellingMode.ONE_OFF) 1 else 0
            for (values in combinations(options.map { it.values })) {
                jdbc.sql(
                    "INSERT INTO variant (id, business_id, product_id, option_values, stock) VALUES (:id, :b, :p, :v, :stock)",
                ).param("id", UUID.randomUUID()).param("b", businessId).param("p", productId)
                    .param("v", values.toTypedArray()).param("stock", stock).update()
            }
        }
        for (area in catalog.deliveryAreas) {
            jdbc.sql("INSERT INTO delivery_zone (id, business_id, name, fee_minor) VALUES (:id, :b, :n, :f)")
                .param("id", UUID.randomUUID()).param("b", businessId).param("n", area).param("f", deliveryFeeMinor).update()
        }
        ShopType.of(catalog.shopType)?.let { Presets.apply(jdbc, businessId, Presets.of(it)) }
        return true
    }

    companion object {
        const val SELLING_COLUMNS = "selling_mode, lead_days, daily_cap, arrives_in_days, arrives_on, deposit_percent, detail_names, price_breaks::text AS price_breaks, duration_minutes, service_at"

        /** A business row's opening hours (JSON), in day order. */
        /** The shop rules; keys a newer or older version doesn't know are ignored, missing ones take the defaults. */
        fun rules(json: String?): ShopRules = json?.let { runCatching { mapper.readValue(it, ShopRules::class.java) }.getOrNull() } ?: ShopRules()
        fun rulesJson(rules: ShopRules): String = mapper.writeValueAsString(rules)

        /** Voice and wording from their JSON; unknown message keys (from a newer version) are skipped. */
        fun wording(voice: String?, messages: String?): Wording = Wording(
            voice?.let { runCatching { mapper.readValue(it, BotVoice::class.java) }.getOrNull() } ?: BotVoice(),
            messages?.let { runCatching { mapper.readValue(it, Map::class.java) }.getOrNull() }.orEmpty()
                .mapNotNull { (k, v) -> MessageKey.of(k.toString())?.let { key -> (v as? String)?.let { key to it } } }.toMap(),
        )
        fun json(value: Any): String = mapper.writeValueAsString(value)
        fun hours(json: String): List<DayHours> = mapper.readValue(json, Array<DayHours>::class.java).toList().sortedBy { it.day }
        private val mapper = tools.jackson.module.kotlin.jacksonObjectMapper()

        /** A product row's selling terms (select [SELLING_COLUMNS]). */
        fun selling(rs: java.sql.ResultSet): Selling = Selling(
            mode = SellingMode.valueOf(rs.getString("selling_mode")),
            leadDays = rs.getObject("lead_days") as Int?,
            dailyCap = rs.getObject("daily_cap") as Int?,
            arrivesInDays = rs.getObject("arrives_in_days") as Int?,
            arrivesOn = rs.getDate("arrives_on")?.toLocalDate(),
            depositPercent = rs.getInt("deposit_percent"),
            details = rs.strings("detail_names"),
            priceBreaks = mapper.readValue(rs.getString("price_breaks"), Array<PriceBreak>::class.java).toList().sortedBy { it.minQty },
            durationMinutes = rs.getObject("duration_minutes") as Int?,
            serviceAt = ServiceAt.valueOf(rs.getString("service_at")),
        )

        private val letterOrder = listOf("XS", "S", "M", "L", "XL", "XXL")

        /** Every combination of one value per option ([[]] for a product without options): the variants to create. */
        fun combinations(values: List<List<String>>): List<List<String>> =
            values.fold(listOf(emptyList())) { acc, vs -> acc.flatMap { prefix -> vs.map { prefix + it } } }

        /**
         * Values in a sensible order, option by option: letter sizes S, M, L..., then numbers (40, 41, 12 inch, 128GB),
         * then words alphabetically, so lists shown to customers read naturally.
         */
        fun sortVariants(vs: List<Variant>): List<Variant> = vs.sortedWith { a, b ->
            a.values.zip(b.values).map { (x, y) -> compareValuesBy(x, y, ::valueRank, String::lowercase) }.firstOrNull { it != 0 } ?: 0
        }

        private fun valueRank(value: String): Double {
            letterOrder.indexOf(value.uppercase()).takeIf { it >= 0 }?.let { return it.toDouble() }
            if (value.firstOrNull()?.isDigit() != true) return 10_000.0
            return Regex("^\\d+(\\.\\d+)?").find(value)?.value?.toDoubleOrNull()?.plus(100) ?: 10_000.0
        }
    }
}
