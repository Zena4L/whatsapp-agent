package com.orderassistant.console

import com.orderassistant.agent.PromptText

import com.orderassistant.shop.PriceBreak
import com.orderassistant.shop.ProductOption
import com.orderassistant.shop.Selling
import com.orderassistant.shop.SellingMode
import com.orderassistant.shop.ShopRepository
import com.orderassistant.sql.strings

import com.orderassistant.delivery.DeliveryCoverage
import com.orderassistant.delivery.DeliveryRules
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

data class ShopProfile(
    val name: String,
    val description: String?,
    val policies: String?,
    val country: String,
    val languages: List<String>,
    val handoffPhone: String?,
    val currency: String,
    val agentEnabled: Boolean,
    val connectRequestedAt: Instant?,
    val testOrderConfirmedAt: Instant?,
    val delivery: DeliveryRules = DeliveryRules.NATIONWIDE,
)

data class ProfileForm(
    var name: String = "",
    var description: String = "",
    var policies: String = "",
    var country: String = "Ghana",
    var languages: String = "English, Twi, Ghanaian Pidgin",
    var handoffPhone: String = "",
)

/** A product as the seller edits it. Price in minor units; one stock number for each new combination of options. */
data class ProductInput(
    val id: UUID?,
    val name: String,
    val priceMinor: Long,
    val aliases: List<String>,
    /** Up to [ProductOptions.MAX] named options, already cleaned by [ProductOptions.clean]. */
    val options: List<ProductOption>,
    /** Stock for options that don't exist yet. */
    val stock: Int,
    /** Edit form: each existing option's stock as the page showed it and as the seller left it, by variant id. */
    val variantStock: Map<UUID, StockEdit> = emptyMap(),
    /** CSV import with a stock column: every existing option is set to this (never below what orders reserved). */
    val existingStock: Int? = null,
    /** How it's sold, details and quantity prices (Phase C.2); null keeps the product's terms (CSV import), or STOCK for a new one. */
    val selling: Selling? = null,
)

/**
 * Phase C.2: the product form's selling terms as typed, checked. Only the fields of the chosen mode are kept.
 * Returns the terms, or a message for the seller.
 */
object SellingTerms {
    private val breakPattern = Regex("""^(\d+)\s*\+?\s*(?:=|:|for|at|@)?\s*(?:[A-Za-z]{3}\s*)?(\d+(?:\.\d{1,2})?)$""")

