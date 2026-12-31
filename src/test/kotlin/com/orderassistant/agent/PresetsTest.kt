package com.orderassistant.agent

import com.orderassistant.catalog.Catalog
import com.orderassistant.shop.Messages
import com.orderassistant.shop.Presets
import com.orderassistant.shop.SellingMode
import com.orderassistant.shop.ShopRepository
import com.orderassistant.shop.ShopType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/** Phase C.6: every bundled preset and sample catalog is valid. */
class PresetsTest {

    @Test
    fun `every shop type has a preset whose settings parse and whose messages could be saved`() {
        assertEquals(ShopType.entries, Presets.all.map { it.type })
        Presets.all.forEach { p ->
            assertTrue(p.label.isNotBlank() && p.hint.isNotBlank() && p.product.example.isNotBlank(), p.type.name)
            // Unknown or misspelt keys would be dropped silently: the stored JSON must round-trip through ShopRules.
            val rules = p.rules()
            val keys = Regex("\"(\\w+)\"\\s*:").findAll(p.rulesJson).map { it.groupValues[1] }.toSet()
            assertTrue(ShopRepository.rulesJson(rules).let { json -> keys.all { json.contains("\"$it\"") } }, "${p.type} rules keys")
            ShopRepository.wording(p.voiceJson, null)
            assertEquals(Regex("\"([A-Z_]+)\"\\s*:").findAll(p.messagesJson).count(), p.messages().size, "${p.type} message keys")
            p.messages().forEach { (k, text) -> assertNull(Messages.problem(k, text), "${p.type} ${k.name}") }
            p.hours.forEach { assertTrue(it.opens() < it.closes() && it.day in 1..7) }
            assertTrue(p.product.options.size <= 3)
        }
        assertEquals(SellingMode.SERVICE, Presets.of(ShopType.SERVICES).product.mode)
        assertEquals("{}", Presets.of(ShopType.GENERAL).rulesJson)
    }

    @Test
    fun `each sample shop's catalog loads, names its shop type and has eval samples`() {
        Files.list(Path.of("eval/catalogs")).use { it.toList() }.forEach { file ->
            val catalog = Catalog.load(file)
            val type = ShopType.of(catalog.shopType)!!
            assertEquals(type.name.lowercase(), file.fileName.toString().removeSuffix(".json"))
            assertTrue(catalog.products.isNotEmpty() && catalog.products.all { p -> p.allOptions.size <= 3 && p.allOptions.all { it.values.isNotEmpty() } })
            assertTrue(catalog.products.any { (it.selling?.mode ?: SellingMode.STOCK) == Presets.of(type).product.mode }, "${type}: a product of the preset's kind")
            assertTrue(Files.isDirectory(Path.of("eval/presets/${type.name.lowercase()}")), "$type has eval samples")
        }
    }
}
