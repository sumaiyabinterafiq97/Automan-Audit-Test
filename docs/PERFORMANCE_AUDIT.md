# PERFORMANCE_AUDIT.md
## Automan Car Purchase Management System — Comprehensive Performance Audit
> **Audited by:** Principal Software Architect & Performance Engineer
> **Date:** 2026-06-10
> **Stack:** Spring Boot 3.2 / Kotlin 1.9 / MySQL 8 / Kotlin-JS (Webpack) / Docker / Nginx

---

## Executive Summary

The application is a well-structured car-purchase workflow tool, but several systemic patterns will create serious bottlenecks as data volume grows. The most impactful issues are:

1. **N+1 query loops** scattered across core services — each loop iteration fires an individual `SELECT` or `UPDATE` against the database.
2. **`findAll()` on the `purchases` table** (the primary data entity) in multiple code paths with no pagination — entire table loaded into JVM heap every call.
3. **No caching layer whatsoever** — every request goes directly to MySQL, even for static / slowly-changing reference data.
4. **Per-record `save()` calls inside `@Transactional` loops** — defeats JDBC batch insert optimisation and generates N round-trips.
5. **Full-text `LIKE '%...%'` searches** on columns without FULLTEXT indexes.
6. **`show-sql: true` + `TRACE` logging in production configs** — massive I/O overhead.
7. **Missing composite indexes** for the most common multi-column query predicates.
8. **Workflow recompute on every save** — triggers extra SELECT + UPDATE per modified purchase.
9. **`ObjectMapper` instantiation inside a hot loop** — allocates a new heavy object on every partial update.

---

## Section 1 — Database Layer