    fun clean(params: Map<String, String>, listPriceMinor: Long): Result<Selling> {
        fun fail(message: String) = Result.failure<Selling>(IllegalArgumentException(message))
        fun number(key: String): Int? = params[key]?.trim()?.ifEmpty { null }?.toIntOrNull()
        fun bad(key: String) = params[key]?.trim()?.isNotEmpty() == true && number(key) == null
        val mode = runCatching { SellingMode.valueOf(params["selling_mode"].orEmpty().ifBlank { "STOCK" }) }.getOrNull() ?: return fail("Choose how this product is sold.")
        for ((key, label) in listOf("lead_days" to "Ready in", "daily_cap" to "Most per day", "arrives_in_days" to "Arrives in", "deposit_percent" to "Deposit", "duration_minutes" to "Takes")) {
            if (bad(key)) return fail("$label must be a whole number.")
        }
        val details = ShopAdminRepository.splitList(params["details"].orEmpty())
            .map { it.replace(Regex("[:|]"), " ").replace(Regex("\\s+"), " ").trim().take(60) }.filter { it.isNotEmpty() }.distinctBy(String::lowercase)
        if (details.size > Selling.MAX_DETAILS) return fail("Ask for up to ${Selling.MAX_DETAILS} details per product.")
        val breaks = ShopAdminRepository.splitList(params["price_breaks"].orEmpty()).map { raw ->
            val m = breakPattern.find(raw.trim()) ?: return fail("Write quantity prices like \"6+ 20, 12+ 18\" (6 or more at 20 each).")
            val price = ProductCsv.parsePrice(m.groupValues[2]) ?: return fail("Write quantity prices like \"6+ 20, 12+ 18\".")
            PriceBreak(m.groupValues[1].toInt(), price)
        }.sortedBy { it.minQty }
        when {
            breaks.size > Selling.MAX_BREAKS -> return fail("Up to ${Selling.MAX_BREAKS} quantity prices per product.")
            breaks.any { it.minQty < 2 } -> return fail("A quantity price starts at 2 or more.")
            breaks.map { it.minQty }.distinct().size < breaks.size -> return fail("Each quantity price needs a different quantity.")
            breaks.any { it.priceMinor <= 0 || it.priceMinor >= listPriceMinor } -> return fail("A quantity price must be lower than the normal price.")
            breaks.zipWithNext().any { (a, b) -> b.priceMinor > a.priceMinor } -> return fail("Bigger quantities can't cost more each.")
        }
        val base = Selling(mode = mode, details = details, priceBreaks = breaks)
        return when (mode) {
            SellingMode.STOCK, SellingMode.ONE_OFF -> Result.success(base)
            SellingMode.MADE_TO_ORDER -> {
                val lead = number("lead_days")
                val cap = number("daily_cap")
                when {
                    lead != null && lead !in 0..365 -> fail("Ready in: between 0 (same day) and 365 days.")
                    cap != null && cap !in 1..100_000 -> fail("Most per day must be 1 or more, or left empty for no limit.")
                    else -> Result.success(base.copy(leadDays = lead, dailyCap = cap))
                }
            }
            SellingMode.PRE_ORDER -> {
                val days = number("arrives_in_days")
                val on = params["arrives_on"]?.trim()?.ifEmpty { null }?.let { runCatching { java.time.LocalDate.parse(it) }.getOrNull() ?: return fail("Arrives on must be a date.") }
                val deposit = number("deposit_percent") ?: 0
                when {
                    days != null && days !in 1..365 -> fail("Arrives in: between 1 and 365 days.")
                    days == null && on == null -> fail("Say when a pre-order arrives: in how many days, or the date.")
                    deposit !in 0..100 -> fail("Deposit is a percent, from 0 to 100.")
                    else -> Result.success(base.copy(arrivesInDays = days, arrivesOn = on, depositPercent = deposit))
                }
            }
            SellingMode.SERVICE -> {
                val minutes = number("duration_minutes") ?: return fail("Say how long the service takes, in minutes.")
                val at = runCatching { com.orderassistant.shop.ServiceAt.valueOf(params["service_at"].orEmpty().ifBlank { "SHOP" }) }.getOrNull()
                    ?: return fail("Choose where the service is done.")
                when {
                    minutes !in 5..1440 -> fail("Takes: between 5 minutes and 24 hours (1440 minutes).")
                    breaks.isNotEmpty() -> fail("Quantity prices are for goods, not services.")
                    else -> Result.success(base.copy(durationMinutes = minutes, serviceAt = at))
                }
            }
        }
    }
}

/** The product form's selling fields, filled from a product being edited (or the defaults for a new one). */
data class SellingForm(
    val mode: String = SellingMode.STOCK.name,
    val leadDays: String = "",
    val dailyCap: String = "",
    val arrivesInDays: String = "",
    val arrivesOn: String = "",
    val depositPercent: String = "",
    val details: String = "",
    val priceBreaks: String = "",
    val durationMinutes: String = "",
    val serviceAt: String = "SHOP",
) {
    companion object {
        fun of(s: Selling?, money: (Long) -> String): SellingForm = if (s == null) SellingForm() else SellingForm(
            s.mode.name, s.leadDays?.toString().orEmpty(), s.dailyCap?.toString().orEmpty(), s.arrivesInDays?.toString().orEmpty(),
            s.arrivesOn?.toString().orEmpty(), s.depositPercent.takeIf { it > 0 }?.toString().orEmpty(), s.details.joinToString(", "),
            s.priceBreaks.joinToString(", ") { "${it.minQty}+ ${money(it.priceMinor)}" },
            s.durationMinutes?.toString().orEmpty(), s.serviceAt.name,
        )

        /** Phase C.6: a new product's form for the shop type's kind of product. */
        fun suggested(p: com.orderassistant.shop.PresetProduct) = SellingForm(
            mode = p.mode.name, leadDays = p.leadDays?.toString().orEmpty(), arrivesInDays = p.arrivesInDays?.toString().orEmpty(),
            depositPercent = p.depositPercent?.toString().orEmpty(), durationMinutes = p.durationMinutes?.toString().orEmpty(),
            serviceAt = p.serviceAt?.name ?: "SHOP",
        )
    }
}

