package com.orderassistant.eval

import com.orderassistant.catalog.Catalog
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path

/** Guards the committed synthetic set: it loads, and every expected item is valid against the catalog. */
class EvalSampleTest {
    @Test
    fun `synthetic samples load and match the catalog`() {
        val catalog = Catalog.load(Path.of("eval/catalog.json"))
        val samples = EvalSample.loadAll(Path.of("eval/synthetic"))
        assertTrue(samples.size >= 18)
        assertTrue(samples.any { it.meta.modality == Modality.VOICE_NOTE } && samples.any { it.meta.modality == Modality.TEXT })
        for (s in samples) {
            if (s.meta.modality == Modality.TEXT) assertTrue(!s.text.isNullOrBlank(), "${s.meta.id} has no text.txt")
            for (item in s.meta.expected.items) {
                val p = catalog.product(item.productId) ?: error("${s.meta.id}: unknown product ${item.productId}")
                item.variant?.let { v -> assertTrue(v in p.variants, "${s.meta.id}: variant $v not in ${p.id}") }
                item.size?.let { z -> assertTrue(z in p.sizes, "${s.meta.id}: size $z not in ${p.id}") }
            }
        }
    }
}
