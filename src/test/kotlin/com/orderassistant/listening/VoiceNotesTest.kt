package com.orderassistant.listening

import com.orderassistant.domain.Business
import com.orderassistant.domain.Variant
import com.orderassistant.shop.DeliveryZone
import com.orderassistant.shop.ShopContext
import com.orderassistant.shop.ShopProduct
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.UUID

class VoiceNotesTest {

    @Test
    fun `clean strips quotes and labels, and treats silence as nothing heard`() {
        assertEquals("Two black sneakers", VoiceNotes.clean("  \"Two black sneakers\"\n"))
        assertEquals("Mepɛ dress no", VoiceNotes.clean("Transcript: “Mepɛ dress no”"))
        assertNull(VoiceNotes.clean("   "))
        assertNull(VoiceNotes.clean("[no speech]"))
        assertNull(VoiceNotes.clean("[No speech]."))
        assertNull(VoiceNotes.clean("\"...\""))
    }

    @Test
    fun `hint lists the shop's product words, colours and delivery areas once each`() {
        val biz = Business(UUID.randomUUID(), "Shop", "PN")
        val id = UUID.randomUUID()
        val dress = ShopProduct(id, "DRS", "Maxi dress", listOf("long dress", "Maxi Dress"), null, 26000, null,
            listOf("red", "blue").map { Variant(UUID.randomUUID(), biz.id, id, listOf(it, "M"), 5, 0) }, listOf("Colour", "Size"))
        val shop = ShopContext(biz, null, null, listOf(dress), listOf(DeliveryZone(UUID.randomUUID(), "Madina", listOf("Madina junction"), 2500)))
        assertEquals("Products: Maxi dress, long dress, red, blue. Places: Madina, Madina junction.", VoiceNotes.hint(shop))
        assertNull(VoiceNotes.hint(ShopContext(biz, null, null, emptyList(), emptyList())))
    }
}