/**
 * Phase C.1: the seller's options as typed, cleaned. Up to [MAX] options; each needs a name and at least one value.
 * Names can't contain ":" or "|" (list ids and stored details use them as separators), and repeat names or values
 * are dropped. Returns the options, or a message for the seller.
 */
object ProductOptions {
    const val MAX = 3
    const val MAX_VALUES = 30

    fun clean(raw: List<Pair<String, List<String>>>): Result<List<ProductOption>> {
        val options = raw.map { (n, vs) -> n.replace(Regex("[:|]"), " ").replace(Regex("\\s+"), " ").trim() to vs.map(String::trim).filter(String::isNotEmpty).distinctBy(String::lowercase) }
            .filter { (n, vs) -> n.isNotEmpty() || vs.isNotEmpty() }
        options.firstOrNull { it.first.isEmpty() }?.let { return Result.failure(IllegalArgumentException("Give each option a name, such as Colour or Size.")) }
        options.firstOrNull { it.second.isEmpty() }?.let { return Result.failure(IllegalArgumentException("Add at least one choice for ${it.first}.")) }
        if (options.size > MAX) return Result.failure(IllegalArgumentException("A product can have up to $MAX options."))
        if (options.map { it.first.lowercase() }.distinct().size < options.size) return Result.failure(IllegalArgumentException("Each option needs a different name."))
        options.firstOrNull { it.second.size > MAX_VALUES }?.let { return Result.failure(IllegalArgumentException("${it.first} can have up to $MAX_VALUES choices.")) }
        val combos = options.fold(1L) { n, o -> n * o.second.size }
        if (combos > 300) return Result.failure(IllegalArgumentException("That makes $combos combinations; keep it to 300 or fewer."))
        return Result.success(options.map { (n, vs) -> ProductOption(n, vs) })
    }
}

/** Only a change the seller made is applied, as a difference: sales since the page loaded are not undone. */
/** A stock box the seller changed: [shown] is what the page showed (null from a form without it: then [wanted] is set as is). */
data class StockEdit(val shown: Int?, val wanted: Int)

/**
 * The seller's writes to their own shop (Phase S, S.3). Every statement is scoped by business id, so a seller
 * can never touch another shop's rows even with a forged id.
 */
@Repository
@Profile("!eval")
@Transactional
class ShopAdminRepository(private val jdbc: JdbcClient) {
    private val mapper = tools.jackson.module.kotlin.jacksonObjectMapper()

    fun profile(businessId: UUID): ShopProfile =
        jdbc.sql(
            """
            SELECT name, description, policies, country, languages, handoff_phone, currency, agent_enabled,
                   connect_requested_at, test_order_confirmed_at, delivery_coverage, station_fee_minor
            FROM business WHERE id = :b
            """.trimIndent(),
        ).param("b", businessId).query { rs, _ ->
            @Suppress("UNCHECKED_CAST")
            val languages = (rs.getArray("languages").array as Array<String>).toList()
            ShopProfile(
                rs.getString("name"), rs.getString("description"), rs.getString("policies"), rs.getString("country"),
                languages, rs.getString("handoff_phone"), rs.getString("currency"), rs.getBoolean("agent_enabled"),
                rs.getTimestamp("connect_requested_at")?.toInstant(), rs.getTimestamp("test_order_confirmed_at")?.toInstant(),
                DeliveryRules(DeliveryCoverage.valueOf(rs.getString("delivery_coverage")), rs.getLong("station_fee_minor")),
            )
        }.single()

