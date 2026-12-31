package com.orderassistant.whatsapp

import com.orderassistant.agent.AgentProperties
import com.orderassistant.agent.AgentRunner
import com.orderassistant.catalog.Catalog
import com.orderassistant.messaging.BusinessRepository
import com.orderassistant.messaging.CustomerRepository
import com.orderassistant.messaging.EchoHandler
import com.orderassistant.messaging.InboundMessageHandler
import com.orderassistant.messaging.LoggingHandler
import com.orderassistant.messaging.MessageLogRepository
import com.orderassistant.shop.ShopRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.context.annotation.Profile
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import java.nio.file.Path

@Configuration
@Profile("!eval")
@EnableScheduling
@EnableConfigurationProperties(WhatsAppProperties::class, WebhookProperties::class, DevSeedProperties::class)
class WhatsAppConfig {
    private val log = LoggerFactory.getLogger(javaClass)

    @Bean fun signatureVerifier(props: WhatsAppProperties) = SignatureVerifier(props.appSecret)

    @Bean fun whatsAppClient(props: WhatsAppProperties) = WhatsAppClient(props)

    @Bean fun inboundNormalizer() = InboundNormalizer()

    /** The Embabel agent when app.agent.enabled, else the Gate 2 echo when enabled, else log only. */
    @Bean
    @Primary
    fun inboundMessageHandler(
        props: WhatsAppProperties, agentProps: AgentProperties, client: WhatsAppClient, messages: MessageLogRepository,
        agentRunner: ObjectProvider<AgentRunner>,
    ): InboundMessageHandler = when {
        agentProps.enabled -> agentRunner.getObject()
        props.echoEnabled -> EchoHandler(client, messages)
        else -> LoggingHandler()
    }

    @Bean
    fun webhookProcessor(
        events: WebhookEventRepository, businesses: BusinessRepository, customers: CustomerRepository,
        messages: MessageLogRepository, normalizer: InboundNormalizer, handler: InboundMessageHandler,
        tx: TransactionTemplate, mapper: ObjectMapper, settings: WebhookProperties,
    ) = WebhookProcessor(events, businesses, customers, messages, normalizer, handler, tx, mapper, settings)

    /** Dev convenience: make sure the business for the test number exists (P2.0 / Gate 2). */
    @Bean
    fun seedDevBusiness(
        businesses: BusinessRepository, shops: ShopRepository, props: WhatsAppProperties, dev: DevSeedProperties,
    ) = ApplicationRunner {
        if (dev.seedPhoneNumberId.isNotBlank()) {
            val b = businesses.ensure("Dev business (test number)", dev.seedPhoneNumberId)
            log.info("Dev business ready: {} for phone number id {}", b.id, dev.seedPhoneNumberId)
            if (dev.seedCatalog.isNotBlank()) {
                val catalog = Catalog.load(Path.of(dev.seedCatalog))
                val seeded = shops.seedIfEmpty(b.id, catalog, dev.seedStock, dev.seedDeliveryFeeMinor, dev.seedDescription, dev.seedPolicies)
                if (seeded) log.info("Dev shop seeded from {}: {} products, {} delivery areas", dev.seedCatalog, catalog.products.size, catalog.deliveryAreas.size)
            }
        }
        if (props.appSecret.isBlank()) log.warn("WHATSAPP_APP_SECRET is not set: every webhook POST will be rejected")
        if (props.verifyToken.isBlank()) log.warn("WHATSAPP_VERIFY_TOKEN is not set: Meta's webhook verification will fail")
    }
}
