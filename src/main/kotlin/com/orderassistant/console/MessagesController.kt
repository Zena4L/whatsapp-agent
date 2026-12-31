package com.orderassistant.console

import com.orderassistant.shop.BotVoice
import com.orderassistant.shop.EmojiLevel
import com.orderassistant.shop.MessageGroup
import com.orderassistant.shop.MessageKey
import com.orderassistant.shop.Messages
import com.orderassistant.shop.ReplyLanguage
import com.orderassistant.shop.ShopRepository
import com.orderassistant.shop.Tone
import com.orderassistant.shop.Wording
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.servlet.mvc.support.RedirectAttributes

/**
 * Phase C.5: the assistant's voice and the seller's own wording for customer messages. Saving is refused when a message
 * drops a placeholder it needs ([Messages.problem]), so prices, totals and payment details always come from code.
 */
@Controller
@ConsolePage
@Profile("!eval")
@RequestMapping("/console/messages")
class MessagesController(
    private val admin: ShopAdminRepository,
    private val businesses: com.orderassistant.messaging.BusinessRepository,
    private val shops: ShopRepository,
) {

    @GetMapping
    fun page(@AuthenticationPrincipal seller: SellerPrincipal, @RequestParam(required = false) open: String?, model: Model): String {
        val name = shopName(seller)
        val wording = shops.wording(seller.businessId)
        model.addAttribute("active", "messages")
        model.addAttribute("open", open)
        model.addAttribute("voice", wording.voice)
        model.addAttribute("tones", Tone.entries)
        model.addAttribute("emojiLevels", EmojiLevel.entries)
        model.addAttribute("languages", ReplyLanguage.entries)
        model.addAttribute("groups", MessageGroup.entries.map { g -> MessageGroupView(g.label, MessageKey.entries.filter { it.group == g }.map { MessageRow.of(it, wording, name) }) })
        return "console/messages"
    }

    @PostMapping("/voice")
    fun saveVoice(@AuthenticationPrincipal seller: SellerPrincipal, flash: RedirectAttributes, @RequestParam params: Map<String, String>): String {
        VoiceForm.parse(params).fold(
            { admin.saveVoice(seller.businessId, it); flash.addFlashAttribute("notice", "Saved your assistant's voice.") },
            { flash.addFlashAttribute("error", it.message) },
        )
        return "redirect:/console/messages"
    }

    @PostMapping("/{key}")
    fun save(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable key: String, @RequestParam(defaultValue = "") text: String, flash: RedirectAttributes): String {
        val k = key(key)
        val problem = Messages.problem(k, text)
        if (problem != null) {
            flash.addFlashAttribute("error", "${k.label}: $problem")
        } else {
            // Saving the default wording unchanged just keeps the default (so later default improvements still apply).
            admin.saveMessage(seller.businessId, k, text.trim().takeIf { it != k.default })
            flash.addFlashAttribute("notice", "Saved \"${k.label}\".")
        }
        return "redirect:/console/messages?open=${k.name.lowercase()}#${k.name.lowercase()}"
    }

    @PostMapping("/{key}/reset")
    fun reset(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable key: String, flash: RedirectAttributes): String {
        val k = key(key)
        admin.saveMessage(seller.businessId, k, null)
        flash.addFlashAttribute("notice", "\"${k.label}\" is back to the default wording.")
        return "redirect:/console/messages?open=${k.name.lowercase()}#${k.name.lowercase()}"
    }

    /** The live preview under a message as the seller types: the text filled with sample values, or why it can't be saved. */
    @PostMapping("/{key}/preview")
    fun preview(@AuthenticationPrincipal seller: SellerPrincipal, @PathVariable key: String, @RequestParam(defaultValue = "") text: String, model: Model): String {
        val k = key(key)
        val voice = shops.wording(seller.businessId).voice
        model.addAttribute("row", MessageRow.preview(k, text, voice, shopName(seller)))
        return "console/messages :: preview"
    }

    private fun key(name: String) = MessageKey.of(name.uppercase()) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)

    private fun shopName(seller: SellerPrincipal) = checkNotNull(businesses.findById(seller.businessId)) { "Seller's business is gone" }.name
}

data class MessageGroupView(val label: String, val rows: List<MessageRow>)

/** One message on the Messages page. */
data class MessageRow(
    val key: String, val anchor: String, val label: String, val text: String, val custom: Boolean,
    val placeholders: List<PlaceholderView>, val preview: String, val problem: String?,
) {
    companion object {
        fun of(k: MessageKey, wording: Wording, shopName: String): MessageRow {
            val own = wording.messages[k]
            return MessageRow(k.name, k.name.lowercase(), k.label, own ?: k.default, own != null,
                k.placeholders.keys.map { PlaceholderView("{$it}", it in k.required) }, Messages.preview(k, own, shopName, wording.voice), null)
        }

        fun preview(k: MessageKey, text: String, voice: BotVoice, shopName: String): MessageRow {
            val problem = Messages.problem(k, text)
            return MessageRow(k.name, k.name.lowercase(), k.label, text, true, emptyList(),
                if (problem == null) Messages.preview(k, text, shopName, voice) else "", problem)
        }
    }
}

data class PlaceholderView(val name: String, val required: Boolean)

/** The voice form, posted. */
object VoiceForm {
    fun parse(params: Map<String, String>): Result<BotVoice> {
        fun fail(m: String) = Result.failure<BotVoice>(IllegalArgumentException(m))
        val name = params["bot_name"]?.trim()?.replace(Regex("\\s+"), " ")?.ifEmpty { null }
        if (name != null && name.length > BotVoice.MAX_NAME) return fail("Keep the assistant's name under ${BotVoice.MAX_NAME} characters.")
        if (name != null && name.any { it == '{' || it == '}' }) return fail("The assistant's name can't contain { or }.")
        val signOff = params["sign_off"]?.trim()?.replace(Regex("\\s+"), " ")?.ifEmpty { null }
        if (signOff != null && signOff.length > BotVoice.MAX_SIGN_OFF) return fail("Keep the sign-off under ${BotVoice.MAX_SIGN_OFF} characters.")
        val tone = Tone.entries.firstOrNull { it.name == params["tone"] } ?: return fail("Choose a tone.")
        val emoji = EmojiLevel.entries.firstOrNull { it.name == params["emoji"] } ?: return fail("Choose whether to use emoji.")
        val language = ReplyLanguage.entries.firstOrNull { it.name == params["language"] } ?: return fail("Choose the reply language.")
        return Result.success(BotVoice(name, tone, emoji, language, signOff))
    }
}