    @PreAuthorize("hasAuthority('SHOP_EDIT') and @tenant.owns(#businessId)")
    fun updateProfile(businessId: UUID, form: ProfileForm) {
        val languages = splitList(form.languages).ifEmpty { listOf("English") }
        jdbc.sql(
            """
            UPDATE business SET name = :n, description = :d, policies = :p, country = :c, languages = :l, handoff_phone = :h
            WHERE id = :b
            """.trimIndent(),
        ).param("n", PromptText.clean(form.name, PromptText.NAME))
            // SEC.8: these go into the assistant's prompt, so they are capped and cleaned of control characters.
            .param("d", PromptText.clean(form.description, PromptText.SHOP_TEXT).ifEmpty { null })
            .param("p", PromptText.clean(form.policies, PromptText.SHOP_TEXT).ifEmpty { null })
            .param("c", PromptText.clean(form.country, 60).ifEmpty { "Ghana" })
            .param("l", languages.map { PromptText.clean(it, 40) }.filter(String::isNotEmpty).take(10).toTypedArray())
            .param("h", PromptText.clean(form.handoffPhone, 30).ifEmpty { null })
            .param("b", businessId).update()
    }

    /** Phase I.9: the daily summary switch and the local hour it goes out. */
    fun summary(businessId: UUID): Pair<Boolean, Int> =
        jdbc.sql("SELECT summary_enabled, summary_hour FROM business WHERE id = :b").param("b", businessId)
            .query { rs, _ -> rs.getBoolean("summary_enabled") to rs.getInt("summary_hour") }.single()

    @PreAuthorize("hasAuthority('SHOP_EDIT') and @tenant.owns(#businessId)")
    fun updateSummary(businessId: UUID, enabled: Boolean, hour: Int) {
        require(hour in 0..23) { "hour must be 0-23" }
        jdbc.sql("UPDATE business SET summary_enabled = :e, summary_hour = :h WHERE id = :b")
            .param("e", enabled).param("h", hour).param("b", businessId).update()
    }

    @PreAuthorize("hasAuthority('WHATSAPP_CONNECT') and @tenant.owns(#businessId)")
    fun requestConnect(businessId: UUID) {
        jdbc.sql("UPDATE business SET connect_requested_at = COALESCE(connect_requested_at, now()) WHERE id = :b").param("b", businessId).update()
    }

    @PreAuthorize("hasAuthority('SHOP_GO_LIVE') and @tenant.owns(#businessId)")
    fun setAgentEnabled(businessId: UUID, enabled: Boolean) {
        jdbc.sql("UPDATE business SET agent_enabled = :e WHERE id = :b").param("e", enabled).param("b", businessId).update()
    }

    @PreAuthorize("hasAuthority('TEST_CHAT') and @tenant.owns(#businessId)")
    fun markTestOrderConfirmed(businessId: UUID) {
        jdbc.sql("UPDATE business SET test_order_confirmed_at = COALESCE(test_order_confirmed_at, now()) WHERE id = :b")
            .param("b", businessId).update()
    }

    fun productCount(businessId: UUID): Long =
        jdbc.sql("SELECT count(*) FROM product WHERE business_id = :b AND active").param("b", businessId).query(Long::class.java).single()

    fun zoneCount(businessId: UUID): Long =
        jdbc.sql("SELECT count(*) FROM delivery_zone WHERE business_id = :b AND active").param("b", businessId).query(Long::class.java).single()

    /** Active product id with this name (case ignored), for CSV imports that update rather than duplicate. */
    fun productIdByName(businessId: UUID, name: String): UUID? =
        jdbc.sql("SELECT id FROM product WHERE business_id = :b AND active AND lower(name) = lower(:n) LIMIT 1")
            .param("b", businessId).param("n", name.trim()).query(UUID::class.java).optional().orElse(null)

