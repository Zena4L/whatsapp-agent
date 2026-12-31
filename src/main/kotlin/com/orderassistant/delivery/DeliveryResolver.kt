package com.orderassistant.delivery

import com.orderassistant.shop.DeliveryZone
import com.orderassistant.shop.ShopContext
import java.util.UUID

/** Where a shop delivers (P D.7). */
enum class DeliveryCoverage {
    /** Anywhere in Ghana: by the shop's rider in its own areas, by bus everywhere else. */
    NATIONWIDE,
    /** Only the shop's own areas. */
    SPECIFIC_LOCATIONS,
}

/**
 * A shop's delivery rules. For a bus delivery the shop charges [stationFeeMinor] to take the parcel to the
 * bus station; the customer pays the bus or driver when it arrives.
 */
data class DeliveryRules(val coverage: DeliveryCoverage, val stationFeeMinor: Long = 0) {
    init {
        require(stationFeeMinor >= 0) { "The bus station fee can't be negative" }
    }

    companion object {
        val NATIONWIDE = DeliveryRules(DeliveryCoverage.NATIONWIDE)
        val SPECIFIC_LOCATIONS = DeliveryRules(DeliveryCoverage.SPECIFIC_LOCATIONS)
    }
}

/** The delivery part of a quote. The fee comes from the shop's rules, never from the LLM (hard rule). */
data class DeliveryQuote(
    /** The address as the customer gave it, shown to them and stored on the order. */
    val address: String,
    /** On the order: the area fee, or for a bus delivery the fee to take it to the bus station. */
    val feeMinor: Long,
    /** Sent by bus: the customer also pays the bus or driver on arrival (not on the order). */
    val byBus: Boolean = false,
    val zoneId: UUID? = null,
    val region: String? = null,
    val pin: Pin? = null,
)

sealed interface DeliveryChoice {
    data class Priced(val quote: DeliveryQuote) : DeliveryChoice
    /** The shop only delivers to its areas and this address isn't in one ([place] is what we understood, if anything). */
    data class NotServed(val address: String, val place: Place?) : DeliveryChoice
}

/**
 * P D.3, D.7: turns the customer's address into a delivery fee. The shop's own areas first; then, for a
 * nationwide shop, by bus with the bus-station fee; otherwise not served. Pure code.
 */
class DeliveryResolver(private val places: GhanaPlaces = GhanaPlaces.default) {

    fun resolve(said: String?, shop: ShopContext, pin: Pin? = null): DeliveryChoice? {
        val address = said?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_ADDRESS) ?: return null
        val place = places.lookup(address)

        // 1. One of the shop's areas, named in the address ("Osu, near the castle") or as the town it names.
        val area = areaNamedIn(GhanaPlaces.norm(address), shop.areas)
            ?: place?.takeUnless { it.isRegion }?.let { p ->
                shop.areas.firstOrNull { z -> (listOf(z.name) + z.aliases).any { places.lookup(it, allowSpellingSlips = false) == p } }
            }
        if (area != null) {
            return DeliveryChoice.Priced(DeliveryQuote(address, area.feeMinor, zoneId = area.id, region = place?.region, pin = pin))
        }
        // 2. Anywhere else: by bus for a nationwide shop.
        return when (shop.delivery.coverage) {
            DeliveryCoverage.NATIONWIDE ->
                DeliveryChoice.Priced(DeliveryQuote(address, shop.delivery.stationFeeMinor, byBus = true, region = place?.region, pin = pin))
            DeliveryCoverage.SPECIFIC_LOCATIONS -> DeliveryChoice.NotServed(address, place)
        }
    }

    /** An address for a pin: the place's name if the customer picked one, then the nearest town, so [resolve] finds the region. */
    fun describePin(pin: Pin): String {
        val near = places.nearest(pin.lat, pin.lng)?.label
        val named = listOfNotNull(pin.name, pin.address).joinToString(", ").ifBlank { null }
        return when {
            named != null && near != null -> "$named (near $near)"
            named != null -> named
            near != null -> "Pin near $near"
            else -> "Shared location ${"%.5f".format(pin.lat)}, ${"%.5f".format(pin.lng)}"
        }.take(MAX_ADDRESS)
    }

    private fun keys(z: DeliveryZone) = (listOf(z.name) + z.aliases).map { GhanaPlaces.norm(it) }.filter { it.isNotEmpty() }

    private fun areaNamedIn(words: String, areas: List<DeliveryZone>): DeliveryZone? {
        val padded = " $words "
        return areas.flatMap { z -> keys(z).map { it to z } }
            .filter { (k, _) -> padded.contains(" $k ") }
            .maxByOrNull { (k, _) -> k.length }?.second
    }

    companion object {
        const val MAX_ADDRESS = 160
        private val shared by lazy { DeliveryResolver() }

        /**
         * A short reply to "What's your delivery address?" that we can take without the LLM: it names one of the
         * shop's areas or a place in Ghana exactly (no spelling slips). Returned as the customer wrote it.
         * Null for anything else: "make it red" is not an address.
         */
        fun recognised(said: String, shop: ShopContext): String? =
            said.takeIf { shared.areaNamedIn(GhanaPlaces.norm(it), shop.areas) != null || shared.places.lookup(it, allowSpellingSlips = false) != null }
    }
}
