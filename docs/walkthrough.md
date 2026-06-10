# Performance Refactor Walkthrough

This walkthrough details the performance refactoring work successfully completed for the Automan application across **Phase 1 (Quick Wins)** and **Phase 2 (Structural Improvements)**.

---

## 🛠️ Changes Made

### 1. Phase 1 — Quick Wins
* **P1-A: SQL Logging Noise Reduction**
  * Configured `logging.level.org.hibernate.SQL` and `BasicBinder` to `WARN` in both [application.yml](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/resources/application.yml) and [application-docker.yml](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/resources/application-docker.yml). This avoids logging thousands of SQL queries and parameter bindings to the console under production/Docker environments.
* **P1-B: Spring-managed ObjectMapper Injection**
  * Injected Spring's default `ObjectMapper` bean into [PurchaseService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/PurchaseService.kt), replacing the local instant instantiation of `com.fasterxml.jackson.databind.ObjectMapper()` inside `updatePurchasePartial`.
* **P1-C: JDBC Batching Activation**
  * Replaced row-by-row `.save()` loops with `.saveAll()` batch execution inside [PurchaseService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/PurchaseService.kt) for multi-row actions: `markPurchasesAsBookingRequested`, `unmarkBookingRequestedForChassis`, `linkPurchasesToClient`, `markPurchasesAsInvoiceConfirmed`, etc.
* **P1-D: Database Index Tuning**
  * Created Flyway migration [V38__performance_indexes.sql](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/resources/db/migration/V38__performance_indexes.sql) to add performance indexes on `purchases`, `events`, and `invoice_history_line`.
* **P1-E: Static Assets & Compression Tuning**
  * Tuned [nginx.conf](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/docker/nginx/nginx.conf) to activate gzip compression on common text/JSON types, configure immutable caching headers for content-hashed JS/CSS assets, and enable API proxy buffering.
* **P1-F: Redundant Query Elimination**
  * Removed redundant `findById` calls inside `updatePurchasePartial` in [PurchaseService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/PurchaseService.kt).

### 2. Phase 2 — Structural Improvements
* **P2-A: Batch Workflow Status Recalculation**
  * Refactored `recomputeByPurchaseIds` inside [PurchaseWorkflowService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/PurchaseWorkflowService.kt) to load all purchases in one bulk query and batch save status modifications via `saveAll()`.
* **P2-B: Spring Cache with Caffeine Integration**
  * Added `caffeine` dependency to [build.gradle.kts](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/build.gradle.kts) and created [CacheConfig.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/config/CacheConfig.kt).
  * Annotated reference data retrieval methods with `@Cacheable` and eviction rules with `@CacheEvict` in [MasterMenuService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/MasterMenuService.kt), [CarBrandMappingService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/CarBrandMappingService.kt), and [PurchaseService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/PurchaseService.kt).
* **P2-C: Rixo History N+1 Query Fix**
  * Modified `listAllRows()` inside [RixoHistoryService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/RixoHistoryService.kt) to fetch purchases using a new bulk query `findByChassisTokenIn` in [PurchaseRepository.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/repository/PurchaseRepository.kt) and group results in-memory.
* **P2-D: Invoice History N+1 Query Fix**
  * Modified `listAllRows()` inside [InvoiceHistoryService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/InvoiceHistoryService.kt) to load all invoice lines at once using `findByInvoiceHistoryIdInOrderBySortOrderAsc` in [InvoiceHistoryLineRepository.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/repository/InvoiceHistoryLineRepository.kt).
* **P2-E: Shipping History N+1 Query Fix**
  * Refactored `listAllRows()` inside [ShippingHistoryService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/ShippingHistoryService.kt) to query existing invoiced chassis in bulk using `findInvoicedChassis` in [InvoiceHistoryLineRepository.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/repository/InvoiceHistoryLineRepository.kt).
* **P2-F: CSV Import Speedup**
  * Refactored `importPurchases` in [PurchaseService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/PurchaseService.kt) to pre-fetch existing purchases (via `findByChassisIn`) and client mappings. Utilizes bulk saving (`saveAll()`) with automatic fallback to single-entity saves on error to maintain precise reporting.
* **P2-G: Client ID Lookup Optimization**
  * Refactored three lookup locations in [InvoiceHistoryService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/InvoiceHistoryService.kt) to use bulk-fetch helper `getPurchasesByIds` instead of loading purchases one by one.

---

## 🧪 Validation & Testing

* **Automated Integration & Unit Tests:**
  * Ran all backend tests using `./gradlew test`.
  * Fixed cache-pollution failure in [PurchaseCountriesBookingIntegrationTest.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/test/kotlin/com/automan/backend/controller/PurchaseCountriesBookingIntegrationTest.kt) by evicting Spring Caches inside `@BeforeEach` setup.
  * **All 92 tests built and passed successfully!**