    /**
     * Creates or updates a product and its variants: one per combination of option values. Stock never drops below what confirmed orders
     * have reserved. An option that is removed but still on an order is retired (active = false), so it can't come
     * back on sale when that order is cancelled; adding it again brings it back.
     */
    @PreAuthorize("hasAuthority('CATALOG_EDIT') and @tenant.owns(#businessId)")
    fun saveProduct(businessId: UUID, input00: ProductInput): UUID {
        // SEC.8: names and aliases go into prompts and replies: capped and cleaned of control characters.
        val input0 = input00.copy(
            name = PromptText.clean(input00.name, PromptText.NAME),
            aliases = input00.aliases.map { PromptText.clean(it, 60) }.filter(String::isNotEmpty).take(20),
        )
        val mode = input0.selling?.mode ?: input0.id?.let { id ->
            jdbc.sql("SELECT selling_mode FROM product WHERE id = :id AND business_id = :b").param("id", id).param("b", businessId)
                .query(String::class.java).optional().orElse(null)?.let(SellingMode::valueOf)
        } ?: SellingMode.STOCK
        // One-of-a-kind items are one piece each; made-to-order and pre-order items keep no stock.
        fun stockFor(n: Int) = when (mode) { SellingMode.ONE_OFF -> n.coerceIn(0, 1); SellingMode.STOCK -> n; else -> 0 }
        val input = input0.copy(
            stock = stockFor(input0.stock), existingStock = input0.existingStock?.let(::stockFor),
            variantStock = input0.variantStock.mapValues { (_, e) -> e.copy(wanted = stockFor(e.wanted)) },
        )
        val names = input.options.map { it.name }.toTypedArray()
        val productId = if (input.id == null) {
            val id = UUID.randomUUID()
            jdbc.sql("INSERT INTO product (id, business_id, code, name, aliases, price_minor, option_names) VALUES (:id, :b, :code, :n, :a, :p, :o)")
                .param("id", id).param("b", businessId).param("code", uniqueCode(businessId, input.name)).param("n", input.name.trim())
                .param("a", input.aliases.toTypedArray()).param("p", input.priceMinor).param("o", names).update()
            id
        } else {
            val updated = jdbc.sql("UPDATE product SET name = :n, aliases = :a, price_minor = :p, option_names = :o WHERE id = :id AND business_id = :b AND active")
                .param("n", input.name.trim()).param("a", input.aliases.toTypedArray()).param("p", input.priceMinor).param("o", names)
                .param("id", input.id).param("b", businessId).update()
            require(updated == 1) { "No such product in this shop" }
            input.id
        }
        input.selling?.let { s ->
            jdbc.sql(
                """
                UPDATE product SET selling_mode = :m, lead_days = :lead, daily_cap = :cap, arrives_in_days = :days, arrives_on = :on,
                                   deposit_percent = :dep, detail_names = :details, price_breaks = CAST(:breaks AS jsonb),
                                   duration_minutes = :mins, service_at = :at
                WHERE id = :id AND business_id = :b
                """.trimIndent(),
            ).param("m", s.mode.name).param("lead", s.leadDays).param("cap", s.dailyCap).param("days", s.arrivesInDays)
                .param("on", s.arrivesOn).param("dep", s.depositPercent).param("details", s.details.toTypedArray())
                .param("breaks", mapper.writeValueAsString(s.priceBreaks)).param("mins", s.durationMinutes).param("at", s.serviceAt.name).param("id", productId).param("b", businessId).update()
            // Made to order / pre-order: nothing counted, so nothing reserved either.
            if (!s.mode.tracksStock) jdbc.sql("UPDATE variant SET stock = reserved WHERE product_id = :p AND business_id = :b").param("p", productId).param("b", businessId).update()
            if (s.mode == SellingMode.ONE_OFF) jdbc.sql("UPDATE variant SET stock = GREATEST(LEAST(stock, 1), reserved) WHERE product_id = :p AND business_id = :b").param("p", productId).param("b", businessId).update()
        }

        data class Existing(val id: UUID, val values: List<String>, val active: Boolean)
        val existing = jdbc.sql("SELECT id, option_values, active FROM variant WHERE product_id = :p AND business_id = :b")
            .param("p", productId).param("b", businessId)
            .query { rs, _ -> Existing(rs.getObject("id", UUID::class.java), rs.strings("option_values"), rs.getBoolean("active")) }
            .list()
        val wanted = ShopRepository.combinations(input.options.map { it.values })
        // Values are compared ignoring case, so renaming an option ("Color" to "Colour") keeps its variants and stock.
        fun same(a: List<String>, b: List<String>) = a.size == b.size && a.zip(b).all { (x, y) -> x.equals(y, ignoreCase = true) }

        for (v in existing) {
            if (wanted.any { same(it, v.values) }) {
                val edit = input.variantStock[v.id]
                // Stock is set relative to the row as it is now (GREATEST keeps it at or above reserved), so an order
                // confirmed or delivered since the page loaded is neither undone nor a reason for an error.
                when {
                    !v.active -> jdbc.sql("UPDATE variant SET active = TRUE, stock = GREATEST(:s, reserved) WHERE id = :id")
                        .param("s", input.existingStock ?: input.stock).param("id", v.id).update()
                    edit != null && edit.shown == null -> jdbc.sql("UPDATE variant SET stock = GREATEST(:s, reserved) WHERE id = :id")
                        .param("s", edit.wanted).param("id", v.id).update()
                    edit != null && edit.wanted != edit.shown -> jdbc.sql("UPDATE variant SET stock = GREATEST(stock + :d, reserved) WHERE id = :id")
                        .param("d", edit.wanted - edit.shown!!).param("id", v.id).update()
                    edit == null && input.existingStock != null -> jdbc.sql("UPDATE variant SET stock = GREATEST(:s, reserved) WHERE id = :id")
                        .param("s", input.existingStock).param("id", v.id).update()
                }
            } else if (v.active) {
                val onOrders = jdbc.sql("SELECT count(*) FROM order_item WHERE variant_id = :v").param("v", v.id).query(Long::class.java).single() > 0
                if (onOrders) {
                    jdbc.sql("UPDATE variant SET active = FALSE, stock = reserved WHERE id = :id").param("id", v.id).update()
                } else {
                    jdbc.sql("DELETE FROM variant WHERE id = :id").param("id", v.id).update()
                }
            }
        }
        for (values in wanted) {
            if (existing.none { same(it.values, values) }) {
                jdbc.sql("INSERT INTO variant (id, business_id, product_id, option_values, stock) VALUES (:id, :b, :p, :v, :stock)")
                    .param("id", UUID.randomUUID()).param("b", businessId).param("p", productId)
                    .param("v", values.toTypedArray()).param("stock", maxOf(input.stock, 0)).update()
            }
        }
        return productId
    }

