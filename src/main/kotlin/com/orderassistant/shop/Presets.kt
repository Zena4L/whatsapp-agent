package com.orderassistant.shop

import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.UUID

/** Phase C.6: the kinds of shop a seller can start from. Each has a bundled `presets/<NAME>.json`. */
enum class ShopType { FASHION, FOOD, HAIR_BEAUTY, SERVICES, ELECTRONICS, PRE_ORDER, GENERAL;
    companion object {
        fun of(name: String?): ShopType? = entries.firstOrNull { it.name == name }
    }
}

/** What a new product starts as on the product form for this kind of shop. Values are suggestions, never saved by themselves. */
data class PresetProduct(
    val example: String,
    val mode: SellingMode,
    val leadDays: Int? = null,
    val arrivesInDays: Int? = null,
    val depositPercent: Int? = null,
    val durationMinutes: Int? = null,
    val serviceAt: ServiceAt? = null,
    /** Option names with example values ("Length" to "12 inch, 14 inch"). */
    val options: List<Pair<String, String>> = emptyList(),
    val details: String? = null,
)

/**
 * A shop-type preset: suggested rules, voice, greeting and opening hours, and the product form's defaults. Applying it
 * only fills what the shop hasn't set ([Presets.apply]); it never changes the seller's own choices.
 */
data class Preset(
    val type: ShopType,
    val label: String,
    val hint: String,
    val product: PresetProduct,
    /** JSON objects merged under the shop's own values. */
    val rulesJson: String,
    val voiceJson: String,
    val messagesJson: String,
    val hours: List<DayHours>,
) {
    fun rules(): ShopRules = ShopRepository.rules(rulesJson)
    fun messages(): Map<MessageKey, String> = ShopRepository.wording(null, messagesJson).messages
}

object Presets {
    private val mapper = jacksonObjectMapper()

    val all: List<Preset> by lazy { ShopType.entries.map(::load) }

    fun of(type: ShopType): Preset = all.first { it.type == type }

    private fun load(type: ShopType): Preset {
        val stream = checkNotNull(Presets::class.java.getResourceAsStream("/presets/${type.name}.json")) { "Missing preset ${type.name}" }
        val root = stream.use { mapper.readTree(it) }
        fun obj(name: String): String = root.get(name)?.takeIf { it.isObject }?.toString() ?: "{}"
        val p = root.get("product")
        fun int(name: String) = p.get(name)?.takeIf { it.isNumber }?.asInt()
        val product = PresetProduct(
            example = p.get("example").asString(),
            mode = SellingMode.valueOf(p.get("mode").asString()),
            leadDays = int("leadDays"), arrivesInDays = int("arrivesInDays"), depositPercent = int("depositPercent"),
            durationMinutes = int("durationMinutes"), serviceAt = p.get("serviceAt")?.asString()?.let(ServiceAt::valueOf),
            options = items(p.get("options")).map { it.get(0).asString() to it.get(1).asString() },
            details = p.get("details")?.asString(),
        )
        val hours = items(root.get("hours")).map { h -> DayHours(h.get(0).asInt(), h.get(1).asString(), h.get(2).asString()) }
        return Preset(type, root.get("label").asString(), root.get("hint").asString(), product, obj("rules"), obj("voice"), obj("messages"), hours)
    }

    private fun items(node: JsonNode?): List<JsonNode> = if (node == null || !node.isArray) emptyList() else (0 until node.size()).map { node.get(it) }

    /**
     * Fills the shop's empty settings from [preset]: rule, voice and message keys the shop hasn't set (`preset || own`
     * keeps every key the shop has), and opening hours only when there are none. Records the shop type. The caller
     * checks who may do this.
     */
    fun apply(jdbc: JdbcClient, businessId: UUID, preset: Preset) {
        jdbc.sql(
            """
            UPDATE business SET shop_type = :t,
                   rules = CAST(:r AS jsonb) || rules,
                   voice = CAST(:v AS jsonb) || voice,
                   messages = CAST(:m AS jsonb) || messages,
                   opening_hours = CASE WHEN opening_hours = '[]'::jsonb THEN CAST(:h AS jsonb) ELSE opening_hours END
            WHERE id = :b
            """.trimIndent(),
        ).param("t", preset.type.name).param("r", preset.rulesJson).param("v", preset.voiceJson).param("m", preset.messagesJson)
            .param("h", mapper.writeValueAsString(preset.hours)).param("b", businessId).update()
    }
}
