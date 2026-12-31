package com.orderassistant.whatsapp

import com.orderassistant.messaging.BusinessRepository
import com.orderassistant.messaging.CustomerRepository
import com.orderassistant.messaging.EchoHandler
import com.orderassistant.messaging.InboundMessageHandler
import com.orderassistant.messaging.LoggingHandler
import com.orderassistant.messaging.MessageLogRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper

@Configuration
@Profile("!eval")
@EnableScheduling
@EnableConfigurationProperties(WhatsAppProperties::class)
class WhatsAppConfig {
    private val log = LoggerFactory.getLogger(javaClass)

    @Bean fun signatureVerifier(props: WhatsAppProperties) = SignatureVerifier(props.appSecret)

    @Bean fun whatsAppClient(props: WhatsAppProperties) = WhatsAppClient(props)

    @Bean fun inboundNormalizer() = InboundNormalizer()

    @Bean
    fun inboundMessageHandler(props: WhatsAppProperties, client: WhatsAppClient, messages: MessageLogRepository): InboundMessageHandler =
        if (props.echoEnabled) EchoHandler(client, messages) else LoggingHandler()

    @Bean
    fun webhookProcessor(
        events: WebhookEventRepository, businesses: BusinessRepository, customers: CustomerRepository,
        messages: MessageLogRepository, normalizer: InboundNormalizer, handler: InboundMessageHandler,
        tx: TransactionTemplate, mapper: ObjectMapper,
        @Value("\${app.webhooks.max-attempts:5}") maxAttempts: Int,
    ) = WebhookProcessor(events, businesses, customers, messages, normalizer, handler, tx, mapper, maxAttempts)

    /** Dev convenience: make sure the business for the test number exists (P2.0 / Gate 2). */
    @Bean
    fun seedDevBusiness(
        businesses: BusinessRepository, props: WhatsAppProperties,
        @Value("\${app.dev.seed-phone-number-id:}") phoneNumberId: String,
    ) = ApplicationRunner {
        if (phoneNumberId.isNotBlank()) {
            val b = businesses.ensure("Dev business (test number)", phoneNumberId)
            log.info("Dev business ready: {} for phone number id {}", b.id, phoneNumberId)
        }
        if (props.appSecret.isBlank()) log.warn("WHATSAPP_APP_SECRET is not set: every webhook POST will be rejected")
        if (props.verifyToken.isBlank()) log.warn("WHATSAPP_VERIFY_TOKEN is not set: Meta's webhook verification will fail")
    }
}
