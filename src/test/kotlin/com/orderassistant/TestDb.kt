package com.orderassistant

import com.orderassistant.console.SellerPrincipal
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.testcontainers.postgresql.PostgreSQLContainer

/**
 * Test-only database access as the container's owner (a superuser), outside Row-Level Security: for setup,
 * TRUNCATE and assertions across shops. The app itself never connects like this (Phase SEC).
 */
fun ownerJdbc(postgres: PostgreSQLContainer): JdbcClient =
    JdbcClient.create(DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password))

/** Runs [block] signed in as [seller], as the console would. */
fun <T> asSeller(seller: SellerPrincipal, block: () -> T): T {
    val previous = SecurityContextHolder.getContext()
    SecurityContextHolder.setContext(
        SecurityContextHolder.createEmptyContext().apply {
            authentication = UsernamePasswordAuthenticationToken.authenticated(seller, null, seller.authorities)
        },
    )
    try {
        return block()
    } finally {
        SecurityContextHolder.setContext(previous)
    }
}
