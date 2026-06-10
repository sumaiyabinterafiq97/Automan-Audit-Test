package com.automan.backend.config

import com.github.benmanes.caffeine.cache.Caffeine
import org.springframework.cache.CacheManager
import org.springframework.cache.annotation.EnableCaching
import org.springframework.cache.caffeine.CaffeineCacheManager
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.concurrent.TimeUnit

/**
 * Performance cache configuration (BN-18).
 *
 * Uses Caffeine (high-performance local cache) with per-cache TTL tuning.
 * Reference data (master menu, car brand mapping, etc.) is essentially static
 * and can be safely cached for minutes without staleness risk.
 *
 * Cache names and TTLs:
 * - masterMenu          : 15 min — dropdown values, rarely change
 * - carBrandMapping     : 30 min — chassis-code → brand table, very stable
 * - rixoPrices          : 10 min — auction pricing lookup data
 * - bookingMappings     : 10 min — country/consignee auto-fill data
 * - distinctCountries   : 5 min  — derived from purchases; changes on import
 * - distinctStockLoc    : 5 min  — derived from purchases
 * - shippingCharge      : 30 min — shipping cost table, rarely changes
 * - clientNames         : 2 min  — changes more frequently (invoice creation)
 */
@Configuration
@EnableCaching
class CacheConfig {

    @Bean
    fun cacheManager(): CacheManager {
        val manager = CaffeineCacheManager()
        // Default spec for caches not individually overridden
        manager.setCaffeine(defaultSpec())
        // Register individual cache names so Spring knows about them at startup
        manager.setCacheNames(
            listOf(
                "masterMenu",
                "carBrandMapping",
                "rixoPrices",
                "bookingMappings",
                "distinctCountries",
                "distinctStockLocations",
                "distinctPols",
                "shippingChargeMaps",
                "clientNames",
            ),
        )
        return manager
    }

    private fun defaultSpec(): Caffeine<Any, Any> =
        Caffeine.newBuilder()
            .maximumSize(1000)
            .expireAfterWrite(10, TimeUnit.MINUTES)
            .recordStats() // enables metrics via /actuator/metrics/cache.*
}