### BN-01 · `purchases` full-table scan on `LIKE '%term%'` searches
**File:** [PurchaseRepository.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/repository/PurchaseRepository.kt#L16-L29)

```sql
-- searchPurchases: 12 OR-conditions, each with a leading wildcard
LOWER(p.chassis) LIKE LOWER(CONCAT('%', :searchTerm, '%'))
OR LOWER(p.carName) LIKE LOWER(CONCAT('%', :searchTerm, '%'))
OR ... (12 more columns)
```
- **Root Cause:** Leading wildcard `%` makes index use impossible. MySQL must do a full table scan per OR branch.
- **Also affected:** `searchPurchasesKeyFieldsContains`, `findByCarNameContainingIgnoreCase`, `findByClientNameContainingIgnoreCase`, `findByDateContainingIgnoreCase`, `findByAuctionHouseContainingIgnoreCase`.
- **Impact:** O(N) per search. With 10,000 rows this easily takes 2–10 seconds. Every user keystroke/search triggers this.
- **Estimated Impact:** 🔴 HIGH — directly experienced by users.
- **Fix:** Add `FULLTEXT INDEX` on commonly searched columns or use a GENERATED column + prefix-indexed approach. For the paginated search APIs, at minimum use `LOWER(chassis) LIKE LOWER(:q || '%')` (prefix match — index can be used).

---

### BN-02 · `getAllPurchases()` loads entire table without pagination
**File:** [PurchaseService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/PurchaseService.kt#L90-L92)

```kotlin
fun getAllPurchases(): List<Purchase> {
    return purchaseRepository.findAll()   // NO LIMIT
}
```
- **Root Cause:** `findAll()` fetches every row. Called by: `sortPurchases()` (in-memory sort), `filterByCarName/AuctionHouse/ClientName/Date()`, and the old (non-paginated) `searchPurchases()`.
- **Also called from:** `markPurchasesAsBookingRequested` loop, and older controller endpoints.
- **Impact:** With even 5,000 purchase records the heap will be loaded with ~30 MB of data per request. With concurrent users this will cause GC pressure and slow-downs.
- **Estimated Impact:** 🔴 HIGH — memory + latency.
- **Fix:** Remove `getAllPurchases()` from all non-administrative paths. Apply database-side filtering/sorting (JPA `Specification` or explicit queries) and always paginate via `Pageable`.

---

### BN-03 · N+1 queries in `markPurchasesAsBookingRequested` and similar batch loops
**File:** [PurchaseService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/PurchaseService.kt#L577-L602)

```kotlin
for (id in purchaseIds) {
    val existingPurchase = purchaseRepository.findById(id)   // N SELECTs
    purchaseRepository.save(updatedPurchase)                  // N UPDATEs
}
// Followed by:
return updatedPurchases.map { up ->
    purchaseRepository.findById(oid)  // N more SELECTs
}
```
- **Root Cause:** Each iteration fires a `SELECT` + `UPDATE` + a final `SELECT` to re-fetch — total **3N database round-trips**.
- **Also affected:** `markPurchasesAsInvoiceConfirmed`, `markPurchasesAsRixoRequestedTrue`, `linkPurchasesToClient`, `unmarkBookingRequestedForChassis`, `unmarkInvoiceConfirmedForChassis`, `markPurchasesAsInvoiceConfirmedByChassis`.
- **Impact:** For a batch of 50 purchases: 150+ queries. Latency ~1.5–5 seconds just for the DB round-trips.
- **Estimated Impact:** 🔴 HIGH — core booking/invoice workflow.
- **Fix:** Use a single `@Modifying @Query("UPDATE Purchase p SET p.field = :val WHERE p.id IN :ids")` bulk update followed by one `findAllById()`.

---

### BN-04 · N+1 queries in `RixoHistoryService.listAllRows()`
**File:** [RixoHistoryService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/RixoHistoryService.kt#L93-L107)

```kotlin
rixoHistoryRepository.findAll().map { e ->
    // computeHistoryRowRixoConfirmedStrict calls:
    //   matchedPurchaseIdsForRixoHistoryRow (for each chassis token: purchaseRepository.findByChassisToken)
    //   then for each purchaseId: purchaseRepository.findById(purchaseId)
    // computeHistoryRowRixoConfirmedAtIso calls the same twice more
    // historyRowHasAnyMatchedPurchaseBookingRequested calls it again
}
```
- **Root Cause:** For each of N history rows, 3–4 methods each query the purchase table multiple times. A page with 20 Rixo history rows triggers 60+ DB calls.
- **Impact:** `listAllRows()` is the primary page load call for the Rixo History page — users experience several-second loads.
- **Estimated Impact:** 🔴 HIGH — worst N+1 in the codebase.
- **Fix:** Pre-fetch all relevant purchases in bulk (by all chassis tokens) into an in-memory map before the mapping loop, then resolve from map.

---

### BN-05 · N+1 queries in `InvoiceHistoryService.listAllRows()`
**File:** [InvoiceHistoryService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/InvoiceHistoryService.kt#L39-L63)

```kotlin
invoiceHistoryRepository.findAll().map { h ->
    val lines = invoiceHistoryLineRepository.findByInvoiceHistoryIdOrderBySortOrderAsc(h.id!!)
    // 1 SELECT per invoice header → N SELECTs for N invoices
}
```
- **Root Cause:** Classic N+1. No JOIN or batch fetch is used.
- **Impact:** 50 invoices = 51 queries. Response time grows linearly with invoice count.
- **Estimated Impact:** 🟠 MEDIUM-HIGH.
- **Fix:** Add `@OneToMany(fetch = FetchType.LAZY)` on `InvoiceHistory` → lines and use a JOIN FETCH, OR batch-load all lines and group by `invoice_history_id` in Java.

---

### BN-06 · `ShippingHistoryService.listAllRows()` queries invoice table per row
**File:** [ShippingHistoryService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/ShippingHistoryService.kt#L28-L48)

```kotlin
shippingHistoryRepository.findAll().map { e ->
    invoiceHistoryLineRepository.existsByChassis(e.chassis)  // N queries
}
```
- **Root Cause:** N+1. One `EXISTS` query per shipping row.
- **Impact:** 100 shipping rows = 101 queries for this endpoint.
- **Estimated Impact:** 🟠 MEDIUM-HIGH.
- **Fix:** Fetch all invoiced chassis as a `Set<String>` first, then do in-memory lookup.

---

### BN-07 · Missing composite indexes for booking/invoice filtering queries
**File:** [01-init-multiplatform.sql](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/database/01-init-multiplatform.sql#L175-L181)

The `purchases` table has single-column indexes but the most expensive query predicates combine multiple columns:

| Query | Predicates used | Missing Composite Index |
|---|---|---|
| `findFilteredPurchasesByCountryAndPol` | `country + pol + booking_requested + rixo_confirmed` | `(country, pol, booking_requested)` |
| `findByConsigneeAndVesselAndShipmentDate` | `consignee + vessel + shippment_date + booking_requested` | `(vessel, shippment_date, booking_requested)` |
| `findDistinctCountriesWithPendingBooking` | `booking_requested + rixo_confirmed` | `(booking_requested, rixo_confirmed)` |
| `findByBookingId` | `booking_id` | ✅ Already indexed |
| Workflow status filters | `workflow_status + invoice_confirmed` | `(workflow_status)` |

- **Root Cause:** Schema only has single-column indexes; composite predicates force MySQL to intersect or scan.
- **Impact:** Car Booking page (dropdown population) fires several of these queries; each can be slow on large tables.
- **Estimated Impact:** 🟠 MEDIUM-HIGH.

---

### BN-08 · `UPPER(TRIM(COALESCE(p.rixoConfirmed, ''))) IN ('TRUE', '1')` is not sargable
**File:** [PurchaseRepository.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/repository/PurchaseRepository.kt#L34-L51)

- **Root Cause:** Wrapping a column in `UPPER(TRIM(COALESCE(...)))` prevents MySQL from using any index on `rixo_confirmed`.
- **Impact:** Every query filtering by Rixo confirmed/requested (booking page, car search, Rixo history sync) does a full scan.
- **Fix:** Normalise stored values to `'TRUE'` / `'FALSE'` at write time (already mostly done) and then index `rixo_confirmed` directly. Use a simple `= 'TRUE'` predicate.

---

### BN-09 · `clients` table missing primary key + indexes in schema DDL
**File:** [01-init-multiplatform.sql](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/database/01-init-multiplatform.sql#L39-L50)

```sql
CREATE TABLE `clients` (
  `id` bigint NOT NULL,  -- NO AUTO_INCREMENT, NO PRIMARY KEY declared
  ...
```
- **Root Cause:** The `clients` DDL block in the init SQL defines `id` as `bigint NOT NULL` but has **no `AUTO_INCREMENT`** and **no `PRIMARY KEY`** or `UNIQUE KEY` constraint. The constraints appear to be managed elsewhere (Flyway migrations) but the base init script is inconsistent.
- **Impact:** If this script is used without Flyway migrations on top, the clients table will have no PK — full-table sequential scans on every client lookup.
- **Estimated Impact:** 🟠 MEDIUM — important data integrity and query plan issue.

---

### BN-10 · `events` table has no index on `invoice_number`
**File:** [EventRepository.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/repository/EventRepository.kt#L27-L30)

```kotlin
fun findByClientIdAndInvoiceNumberOrderByIdDesc(clientId: Long, invoiceNumber: String)
```
- **Root Cause:** No index on `events.invoice_number`. This query is called from `openInvoiceLedgerCharge`, which is invoked multiple times per invoice save/confirm.
- **Impact:** Invoice confirmation triggers cascaded queries on the events table without index support.
- **Estimated Impact:** 🟠 MEDIUM.
- **Fix:** Add `INDEX idx_event_invoice_number (invoice_number)` and composite `INDEX idx_event_client_invoice (client_id, invoice_number)`.

---

## Section 2 — Application Layer

### BN-11 · `ObjectMapper` instantiation inside a hot-path loop
**File:** [PurchaseService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/PurchaseService.kt#L421-L428)

```kotlin
carPictures = run {
    ...
    else -> com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(carPicturesData)
    // ↑ new ObjectMapper() created on every partial update that sends car pictures
}
```
- **Root Cause:** `ObjectMapper` is expensive to construct (reflection, module scanning). Creating one per request is an anti-pattern.
- **Impact:** Each partial update with car pictures allocates ~500KB–1MB of objects that immediately become GC pressure.
- **Estimated Impact:** 🟡 MEDIUM — memory and CPU cost.
- **Fix:** Inject `ObjectMapper` as a Spring bean (Spring Boot auto-configures one) and reuse it.

---

### BN-12 · `PurchaseWorkflowService.recomputeByPurchaseIds` fires individual SELECT + UPDATE per ID
**File:** [PurchaseWorkflowService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/PurchaseWorkflowService.kt#L37-L41)

```kotlin
fun recomputeByPurchaseIds(ids: Iterable<Long>) {
    for (id in ids.toSet()) {
        recomputeByPurchaseId(id)  // SELECT + optional UPDATE per ID
    }
}
```
- **Root Cause:** Called after every batch operation. For 50 purchases = 50–100 queries just for workflow recompute.
- **Impact:** This doubles the cost of every batch update operation (booking, invoice confirm, rixo confirm).
- **Estimated Impact:** 🔴 HIGH — called after every bulk mutation.
- **Fix:** Implement `recomputeByPurchaseIds` using `findAllById(ids)` then batch-save only changed records.

---

### BN-13 · `updatePurchase` fetches the entity from DB twice after save
**File:** [PurchaseService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/PurchaseService.kt#L544-L560)

```kotlin
val savedPurchase = purchaseRepository.saveAndFlush(purchaseToSave)
val freshPurchase = purchaseRepository.findById(id).orElse(null)   // extra SELECT
...
purchaseWorkflowService.recomputeByPurchaseId(id)  // another SELECT + UPDATE
return purchaseRepository.findById(id).orElse(purchaseToReturn)  // ANOTHER SELECT
```
- **Root Cause:** The developer was working around a perceived JPA caching issue by forcing re-reads, but this results in 3 redundant SELECTs per partial update.
- **Impact:** Every PATCH to a purchase fires 4–5 database queries instead of 1.
- **Estimated Impact:** 🟠 MEDIUM-HIGH.
- **Fix:** Trust JPA's first-level cache; return `savedPurchase` directly after `save()`. If cache invalidation is needed, clear the EntityManager instead of re-fetching.

---

### BN-14 · `recalculateAllBalancesForClient` saves every event even if unchanged
**File:** [EventService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/EventService.kt#L335-L346)

```kotlin
for (event in events) {
    runningBalance += ...
    if (abs(event.runningBalance - runningBalance) > 0.001) {
        eventRepository.save(event.copy(runningBalance = runningBalance))  // Only saves if changed — GOOD
    }
}
```
- **Root Cause:** This part is mostly fine (conditional save). However, the method fetches all events via `findByClientIdOrderByEventDateAscCreatedAtAsc` even for a simple balance-check, and is called for every event add/update/delete. For a client with 500+ events, this is an expensive operation.
- **Impact:** Each event modification triggers a full event list load + N conditional saves.
- **Estimated Impact:** 🟡 MEDIUM.
- **Fix:** Only update events from the changed event forward (not the full history) by implementing an incremental balance recalculation.

---

### BN-15 · `RixoHistoryService` quadruple-fetches purchases per list row
**File:** [RixoHistoryService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/RixoHistoryService.kt#L133-L169)

```kotlin
// For each Rixo history row, these three methods are called:
computeHistoryRowRixoConfirmedStrict(e)   // calls matchedPurchaseIdsForRixoHistoryRow + findById per purchase
computeHistoryRowRixoConfirmedAtIso(e)     // calls computeHistoryRowRixoConfirmedStrict AGAIN + findById again
historyRowHasAnyMatchedPurchaseBookingRequested(e) // calls matchedPurchaseIdsForRixoHistoryRow AGAIN
```
- **Root Cause:** `matchedPurchaseIdsForRixoHistoryRow` calls `purchaseRepository.findByChassisToken(token)` inside a nested loop; these 3 methods duplicate that work. For a row with 5 chassis tokens: each call = 5 queries, 3 calls = 15 queries, and then `findById` for each purchase on top.
- **Impact:** This is the worst case in the codebase. A Rixo history page with 10 rows, each having 5 chassis, can fire 150+ queries just to load the list.
- **Estimated Impact:** 🔴 CRITICAL.
- **Fix:** Compute `matchedPurchaseIds` once, load all purchases in a batch, and pass the result to all three helper methods.

---

### BN-16 · `sortPurchases` loads all purchases then sorts in JVM memory
**File:** [PurchaseService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/PurchaseService.kt#L813-L828)

```kotlin
fun sortPurchases(field: String, order: String): List<Purchase> {
    val allPurchases = getAllPurchases()  // full table load
    return when (field) {
        "date" -> if (order == "asc") allPurchases.sortedBy { it.date } else ...
    }
}
```
- **Root Cause:** Sorting is done in JVM after loading entire table. Should be delegated to MySQL via `ORDER BY`.
- **Impact:** Full table scan + heap allocation + JVM sort = slow and memory-heavy.
- **Estimated Impact:** 🔴 HIGH.
- **Fix:** Pass `Sort` to `findAll(Sort.by(...))` and apply pagination.

---

### BN-17 · `resolveClientIdFromName` fires a DB query per purchase during CSV import
**File:** [PurchaseService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/PurchaseService.kt#L956-L976)

```kotlin
for (purchase in purchases) {
    val existing = purchaseRepository.findByChassis(purchase.chassis).firstOrNull()  // SELECT per purchase
    val resolvedClientId = resolveClientIdFromName(purchase.clientName)              // SELECT per purchase
    ...
    purchaseRepository.save(updated)  // UPDATE per purchase
}
purchaseWorkflowService.recomputeByPurchaseIds(savedPurchases.mapNotNull { it.id }) // N×(SELECT+UPDATE)
```
- **Root Cause:** For a 500-row CSV import: 500 chassis lookups + 500 client lookups + 500 saves + 1500 workflow recomputes = 3,000+ queries.
- **Impact:** CSV import for 500 rows takes minutes instead of seconds.
- **Estimated Impact:** 🔴 HIGH — critical import feature.
- **Fix:** Pre-load all client name → id mappings into a map. Use `saveAll()` with batch insert.

---

## Section 3 — Caching

### BN-18 · Zero caching — no Spring Cache, no Redis, no HTTP caching
**Files:** All service classes, [application.yml](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/resources/application.yml)

- **Affected data:** Reference data (car brand mapping, master menu values, rixo prices, booking mappings, distinct countries/POLs) — all essentially static.
- **Root Cause:** No `@EnableCaching`, no `@Cacheable` annotations, no cache configuration.
- **Impact:** Every page load re-fetches reference data from MySQL. The `master_menu` table (dropdowns) is read on every form load. `car_brand_mapping` (228+ rows) is scanned on every chassis code lookup.
- **Estimated Impact:** 🔴 HIGH — high-frequency reads of rarely-changed data.
- **Fix:**
  - Enable Spring Cache with `@EnableCaching` and Caffeine (local in-memory) or Redis.
  - Annotate: `getMasterMenu`, `getCarBrandMappings`, `getRixoPrices`, `getBookingMappings`, `getDistinctCountries`, `getDistinctStockLocations`, `getDistinctPols`.
  - Set TTL of 5–30 minutes for reference data.

---

### BN-19 · No HTTP response caching headers on API responses
**File:** [nginx.conf](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/docker/nginx/nginx.conf)

- **Root Cause:** Nginx proxies all API calls with no `Cache-Control` headers. Browsers re-fetch the same data on every tab switch or navigation.
- **Impact:** Read-heavy endpoints (master menu, car brands, booking mappings) are fetched fresh on every page load by every user.
- **Estimated Impact:** 🟡 MEDIUM.
- **Fix:** Add `Cache-Control: max-age=300, private` for user-specific data and `max-age=3600, public` for reference data from the Spring controllers (or Nginx itself).

---

## Section 4 — Configuration & Infrastructure

### BN-20 · `show-sql: true` + `TRACE` binder logging in development config bleeds into Docker
**Files:** [application.yml](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/resources/application.yml#L20-L59), [application-docker.yml](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/resources/application-docker.yml#L42-L49)

```yaml
# application.yml (base):
show-sql: true
org.hibernate.type.descriptor.sql.BasicBinder: TRACE  # logs every bound parameter

# application-docker.yml:
org.hibernate.SQL: DEBUG
org.hibernate.type.descriptor.sql.BasicBinder: TRACE  # TRACE in Docker too!
```
- **Root Cause:** These settings are appropriate for local dev but the Docker profile (used in staging/prod) still has `TRACE` on the parameter binder. This dumps every query AND every parameter value to the log — synchronous I/O on every DB operation.
- **Impact:** 10–30% additional CPU/I/O overhead on the application thread for every database interaction. Logs become massive.
- **Estimated Impact:** 🟠 MEDIUM-HIGH.
- **Fix:** Set `show-sql: false` and `org.hibernate.SQL: WARN` and remove TRACE binder in Docker/prod profiles.

---

### BN-21 · HikariCP pool too small for concurrent load
**File:** [application.yml](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/resources/application.yml#L11-L16)

```yaml
hikari:
  maximum-pool-size: 10
  minimum-idle: 5
```
- **Root Cause:** With N+1 patterns (BN-03, BN-15) each request consumes a connection for many sequential queries. When 5 concurrent users each hold a connection for a slow N+1 request, pool exhaustion occurs at `maximum-pool-size=10`.
- **Impact:** Pool starvation → `Connection acquisition timeout` errors under moderate load.
- **Estimated Impact:** 🟡 MEDIUM (depends on load, but critical to address alongside N+1 fixes).
- **Fix:** Fix N+1 issues first (reduces per-request connection hold time), then tune pool. Additionally enable connection keep-alive and health-check query.

---

### BN-22 · MySQL command starts without InnoDB performance tuning
**File:** [docker-compose.multiplatform.yml](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/docker/docker-compose.multiplatform.yml#L26)

```yaml
command: --default-authentication-plugin=mysql_native_password
```
- **Root Cause:** No InnoDB buffer pool size, query cache, or sort buffer configuration. Docker MySQL defaults to minimal settings suitable for a laptop, not application workloads.
- **Impact:** Without a tuned InnoDB buffer pool, frequently-accessed pages miss the cache and require disk I/O.
- **Estimated Impact:** 🟡 MEDIUM.
- **Fix:** Add MySQL configuration: `innodb_buffer_pool_size=512M`, `query_cache_size=64M`, `tmp_table_size=64M`, `max_connections=100`.

---

### BN-23 · Hibernate batch insert configured but negated by per-record saves in loops
**File:** [application.yml](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/resources/application.yml#L26-L29)

```yaml
jdbc:
  batch_size: 20
order_inserts: true
order_updates: true
```
- **Root Cause:** JDBC batching is correctly configured BUT the application always calls `save()` on individual entities inside loops (BN-03, BN-17). Spring Data JPA's `save()` in a loop does NOT use JDBC batching — only `saveAll(List)` does.
- **Impact:** The batch configuration is effectively a no-op; all the overhead is still paid per row.
- **Estimated Impact:** 🟠 MEDIUM-HIGH — easy win.
- **Fix:** Replace all loop `save()` calls with `saveAll(list)` to actually leverage the already-configured batching.

---

### BN-24 · Async thread pool undersized for concurrent imports
**File:** [AsyncConfig.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/config/AsyncConfig.kt)

```kotlin
executor.corePoolSize = 2
executor.maxPoolSize = 5
executor.queueCapacity = 100
```
- **Root Cause:** Only 2–5 threads for async work. If 3 large CSV imports are triggered simultaneously, the 4th waits in queue.
- **Impact:** Long-running imports block the async pool; event imports queue up.
- **Estimated Impact:** 🟡 LOW-MEDIUM.

---

## Section 5 — API Layer

### BN-25 · `listAllRows()` APIs return full entity objects instead of lightweight DTOs
**Files:** `InvoiceHistoryService.listAllRows()`, `ShippingHistoryService.listAllRows()`, `EventService.getAllEvents()`, `ClientService.getAllClients()`

- **Root Cause:** `getAllEvents()` and `getAllClients()` return full JPA entity lists including all fields. The frontend may only need a subset.
- **Impact:** Over-fetching — transferring unused data across the wire. Also prevents HTTP-level caching.
- **Estimated Impact:** 🟡 MEDIUM — payload size and parse overhead on client.

---

### BN-26 · `InvoiceHistoryService.resolveClientIdForCreditCheck` queries purchases one-by-one
**File:** [InvoiceHistoryService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/InvoiceHistoryService.kt#L199)

```kotlin
val fromPurchases = request.purchaseIds.mapNotNull { purchaseService.getPurchaseById(it)?.clientId }.distinct()
```
- **Root Cause:** `getPurchaseById` is called N times (once per purchase ID). Should use `findAllById(request.purchaseIds)`.
- **Impact:** For an invoice with 10 line items: 10 queries instead of 1.
- **Estimated Impact:** 🟡 MEDIUM.

---

### BN-27 · No Nginx gzip compression configured for API responses
**File:** [nginx.conf](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/docker/nginx/nginx.conf)

- **Root Cause:** No `gzip on` directive in the Nginx configuration. JSON API responses, which are text-heavy, could be compressed 60–80%.
- **Impact:** Higher bandwidth usage, slower perceived response times especially on mobile or slow connections.
- **Estimated Impact:** 🟡 MEDIUM.

---

## Section 6 — Frontend & Build

### BN-28 · Nginx caches JS/CSS only 1 hour when no version query param
**File:** [nginx.conf](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/docker/nginx/nginx.conf#L12-L25)

```nginx
if ($args ~ "v=") {
    expires 1h;  # too short — versioned assets should cache 1 year
}
if ($args !~ "v=") {
    expires 1y;  # unversioned assets cached forever — but then cache-busting fails
}
```
- **Root Cause:** The logic is inverted. Versioned assets (with `?v=`) should be cached indefinitely (immutable). Unversioned assets should not be cached (or only briefly).
- **Impact:** Versioned assets are re-downloaded every hour. Cache-busting doesn't work correctly for unversioned assets.
- **Estimated Impact:** 🟡 MEDIUM — frontend performance.

---

### BN-29 · No HTTP/2 configured on Nginx
**File:** [nginx.conf](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/docker/nginx/nginx.conf)

- The server only listens on HTTP/1.1. HTTP/2 would multiplex requests, reducing latency for concurrent API calls from the frontend.
- **Estimated Impact:** 🟡 LOW-MEDIUM.

---

## Section 7 — Logging & Debug Artifacts

### BN-30 · Extensive DEBUG logging in production code paths
**File:** Multiple service files (PurchaseService.kt especially)

```kotlin
Logger.debug("🔍 [Service] Updating purchase ID: $id")
Logger.debug("🔍 [Service] Purchase data received: $purchase")  // logs entire entity
Logger.debug("🔍 [Service] Found existing purchase: $existingPurchase")  // logs entire entity
// ... dozens more in updatePurchasePartial
```
- **Root Cause:** Development debug logs were left in production code. The `com.automan: DEBUG` log level in `application.yml` means all these fire in Docker/prod.
- **Impact:** String interpolation for log messages (`"$purchase"` calls `toString()` on the full entity even if the log level would suppress it, unless `Logger` is SLF4J with lazy evaluation). This is CPU overhead per request.
- **Estimated Impact:** 🟡 MEDIUM — reduces throughput.
- **Fix:** Set `com.automan: INFO` in Docker/prod. Use SLF4J lazy evaluation (`{}` placeholders) or structured logging.

---

## Priority Summary

| ID | Bottleneck | Impact | Effort | ROI |
|---|---|---|---|---|
| BN-15 | Rixo history 150+ queries per page load | 🔴 Critical | Medium | ⭐⭐⭐⭐⭐ |
| BN-03 | N+1 in batch booking/invoice mark loops | 🔴 High | Low | ⭐⭐⭐⭐⭐ |
| BN-12 | Workflow recompute fires N×(SELECT+UPDATE) | 🔴 High | Low | ⭐⭐⭐⭐⭐ |
| BN-02 | `findAll()` without pagination | 🔴 High | Medium | ⭐⭐⭐⭐ |
| BN-04 | Invoice history N+1 | 🟠 High | Medium | ⭐⭐⭐⭐ |
| BN-16 | In-memory sort of entire purchases table | 🔴 High | Low | ⭐⭐⭐⭐ |
| BN-17 | CSV import N+1 + no batch insert | 🔴 High | Medium | ⭐⭐⭐⭐ |
| BN-18 | No caching for reference data | 🔴 High | Low | ⭐⭐⭐⭐ |
| BN-20 | TRACE SQL logging in Docker/prod | 🟠 Medium-High | Low | ⭐⭐⭐⭐ |
| BN-23 | `saveAll()` not used — batch config wasted | 🟠 Medium | Low | ⭐⭐⭐⭐ |
| BN-07 | Missing composite DB indexes | 🟠 Medium-High | Low | ⭐⭐⭐⭐ |
| BN-01 | Full-table scan on LIKE searches | 🔴 High | High | ⭐⭐⭐ |
| BN-05 | Invoice list N+1 | 🟠 Medium-High | Medium | ⭐⭐⭐ |
| BN-06 | Shipping list N+1 invoice check | 🟠 Medium-High | Low | ⭐⭐⭐ |
| BN-11 | `ObjectMapper` in hot loop | 🟡 Medium | Low | ⭐⭐⭐ |
| BN-13 | 3 extra SELECTs per purchase update | 🟠 Medium | Low | ⭐⭐⭐ |
| BN-08 | Non-sargable rixo_confirmed predicate | 🟠 Medium | Low | ⭐⭐⭐ |
| BN-10 | Missing `invoice_number` index on events | 🟠 Medium | Low | ⭐⭐⭐ |
| BN-26 | Per-purchase lookup in invoice confirm | 🟡 Medium | Low | ⭐⭐⭐ |
| BN-22 | MySQL no InnoDB tuning in Docker | 🟡 Medium | Low | ⭐⭐ |
| BN-27 | No Nginx gzip | 🟡 Medium | Low | ⭐⭐⭐ |
| BN-28 | Nginx cache header logic inverted | 🟡 Medium | Low | ⭐⭐ |
| BN-30 | Excessive debug logging in prod | 🟡 Medium | Low | ⭐⭐⭐ |
| BN-14 | Full balance recalculation on each event | 🟡 Medium | Medium | ⭐⭐ |
| BN-21 | HikariCP pool undersized | 🟡 Medium | Low | ⭐⭐ |
| BN-19 | No HTTP caching headers | 🟡 Medium | Low | ⭐⭐ |
| BN-24 | Async thread pool undersized | 🟡 Low | Low | ⭐ |
| BN-09 | `clients` DDL missing PK/autoincrement | 🟠 Medium | Low | ⭐⭐ |
| BN-25 | API returns full entities not DTOs | 🟡 Low | High | ⭐ |
| BN-29 | No HTTP/2 | 🟡 Low | Medium | ⭐ |

---

## Risk Assessment

| Optimisation Category | Risk Level | Notes |
|---|---|---|
| Adding DB indexes | 🟢 Low | Read-only schema change; rollback = DROP INDEX |
| Replacing loop saves with `saveAll()` | 🟢 Low | Same semantics, better batching |
| Disabling SQL TRACE logging | 🟢 Low | Config change only |
| Adding Spring Cache (Caffeine) | 🟡 Medium | Need cache invalidation strategy |
| Bulk UPDATE queries replacing N+1 loops | 🟡 Medium | Test coverage needed |
| In-memory sort → DB sort via Pageable | 🟡 Medium | API contract may change if callers rely on exact ordering |
| FULLTEXT indexes for search | 🟠 Medium-High | Requires MySQL FULLTEXT setup; search semantics change slightly |
| Removing triple re-fetch in updatePurchase | 🟡 Medium | Confirm JPA cache behaviour in tests |

---

*This audit was generated by Antigravity after static analysis of the full codebase. Benchmarks should be captured before and after each fix for quantitative validation.*
