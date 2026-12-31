package com.orderassistant.whatsapp

/**
 * Where agent replies go. [WhatsAppClient] sends them to WhatsApp; the console test chat captures them instead
 * (Phase S, S.5), so a seller can try the real agent without a customer receiving anything.
 */
interface MessageSender {
    /** Returns the id of the sent message (a wamid for WhatsApp). */
    fun sendText(phoneNumberId: String, to: String, body: String, replyTo: String? = null): String
    fun sendButtons(phoneNumberId: String, to: String, body: String, buttons: List<ReplyButton>): String
    fun sendList(phoneNumberId: String, to: String, body: String, buttonLabel: String, sections: List<ListSection>): String

    /**
     * Phase I.9: an approved message template, the only kind a business may send outside the 24-hour window.
     * [params] fill the template body's {{1}}, {{2}}, ... in order.
     */
    fun sendBodyTemplate(phoneNumberId: String, to: String, name: String, language: String, params: List<String>): String
}
