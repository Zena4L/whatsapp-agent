package com.orderassistant.migration

import com.orderassistant.ownerJdbc
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationVersion
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals

/** Phase C.1: shops' colour/size data from before V10 keeps its meaning as named options. */
@Testcontainers
class V10ProductOptionsMigrationTest {

    companion object {
        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer(DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres"))
    }

    private fun flyway(target: String) = Flyway.configure()
        .dataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        .target(MigrationVersion.fromVersion(target))
        .load()

    @Test
    fun `colour and size become named options, keeping stock, orders and drafts`() {
        flyway("9").migrate()
        val jdbc = ownerJdbc(postgres)
        val b = UUID.randomUUID(); val customer = UUID.randomUUID()
        val sneaker = UUID.randomUUID(); val tee = UUID.randomUUID(); val bag = UUID.randomUUID(); val cap = UUID.randomUUID()
        val black42 = UUID.randomUUID(); val white41 = UUID.randomUUID(); val teeM = UUID.randomUUID(); val bagRed = UUID.randomUUID(); val capOnly = UUID.randomUUID()
        jdbc.sql("INSERT INTO business (id, name) VALUES (:b, 'Shop')").param("b", b).update()
        jdbc.sql("INSERT INTO customer (id, business_id, wa_user_id) VALUES (:c, :b, '233200000001')").param("c", customer).param("b", b).update()
        for ((id, code) in listOf(sneaker to "SNK", tee to "TEE", bag to "BAG", cap to "CAP")) {
            jdbc.sql("INSERT INTO product (id, business_id, code, name, price_minor) VALUES (:id, :b, :code, :code, 1000)")
                .param("id", id).param("b", b).param("code", code).update()
        }
        for ((v, row) in listOf(
            black42 to listOf(sneaker, "black", "42", 5, 2), white41 to listOf(sneaker, "white", "41", 1, 0),
            teeM to listOf(tee, null, "M", 3, 0), bagRed to listOf(bag, "red", null, 2, 1), capOnly to listOf(cap, null, null, 7, 0),
        )) {
            jdbc.sql("INSERT INTO variant (id, business_id, product_id, colour, size, stock, reserved) VALUES (:v, :b, :p, :c, :s, :st, :r)")
                .param("v", v).param("b", b).param("p", row[0]).param("c", row[1]).param("s", row[2]).param("st", row[3]).param("r", row[4]).update()
        }
        val order = UUID.randomUUID()
        jdbc.sql("INSERT INTO customer_order (id, business_id, customer_id, status, total_minor) VALUES (:o, :b, :c, 'CONFIRMED', 2000)")
            .param("o", order).param("b", b).param("c", customer).update()
        jdbc.sql("INSERT INTO order_item (id, business_id, order_id, variant_id, qty, unit_price_minor) VALUES (:i, :b, :o, :v, 2, 1000)")
            .param("i", UUID.randomUUID()).param("b", b).param("o", order).param("v", black42).update()
        jdbc.sql(
            """INSERT INTO conversation_state (business_id, customer_id, draft) VALUES (:b, :c, CAST(:d AS jsonb))""",
        ).param("b", b).param("c", customer)
            .param("d", """{"intent":"PLACE_ORDER","items":[{"productId":"SNK","mention":"sneakers","variant":"black","size":"42","qty":2},{"productId":"TEE","mention":"tee","variant":null,"size":"M","qty":1}]}""")
            .update()

        flyway("10").migrate()

        fun names(p: UUID) = jdbc.sql("SELECT array_to_string(option_names, '|') FROM product WHERE id = :p").param("p", p).query(String::class.java).single()
        assertEquals("Colour|Size", names(sneaker))
        assertEquals("Size", names(tee))
        assertEquals("Colour", names(bag))
        assertEquals("", names(cap))

        fun variant(v: UUID) = jdbc.sql("SELECT array_to_string(option_values, '|') || ' ' || stock || '/' || reserved FROM variant WHERE id = :v")
            .param("v", v).query(String::class.java).single()
        assertEquals("black|42 5/2", variant(black42))
        assertEquals("white|41 1/0", variant(white41))
        assertEquals("M 3/0", variant(teeM))
        assertEquals("red 2/1", variant(bagRed))
        assertEquals(" 7/0", variant(capOnly))

        assertEquals(black42, jdbc.sql("SELECT variant_id FROM order_item WHERE order_id = :o").param("o", order).query(UUID::class.java).single())
        val items = jdbc.sql("SELECT draft -> 'items' FROM conversation_state WHERE customer_id = :c").param("c", customer).query(String::class.java).single()
            .replace(" ", "")
        assertEquals(
            """[{"qty":2,"size":"42","mention":"sneakers","options":["black"],"productId":"SNK"},{"qty":1,"size":"M","mention":"tee","options":[],"productId":"TEE"}]""",
            items,
        )
    }
}
