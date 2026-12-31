package com.orderassistant.shop

import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Phase C.7: a wa.me link per product for Status captions and posts. Tapping it opens a chat with the shop with
 * "Hi! I'd like to order Maxi dress (DRS-MAXI)" typed in; the code in brackets tells the assistant which product.
 */
object TapToOrder {
    /** The link, or null when the shop has no WhatsApp number yet. */
    fun link(displayPhone: String?, product: ShopProduct): String? {
        val digits = displayPhone?.filter(Char::isDigit)?.takeIf { it.length >= 8 } ?: return null
        val text = "Hi! I'd like to order ${product.name} (${product.code})"
        return "https://wa.me/$digits?text=" + URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20")
    }

    /** A ready-to-paste Status caption: name, price, link. The price is from the database. */
    fun caption(product: ShopProduct, currency: String, link: String): String =
        "${product.name}, ${Money.format(product.priceMinor, currency)}. Tap to order: $link"

    /** The product whose code the customer's message carries as a whole word ("... (DRS-MAXI)"), if exactly one does. */
    fun codeIn(text: String?, products: List<ShopProduct>): String? {
        if (text.isNullOrBlank()) return null
        val upper = text.uppercase()
        return products.filter { p ->
            p.code.length >= 3 && Regex("(?<![A-Z0-9-])${Regex.escape(p.code.uppercase())}(?![A-Z0-9-])").containsMatchIn(upper)
        }.singleOrNull()?.code
    }
}
