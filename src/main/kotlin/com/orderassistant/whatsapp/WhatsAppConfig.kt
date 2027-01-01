package com.orderassistant.whatsapp

import com.orderassistant.agent.AgentProperties
import com.orderassistant.agent.AgentRunner
import com.orderassistant.catalog.Catalog
import com.orderassistant.console.ConsoleProperties
import com.orderassistant.console.TokenCipher
import com.orderassistant.security.TenantContext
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
@EnableConfigurationProperties(WhatsAppProperties::class, WebhookProperties::class, DevSeedProperties::class, ConsoleProperties::class)
class WhatsAppConfig {
    private val log = LoggerFactory.getLogger(javaClass)

    @Bean fun signatureVerifier(props: WhatsAppProperties) = SignatureVerifier(props.appSecret)

    @Bean fun tokenCipher(console: ConsoleProperties) = TokenCipher(console.encryptionKey)

    /** Sends with the business's own token when it connected one (Phase S, G1); see [SendingToken] for the rest. */
    @Bean
    fun whatsAppClient(props: WhatsAppProperties, accounts: WhatsAppAccountRepository, cipher: TokenCipher) =
        WhatsAppClient(props, tokenFor = { phoneNumberId ->
            SendingToken.choose(phoneNumberId, accounts.tokenFor(phoneNumberId), props.platformPhoneNumberId, cipher::decrypt, props.localGraph)
        })

    @Bean fun inboundNormalizer() = InboundNormalizer()

    /**
     * The Embabel agent when app.agent.enabled and the business has gone live (business.agent_enabled, Phase S),
     * else the Gate 2 echo when enabled, else log only.
     */
    @Bean
    @Primary
    fun inboundMessageHandler(
        props: WhatsAppProperties, agentProps: AgentProperties, client: WhatsAppClient, messages: MessageLogRepository,
        agentRunner: ObjectProvider<AgentRunner>,
    ): InboundMessageHandler {
        val echo = EchoHandler(client, messages)
        val logOnly = LoggingHandler()
        return InboundMessageHandler { message, context ->
            when {
                agentProps.enabled && context.business.agentEnabled -> agentRunner.getObject().handle(message, context)
                props.echoEnabled -> echo.handle(message, context)
                else -> logOnly.handle(message, context)
            }
        }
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
        if (dev.seedPhoneNumberId.isNotBlank() && !dev.enabled) {
            log.info("Dev seed skipped: DEV_ENABLED is off (the platform number is not turned into a sample shop)")
        }
        if (dev.enabled && dev.seedPhoneNumberId.isNotBlank()) {
            val b = businesses.ensure("Dev business (test number)", dev.seedPhoneNumberId)
            log.info("Dev business ready: {} for phone number id {}", b.id, dev.seedPhoneNumberId)
            if (dev.seedCatalog.isNotBlank()) {
                val catalog = Catalog.load(Path.of(dev.seedCatalog))
                val seeded = TenantContext.asSystem(b.id) {
                    shops.seedIfEmpty(b.id, catalog, dev.seedStock, dev.seedDeliveryFeeMinor, dev.seedDescription, dev.seedPolicies)
                }
                if (seeded) log.info("Dev shop seeded from {}: {} products, {} delivery areas", dev.seedCatalog, catalog.products.size, catalog.deliveryAreas.size)
            }
        }
        if (props.appSecret.isBlank()) log.warn("WHATSAPP_APP_SECRET is not set: every webhook POST will be rejected")
        if (props.verifyToken.isBlank()) log.warn("WHATSAPP_VERIFY_TOKEN is not set: Meta's webhook verification will fail")
    }
}

/** SEC.8: which token a number sends with. */
object SendingToken {
    /**
     * The shop's own token when it connected one. Null (meaning the platform's token) only for a number no shop
     * connected, or the platform's own number. A number a shop connected without a token throws: it never sends
     * with the platform's token, so a shop can't use a number just by typing its id. Against a local fake Graph
     * ([localGraph]) nothing reaches Meta, so such a number falls back to the platform token as before.
     */
    fun choose(
        phoneNumberId: String, connected: ConnectedToken?, platformPhoneNumberId: String, decrypt: (String) -> String,
        localGraph: Boolean = false,
    ): String? {
        if (connected == null) return null
        connected.encrypted?.let { return decrypt(it) }
        if (localGraph) return null
        if (platformPhoneNumberId.isNotBlank() && phoneNumberId == platformPhoneNumberId) return null
        throw IllegalStateException("Number $phoneNumberId was connected without its own access token; the shop must connect it again with one")
    }
}
