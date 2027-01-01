package com.orderassistant.agent

import com.embabel.agent.core.AgentPlatform
import com.orderassistant.messaging.MessageLogRepository
import com.orderassistant.shop.OrderService
import com.orderassistant.shop.ShopRepository
import com.orderassistant.whatsapp.WhatsAppClient
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Lazy
import org.springframework.context.annotation.Profile

@Configuration
@Profile("!eval")
@EnableConfigurationProperties(AgentProperties::class)
class AgentConfig {

    @Bean
    fun shopBrain(props: AgentProperties, orders: OrderService, states: ConversationStateRepository, handoffs: HandoffRepository) =
        ShopBrain(props, orders, states, handoffs)

    /** Lazy: only created when app.agent.enabled picks it as the inbound handler. */
    @Bean
    @Lazy
    fun agentRunner(
        platform: AgentPlatform, shops: ShopRepository, states: ConversationStateRepository, orders: OrderService,
        messages: MessageLogRepository, client: WhatsAppClient, conversations: MessageLogConversationFactory, props: AgentProperties,
        customers: com.orderassistant.messaging.CustomerRepository, voice: com.orderassistant.listening.VoiceNotes,
        photos: com.orderassistant.photos.CustomerPhotos,
        billing: com.orderassistant.billing.BillingService, handoffs: HandoffRepository,
    ) = AgentRunner(platform, shops, states, orders, messages, client, conversations, props, customers, voice, photos, billing = billing, handoffs = handoffs)
}
