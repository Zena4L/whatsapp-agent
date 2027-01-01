package com.orderassistant.photos

import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.UUID
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/** Phase C.7: photos made small and plain (JPEG, at most [MAX_SIDE] px), for storage and for the vision model. */
object PhotoResizer {
    const val MAX_SIDE = 512
    const val MAX_UPLOAD_BYTES = 8_000_000L

    /** [bytes] as a JPEG no larger than [maxSide] on its longest side, or null when it isn't a JPEG/PNG/GIF/BMP picture. */
    fun toJpeg(bytes: ByteArray, maxSide: Int = MAX_SIDE): ByteArray? {
        val source = decodeSmall(bytes, maxSide) ?: return null
        val scale = minOf(1.0, maxSide.toDouble() / maxOf(source.width, source.height))
        val w = maxOf(1, (source.width * scale).toInt()); val h = maxOf(1, (source.height * scale).toInt())
        // Drawn onto white: PNG transparency would otherwise turn black in a JPEG.
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        out.createGraphics().apply {
            setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            color = java.awt.Color.WHITE; fillRect(0, 0, w, h)
            drawImage(source, 0, 0, w, h, null)
            dispose()
        }
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val buffer = ByteArrayOutputStream()
        ImageIO.createImageOutputStream(buffer).use { stream ->
            writer.output = stream
            val param = writer.defaultWriteParam.apply { compressionMode = ImageWriteParam.MODE_EXPLICIT; compressionQuality = 0.85f }
            writer.write(null, IIOImage(out, null, null), param)
            writer.dispose()
        }
        return buffer.toByteArray()
    }

    /** Largest picture we decode at all, in pixels; a phone photo is 12-50 MP, so 60 MP is generous. */
    const val MAX_PIXELS = 60_000_000L

    /**
     * SEC.8: reads the picture's size from its header first and refuses one over [MAX_PIXELS] (a small file can claim
     * 60000 x 60000 pixels and run the server out of memory), then decodes only every n-th pixel, so no more than
     * about 2 x [maxSide] on a side is ever held in memory. Null for anything that isn't a readable picture.
     */
    internal fun decodeSmall(bytes: ByteArray, maxSide: Int): BufferedImage? = runCatching {
        ImageIO.createImageInputStream(ByteArrayInputStream(bytes)).use { input ->
            input ?: return null
            val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
            try {
                reader.setInput(input, true, true)
                val w = reader.getWidth(0).toLong(); val h = reader.getHeight(0).toLong()
                if (w <= 0 || h <= 0 || w * h > MAX_PIXELS) return null
                val step = maxOf(1, (maxOf(w, h) / (2L * maxSide)).toInt())
                val param = reader.defaultReadParam.apply { setSourceSubsampling(step, step, 0, 0) }
                reader.read(0, param)
            } finally {
                reader.dispose()
            }
        }
    }.getOrNull()

    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

/** A product's photo, for the vision model: its code and name with the JPEG. */
data class ProductPhoto(val productId: UUID, val code: String, val name: String, val jpeg: ByteArray)

/** Phase C.7: product photos, one per product, kept in the database (row-level security like every shop table). */
@Repository
@Profile("!eval")
@Transactional
class PhotoRepository(private val jdbc: JdbcClient) {

    @PreAuthorize("hasAuthority('CATALOG_EDIT') and @tenant.owns(#businessId)")
    fun save(businessId: UUID, productId: UUID, jpeg: ByteArray) {
        val owned = jdbc.sql("SELECT count(*) FROM product WHERE id = :p AND business_id = :b AND active").param("p", productId).param("b", businessId)
            .query(Long::class.java).single()
        require(owned == 1L) { "No such product in this shop" }
        jdbc.sql(
            """
            INSERT INTO product_photo (product_id, business_id, mime_type, bytes, sha256) VALUES (:p, :b, 'image/jpeg', :bytes, :sha)
            ON CONFLICT (product_id) DO UPDATE SET bytes = EXCLUDED.bytes, sha256 = EXCLUDED.sha256, uploaded_at = now()
            """.trimIndent(),
        ).param("p", productId).param("b", businessId).param("bytes", jpeg).param("sha", PhotoResizer.sha256(jpeg)).update()
    }

    @PreAuthorize("hasAuthority('CATALOG_EDIT') and @tenant.owns(#businessId)")
    fun remove(businessId: UUID, productId: UUID) {
        jdbc.sql("DELETE FROM product_photo WHERE product_id = :p AND business_id = :b").param("p", productId).param("b", businessId).update()
    }

    @Transactional(readOnly = true)
    fun photo(businessId: UUID, productId: UUID): ByteArray? =
        jdbc.sql("SELECT bytes FROM product_photo WHERE product_id = :p AND business_id = :b").param("p", productId).param("b", businessId)
            .query(ByteArray::class.java).optional().orElse(null)

    /** Ids of the shop's products that have a photo, for the catalog page. */
    @Transactional(readOnly = true)
    fun withPhotos(businessId: UUID): Set<UUID> =
        jdbc.sql("SELECT product_id FROM product_photo WHERE business_id = :b").param("b", businessId).query(UUID::class.java).list().filterNotNullTo(HashSet())

    /** Photos of the shop's products on sale, for matching a customer's photo; at most [limit]. */
    @Transactional(readOnly = true)
    fun forMatching(businessId: UUID, limit: Int): List<ProductPhoto> =
        jdbc.sql(
            """
            SELECT p.id, p.code, p.name, ph.bytes FROM product_photo ph JOIN product p ON p.id = ph.product_id
            WHERE ph.business_id = :b AND p.active ORDER BY p.name LIMIT :n
            """.trimIndent(),
        ).param("b", businessId).param("n", limit)
            .query { rs, _ -> ProductPhoto(rs.getObject("id", UUID::class.java), rs.getString("code"), rs.getString("name"), rs.getBytes("bytes")) }.list()
}
