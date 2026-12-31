package com.orderassistant.console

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

/** A product as the seller edits it. Price in minor units; one stock number for each new colour/size option. */
data class ProductInput(
    val id: UUID?,
    val name: String,
    val priceMinor: Long,
    val aliases: List<String>,
    val colours: List<String>,
    val sizes: List<String>,
    /** Stock for options that don't exist yet. */
    val stock: Int,
    /** Edit form: each existing option's stock as the page showed it and as the seller left it, by variant id. */
    val variantStock: Map<UUID, StockEdit> = emptyMap(),
    /** CSV import with a stock column: every existing option is set to this (never below what orders reserved). */
    val existingStock: Int? = null,
)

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
        ).param("n", form.name.trim()).param("d", form.description.trim().ifEmpty { null })
            .param("p", form.policies.trim().ifEmpty { null }).param("c", form.country.trim().ifEmpty { "Ghana" })
            .param("l", languages.toTypedArray()).param("h", form.handoffPhone.trim().ifEmpty { null })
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
     * Creates or updates a product and its colour x size options. Stock never drops below what confirmed orders
     * have reserved. An option that is removed but still on an order is retired (active = false), so it can't come
     * back on sale when that order is cancelled; adding it again brings it back.
     */
    @PreAuthorize("hasAuthority('CATALOG_EDIT') and @tenant.owns(#businessId)")
    fun saveProduct(businessId: UUID, input: ProductInput): UUID {
        val productId = if (input.id == null) {
            val id = UUID.randomUUID()
            jdbc.sql("INSERT INTO product (id, business_id, code, name, aliases, price_minor) VALUES (:id, :b, :code, :n, :a, :p)")
                .param("id", id).param("b", businessId).param("code", uniqueCode(businessId, input.name)).param("n", input.name.trim())
                .param("a", input.aliases.toTypedArray()).param("p", input.priceMinor).update()
            id
        } else {
            val updated = jdbc.sql("UPDATE product SET name = :n, aliases = :a, price_minor = :p WHERE id = :id AND business_id = :b AND active")
                .param("n", input.name.trim()).param("a", input.aliases.toTypedArray()).param("p", input.priceMinor)
                .param("id", input.id).param("b", businessId).update()
            require(updated == 1) { "No such product in this shop" }
            input.id
        }

        data class Existing(val id: UUID, val colour: String?, val size: String?, val active: Boolean)
        val existing = jdbc.sql("SELECT id, colour, size, active FROM variant WHERE product_id = :p AND business_id = :b")
            .param("p", productId).param("b", businessId)
            .query { rs, _ -> Existing(rs.getObject("id", UUID::class.java), rs.getString("colour"), rs.getString("size"), rs.getBoolean("active")) }
            .list()
        val wanted = input.colours.ifEmpty { listOf(null) }.flatMap { c -> input.sizes.ifEmpty { listOf(null) }.map { s -> c to s } }
        fun same(a: String?, b: String?) = a?.lowercase() == b?.lowercase()

        for (v in existing) {
            if (wanted.any { (c, s) -> same(c, v.colour) && same(s, v.size) }) {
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
        for ((c, s) in wanted) {
            if (existing.none { same(it.colour, c) && same(it.size, s) }) {
                jdbc.sql("INSERT INTO variant (id, business_id, product_id, colour, size, stock) VALUES (:id, :b, :p, :c, :s, :stock)")
                    .param("id", UUID.randomUUID()).param("b", businessId).param("p", productId)
                    .param("c", c).param("s", s).param("stock", maxOf(input.stock, 0)).update()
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
