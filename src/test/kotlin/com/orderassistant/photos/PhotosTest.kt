package com.orderassistant.photos

import com.orderassistant.agent.AgentRunner
import com.orderassistant.agent.ReplyComposer
import com.orderassistant.domain.Business
import com.orderassistant.domain.Variant
import com.orderassistant.shop.ShopContext
import com.orderassistant.shop.ShopProduct
import com.orderassistant.shop.TapToOrder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID
import javax.imageio.ImageIO

/** Phase C.7: photos, the vision model's answer checked in code, and tap-to-order links. */
class PhotosTest {
    private val biz = Business(UUID.randomUUID(), "Ama's Closet", "PN")
    private fun product(code: String, name: String, price: Long, aliases: List<String> = emptyList()): ShopProduct {
        val id = UUID.randomUUID()
        return ShopProduct(id, code, name, aliases, null, price, null, listOf(Variant(UUID.randomUUID(), biz.id, id, listOf("red"), 5, 0)), listOf("Colour"))
    }
    private val dress = product("DRS-MAXI", "Maxi dress", 26000, listOf("gown"))
    private val sandals = product("SND-LEA", "Leather sandals", 18000)
    private val shop = ShopContext(biz, null, null, listOf(dress, sandals), emptyList())

    /** A valid PNG of a few hundred bytes whose header claims [w] x [h] pixels (a "decompression bomb"). */
    private fun pngClaiming(w: Int, h: Int): ByteArray {
        fun chunk(type: String, data: ByteArray): ByteArray {
            val crc = java.util.zip.CRC32().apply { update(type.toByteArray()); update(data) }.value
            return java.nio.ByteBuffer.allocate(12 + data.size).putInt(data.size).put(type.toByteArray()).put(data).putInt(crc.toInt()).array()
        }
        val ihdr = java.nio.ByteBuffer.allocate(13).putInt(w).putInt(h).put(8).put(0).put(0).put(0).put(0).array()
        val idat = java.io.ByteArrayOutputStream().also { out -> java.util.zip.DeflaterOutputStream(out).use { it.write(ByteArray(1000)) } }.toByteArray()
        return byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10) + chunk("IHDR", ihdr) + chunk("IDAT", idat) + chunk("IEND", ByteArray(0))
    }

    @Test
    fun `a picture claiming too many pixels is refused before it is decoded (SEC_8)`() {
        val bomb = pngClaiming(60_000, 60_000)
        assertTrue(bomb.size < 1000)
        val started = System.nanoTime()
        assertNull(PhotoResizer.toJpeg(bomb))
        assertTrue(System.nanoTime() - started < 2_000_000_000L, "refused from the header, without decoding 3.6 billion pixels")
    }

    @Test
    fun `a big photo is decoded at reduced size and still comes out right`() {
        val jpeg = PhotoResizer.toJpeg(FakeSpotter.png(4000, 2000))!!
        val img = ImageIO.read(jpeg.inputStream())
        assertEquals(512, img.width); assertEquals(256, img.height)
    }

    @Test
    fun `photos are made into small JPEGs, and files that aren't pictures are refused`() {
        val jpeg = PhotoResizer.toJpeg(FakeSpotter.png(1200, 600))!!
        val img = ImageIO.read(jpeg.inputStream())
        assertEquals(512, img.width); assertEquals(256, img.height)
        assertEquals(40, ImageIO.read(PhotoResizer.toJpeg(FakeSpotter.png())!!.inputStream()).width, "small photos aren't enlarged")
        assertNull(PhotoResizer.toJpeg("not a picture".toByteArray()))
    }

    @Test
    fun `only codes the shop has count, and a guess the model wasn't sure of is a candidate`() {
        val codes = setOf("DRS-MAXI", "SND-LEA", "SNK-AIR")
        assertEquals(PhotoMatch("DRS-MAXI", listOf("SND-LEA")), PhotoMatch.checked(SpotAnswer("DRS-MAXI", true, listOf("SND-LEA", "FAKE", "DRS-MAXI")), codes))
        assertEquals(PhotoMatch(null, listOf("DRS-MAXI", "SNK-AIR")), PhotoMatch.checked(SpotAnswer("DRS-MAXI", false, listOf("SNK-AIR")), codes))
        assertEquals(PhotoMatch(null, listOf("SND-LEA")), PhotoMatch.checked(SpotAnswer("INVENTED", true, listOf("SND-LEA")), codes))
        assertEquals(PhotoMatch.NONE, PhotoMatch.checked(SpotAnswer(null, false, emptyList()), codes))
    }

    @Test
    fun `the model's JSON is read defensively, and the prompt names each picture's product`() {
        assertEquals(SpotAnswer("DRS-MAXI", true, listOf("SND-LEA")), OllamaSpotter.parse("""{"code":"DRS-MAXI","sure":true,"others":["SND-LEA"]}"""))
        assertEquals(SpotAnswer(null, false, emptyList()), OllamaSpotter.parse("""{"code":"NONE","sure":true,"others":[]}""").copy(sure = false))
        assertEquals(SpotAnswer(null, false, emptyList()), OllamaSpotter.parse("the dress, I think"))
        val prompt = OllamaSpotter.prompt(listOf(ProductPhoto(dress.id, "DRS-MAXI", "Maxi dress", ByteArray(0))), listOf("SND-LEA" to "Leather sandals"), "how much \"this\"?")
        assertTrue(prompt.contains("Picture 2: DRS-MAXI (Maxi dress)") && prompt.contains("- SND-LEA (Leather sandals)"), prompt)
        assertTrue(prompt.contains("The customer wrote: \"how much 'this'?\""), prompt)
    }

    @Test
    fun `tap-to-order links name the product, and its code in a message picks it`() {
        val link = TapToOrder.link("+233 24 123 4567", dress)!!
        assertEquals("https://wa.me/233241234567?text=Hi%21%20I%27d%20like%20to%20order%20Maxi%20dress%20%28DRS-MAXI%29", link)
        assertNull(TapToOrder.link(null, dress))
        assertEquals("Maxi dress, GHS 260. Tap to order: $link", TapToOrder.caption(dress, "GHS", link))
        assertEquals("DRS-MAXI", TapToOrder.codeIn("Hi! I'd like to order Maxi dress (drs-maxi)", shop.products))
        assertNull(TapToOrder.codeIn("DRS-MAXI2 please", shop.products))
        assertNull(TapToOrder.codeIn("DRS-MAXI and SND-LEA", shop.products), "two codes: let the extractor read it")
    }

    @Test
    fun `photo replies come from the database, and captions naming a product are read normally`() {
        val text = ReplyComposer(shop).photoMatch(dress).content
        assertTrue(text.startsWith("That looks like our Maxi dress. GHS 260.") && text.endsWith("Would you like to order it?"), text)
        assertTrue(ReplyComposer(shop).whichProduct(listOf("SND-LEA")).content.startsWith("Thanks for the photo! Which of our items is it?"))
        assertTrue(AgentRunner.namesProduct("how much is this gown?", shop))
        assertTrue(AgentRunner.namesProduct("Leather sandals in 40", shop))
        assertFalse(AgentRunner.namesProduct("how much is this?", shop))
    }
}
