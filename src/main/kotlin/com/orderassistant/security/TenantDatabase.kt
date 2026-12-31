package com.orderassistant.security

import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
import org.springframework.stereotype.Component
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Connection
import javax.sql.DataSource

/**
 * Phase SEC.2: every transaction runs as one shop, and Postgres Row-Level Security (V5) hides every other shop's rows.
 *
 * - The pool's connections run as role `oa_app` (`spring.datasource.hikari.connection-init-sql`), which is subject to RLS.
 * - At the start of each transaction the shop of the current principal is set with `set_config('app.tenant_id', …, true)`.
 *   The `true` makes it transaction-local, so a pooled connection never carries one shop into the next request.
 * - A transaction with no shop is refused. A query outside any transaction sees no rows at all.
 * - The few jobs that must cross shops run through [PlatformDb], which switches the transaction to role `oa_platform`.
 */
class TenantTransactionManager(dataSource: DataSource) : JdbcTransactionManager(dataSource) {

    override fun prepareTransactionalConnection(con: Connection, definition: TransactionDefinition) {
        super.prepareTransactionalConnection(con, definition)
        if (PlatformDb.active()) {
            con.createStatement().use { it.execute("SET LOCAL ROLE oa_platform") }
            return
        }
        val businessId = TenantContext.businessId()
            ?: throw IllegalStateException("Database transaction without a shop: run it as a seller or agent, or through PlatformDb")
        con.prepareStatement("SELECT set_config('app.tenant_id', ?, true)").use {
            it.setString(1, businessId.toString())
            it.execute()
        }
    }
}

/**
 * Cross-shop work: the webhook queue, routing a message by phone number id, finding a seller by email at login,
 * sign-up, and checking who owns a phone number. Always a new transaction, as role `oa_platform`.
 * Only the classes listed in `PlatformAccessTest` may use it.
 */
@Component
@Profile("!eval")
class PlatformDb(transactionManager: TenantTransactionManager) {
    private val tx = TransactionTemplate(transactionManager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }

    /** Nested calls join the platform transaction already open, so they see its uncommitted writes. */
    fun <T> run(block: () -> T): T {
        if (flag.get()) return block()
        flag.set(true)
        try {
            @Suppress("UNCHECKED_CAST")
            return tx.execute { block() } as T
        } finally {
            flag.remove()
        }
    }

    companion object {
        private val flag = ThreadLocal.withInitial { false }
        fun active(): Boolean = flag.get()
    }
}

@Configuration
@Profile("!eval")
@EnableMethodSecurity
class TenantDatabaseConfig {

    @Bean
    fun transactionManager(dataSource: DataSource) = TenantTransactionManager(dataSource)

    /** Flyway runs as the database owner on its own connection, not as `oa_app` from the pool. */
    @Bean
    fun flywayAsOwner(details: JdbcConnectionDetails) = FlywayConfigurationCustomizer {
        it.dataSource(details.jdbcUrl, details.username, details.password)
    }
}