    /** Hides a product from customers. Kept in the database because past orders point at it. */
    @PreAuthorize("hasAuthority('CATALOG_EDIT') and @tenant.owns(#businessId)")
    fun deactivateProduct(businessId: UUID, productId: UUID) {
        jdbc.sql("UPDATE product SET active = FALSE WHERE id = :id AND business_id = :b").param("id", productId).param("b", businessId).update()
    }

    /** Adds a delivery area, or brings back a removed one with the new fee. */
    @PreAuthorize("hasAuthority('CATALOG_EDIT') and @tenant.owns(#businessId)")
    fun saveZone(businessId: UUID, name: String, feeMinor: Long) {
        jdbc.sql(
            """
            INSERT INTO delivery_zone (id, business_id, name, fee_minor) VALUES (:id, :b, :n, :f)
            ON CONFLICT (business_id, name) DO UPDATE SET fee_minor = EXCLUDED.fee_minor, active = TRUE
            """.trimIndent(),
        ).param("id", UUID.randomUUID()).param("b", businessId).param("n", name.trim()).param("f", feeMinor).update()
    }

    /** P D.9: nationwide by bus (with the bus-station fee) or specific locations only. */
    @PreAuthorize("hasAuthority('CATALOG_EDIT') and @tenant.owns(#businessId)")
    fun setDelivery(businessId: UUID, rules: DeliveryRules) {
        jdbc.sql("UPDATE business SET delivery_coverage = :c, station_fee_minor = :f WHERE id = :b")
            .param("c", rules.coverage.name).param("f", rules.stationFeeMinor).param("b", businessId).update()
    }

