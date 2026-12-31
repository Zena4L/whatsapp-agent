package com.orderassistant.shop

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

    /** Loads the shop's profile, active products with their variants, and delivery zones. */
    fun load(business: Business): ShopContext {
        val profile = jdbc.sql("SELECT description, policies, delivery_coverage, station_fee_minor FROM business WHERE id = :b")
            .param("b", business.id)
            .query { rs, _ ->
                Triple(
                    rs.getString("description"), rs.getString("policies"),
                    DeliveryRules(DeliveryCoverage.valueOf(rs.getString("delivery_coverage")), rs.getLong("station_fee_minor")),
                )
            }
            .single()
        val variants = jdbc.sql(
            "SELECT id, business_id, product_id, colour, size, stock, reserved FROM variant WHERE business_id = :b AND active ORDER BY colour NULLS FIRST, size NULLS FIRST",
        ).param("b", business.id)
            .query { rs, _ ->
                Variant(
                    rs.getObject("id", UUID::class.java), rs.getObject("business_id", UUID::class.java),
                    rs.getObject("product_id", UUID::class.java), rs.getString("colour"), rs.getString("size"),
                    rs.getInt("stock"), rs.getInt("reserved"),
                )
            }.list().groupBy { it.productId }
        val products = jdbc.sql(
            "SELECT id, code, name, aliases, description, price_minor, wa_retailer_id FROM product WHERE business_id = :b AND active ORDER BY created_at, code",
        ).param("b", business.id)
            .query { rs, _ ->
                val id = rs.getObject("id", UUID::class.java)
                @Suppress("UNCHECKED_CAST")
                val aliases = (rs.getArray("aliases").array as Array<String>).toList()
                ShopProduct(
                    id, rs.getString("code"), rs.getString("name"), aliases, rs.getString("description"),
                    rs.getLong("price_minor"), rs.getString("wa_retailer_id"), sortVariants(variants[id].orEmpty()),
                )
            }.list()
        val zones = jdbc.sql("SELECT id, name, aliases, fee_minor FROM delivery_zone WHERE business_id = :b AND active ORDER BY name")
            .param("b", business.id)
            .query { rs, _ ->
                @Suppress("UNCHECKED_CAST")
                val aliases = (rs.getArray("aliases").array as Array<String>).toList()
                DeliveryZone(rs.getObject("id", UUID::class.java), rs.getString("name"), aliases, rs.getLong("fee_minor"))
            }.list()
        return ShopContext(business, profile.first, profile.second, products, zones, profile.third)
    }

    /**
     * Dev only: fills an empty shop from a catalog file (eval/catalog.json, prices in GHS).
     * Every colour/size combination gets [stockPerVariant]; every delivery area gets [deliveryFeeMinor].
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
            jdbc.sql(
                "INSERT INTO product (id, business_id, code, name, aliases, price_minor) VALUES (:id, :b, :code, :name, :aliases, :price)",
            ).param("id", productId).param("b", businessId).param("code", p.id).param("name", p.name)
                .param("aliases", p.aliases.toTypedArray()).param("price", p.price * 100).update()
            val colours = p.variants.ifEmpty { listOf(null) }
            val sizes = p.sizes.ifEmpty { listOf(null) }
            for (c in colours) for (s in sizes) {
                jdbc.sql(
                    "INSERT INTO variant (id, business_id, product_id, colour, size, stock) VALUES (:id, :b, :p, :c, :s, :stock)",
                ).param("id", UUID.randomUUID()).param("b", businessId).param("p", productId)
                    .param("c", c).param("s", s).param("stock", stockPerVariant).update()
            }
        }
        for (area in catalog.deliveryAreas) {
            jdbc.sql("INSERT INTO delivery_zone (id, business_id, name, fee_minor) VALUES (:id, :b, :n, :f)")
                .param("id", UUID.randomUUID()).param("b", businessId).param("n", area).param("f", deliveryFeeMinor).update()
        }
        return true
    }

    private companion object {
        val letterOrder = listOf("XS", "S", "M", "L", "XL", "XXL")

        /** Sizes in a sensible order (S, M, L... or numeric), so lists shown to customers read naturally. */
        fun sortVariants(vs: List<Variant>): List<Variant> = vs.sortedWith(
            compareBy<Variant>({ it.colour.orEmpty() }, { sizeRank(it.size) }, { it.size.orEmpty() }),
        )

        fun sizeRank(size: String?): Double {
            if (size == null) return -1.0
            letterOrder.indexOf(size.uppercase()).takeIf { it >= 0 }?.let { return it.toDouble() }
            return size.filter { it.isDigit() || it == '.' }.toDoubleOrNull()?.plus(100) ?: 1000.0
        }
    }
}