    /** Phase C.6: fills the settings this shop hasn't set from a shop-type preset; never changes what the seller chose. */
    @PreAuthorize("hasAuthority('SHOP_EDIT') and @tenant.owns(#businessId)")
    fun applyPreset(businessId: UUID, type: com.orderassistant.shop.ShopType) {
        com.orderassistant.shop.Presets.apply(jdbc, businessId, com.orderassistant.shop.Presets.of(type))
    }

    /** Phase C.5: the assistant's voice settings. */
    @PreAuthorize("hasAuthority('SHOP_EDIT') and @tenant.owns(#businessId)")
    fun saveVoice(businessId: UUID, voice: com.orderassistant.shop.BotVoice) {
        jdbc.sql("UPDATE business SET voice = CAST(:v AS jsonb) WHERE id = :b").param("v", com.orderassistant.shop.ShopRepository.json(voice)).param("b", businessId).update()
    }

    /** Phase C.5: one reworded message (checked by [com.orderassistant.shop.Messages.problem] first), or null to go back to the default. */
    @PreAuthorize("hasAuthority('SHOP_EDIT') and @tenant.owns(#businessId)")
    fun saveMessage(businessId: UUID, key: com.orderassistant.shop.MessageKey, text: String?) {
        if (text == null) {
            jdbc.sql("UPDATE business SET messages = messages - :k WHERE id = :b").param("k", key.name).param("b", businessId).update()
        } else {
            require(com.orderassistant.shop.Messages.problem(key, text) == null) { "Message not checked" }
            jdbc.sql("UPDATE business SET messages = jsonb_set(messages, ARRAY[:k], to_jsonb(CAST(:t AS text))) WHERE id = :b")
                .param("k", key.name).param("t", text.trim()).param("b", businessId).update()
        }
    }

    /** Phase C.4: the shop rules, as the Settings page edits them. */
    @PreAuthorize("hasAuthority('SHOP_EDIT') and @tenant.owns(#businessId)")
    fun saveRules(businessId: UUID, rules: com.orderassistant.shop.ShopRules) {
        jdbc.sql("UPDATE business SET rules = CAST(:r AS jsonb) WHERE id = :b")
            .param("r", com.orderassistant.shop.ShopRepository.rulesJson(rules)).param("b", businessId).update()
    }

    /** Phase C.3: opening hours for bookings ([DayHours] per open day) and how many bookings can overlap. */
    @PreAuthorize("hasAuthority('CATALOG_EDIT') and @tenant.owns(#businessId)")
    fun saveHours(businessId: UUID, hours: List<com.orderassistant.shop.DayHours>, capacity: Int) {
        jdbc.sql("UPDATE business SET opening_hours = CAST(:h AS jsonb), service_capacity = :c WHERE id = :b")
            .param("h", mapper.writeValueAsString(hours)).param("c", capacity).param("b", businessId).update()
    }

    @PreAuthorize("hasAuthority('CATALOG_EDIT') and @tenant.owns(#businessId)")
    fun removeZone(businessId: UUID, zoneId: UUID) {
        jdbc.sql("UPDATE delivery_zone SET active = FALSE WHERE id = :id AND business_id = :b").param("id", zoneId).param("b", businessId).update()
    }

    private fun uniqueCode(businessId: UUID, name: String): String {
        val base = name.uppercase().replace(Regex("[^A-Z0-9]+"), "-").trim('-').take(20).ifEmpty { "ITEM" }
        var code = base
        var n = 2
        while (jdbc.sql("SELECT count(*) FROM product WHERE business_id = :b AND code = :c").param("b", businessId).param("c", code)
                .query(Long::class.java).single() > 0
        ) {
            code = "$base-${n++}"
        }
        return code
    }

    companion object {
        /** "Red, Blue; Green" -> [Red, Blue, Green]. Commas, semicolons, pipes and new lines all separate. */
        fun splitList(text: String?): List<String> =
            text.orEmpty().split(',', ';', '|', '\n').map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }
    }
}
