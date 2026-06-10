# PERFORMANCE_PLAN.md
## Automan — Phased Performance Implementation Plan
> **References:** PERFORMANCE_AUDIT.md findings BN-01 through BN-30
> **Approach:** High-ROI first, zero functionality changes, each phase independently deployable

---

## Phase 1 — Quick Wins (Zero/Low Risk, High ROI)
*Estimated effort: 1–2 days. No API changes. Deployable independently.*

### P1-A · Fix TRACE SQL logging in Docker/prod (BN-20, BN-30)
**Files:** [application-docker.yml](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/resources/application-docker.yml), [application.yml](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/resources/application.yml)

**Changes:**
```yaml
# application.yml – change:
jpa:
  show-sql: false   # was: true

logging:
  level:
    com.automan: INFO            # was: DEBUG
    org.hibernate.SQL: WARN      # was: DEBUG
    org.hibernate.type.descriptor.sql.BasicBinder: WARN  # was: TRACE

# application-docker.yml – remove/change:
logging:
  level:
    org.hibernate.SQL: WARN      # was: DEBUG
    # REMOVE: org.hibernate.type.descriptor.sql.BasicBinder: TRACE
```

**Expected gains:**
- Response time: 10–30% faster (eliminates synchronous log I/O per query)
- CPU: 5–15% reduction on high-traffic endpoints
- Log volume: 90% reduction (eliminates query + param dumps)

**Risk:** 🟢 Zero — config only.

---

### P1-B · Inject ObjectMapper as a Spring bean (BN-11)
**File:** [PurchaseService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/PurchaseService.kt)

**Change:**
```kotlin
// Before (inside updatePurchasePartial - ~line 423):
else -> com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(carPicturesData)

// After: inject via constructor
@Service
class PurchaseService(
    ...
    private val objectMapper: com.fasterxml.jackson.databind.ObjectMapper,  // Spring auto-configures this
) {
    // ...
    // In updatePurchasePartial:
    else -> objectMapper.writeValueAsString(carPicturesData)
}
```

**Expected gains:**
- Eliminates heavy object allocation per request with car pictures
- GC pressure reduced

**Risk:** 🟢 Zero.

---

### P1-C · Replace loop `save()` calls with `saveAll()` to activate JDBC batching (BN-23)
**File:** [PurchaseService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/PurchaseService.kt)

Applies to: `markPurchasesAsBookingRequested`, `markPurchasesAsInvoiceConfirmed`, `markPurchasesAsRixoRequestedTrue`, `linkPurchasesToClient`

**Pattern:**
```kotlin
// Before:
for (id in purchaseIds) {
    val p = purchaseRepository.findById(id).orElse(null) ?: continue
    purchaseRepository.save(p.copy(bookingRequested = true, updatedAt = LocalDateTime.now()))
}

// After:
val purchases = purchaseRepository.findAllById(purchaseIds)
val updated = purchases.map { p -> p.copy(bookingRequested = true, updatedAt = LocalDateTime.now()) }
purchaseRepository.saveAll(updated)  // Uses JDBC batch_size=20
```

**Expected gains:**
- 50 purchases: from 100 round-trips → 3 round-trips (1 SELECT + batched UPDATEs)
- Latency: 80% reduction on batch operations

**Risk:** 🟢 Low — same semantics, more efficient.

---

### P1-D · Add missing database indexes (BN-07, BN-08, BN-10)

**SQL to add (via Flyway migration `V2__add_performance_indexes.sql`):**
```sql
-- Composite index for booking page car filtering
ALTER TABLE purchases 
  ADD INDEX idx_purchase_booking_filter (booking_requested, rixo_confirmed),
  ADD INDEX idx_purchase_country_pol (country, pol, booking_requested),
  ADD INDEX idx_purchase_workflow_status (workflow_status),
  ADD INDEX idx_purchase_vessel_shipdate (vessel, shippment_date);

-- Events table: invoice number lookups
ALTER TABLE events
  ADD INDEX idx_event_invoice_number (invoice_number),
  ADD INDEX idx_event_client_invoice (client_id, invoice_number),
  ADD INDEX idx_event_client_date_created (client_id, event_date, created_at);

-- Invoice history lines: chassis lookup
ALTER TABLE invoice_history_line
  ADD INDEX idx_invoice_line_chassis (chassis(100));
```

**Expected gains:**
- Booking page dropdown queries: 5–20× faster
- Invoice ledger queries: 10× faster
- Overall: noticeable improvement on Booking and Invoice pages

**Risk:** 🟢 Low — read-only schema change. Rollback = DROP INDEX.

---

### P1-E · Fix Nginx gzip and cache headers (BN-27, BN-28)
**File:** [nginx.conf](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/docker/nginx/nginx.conf)

**Changes:**
```nginx
server {
    # Add gzip at top of server block:
    gzip on;
    gzip_vary on;
    gzip_min_length 1024;
    gzip_types text/plain text/css application/javascript application/json application/xml;
    gzip_comp_level 6;

    # Fix versioned asset caching (invert current logic):
    location ~* \.(js|css)$ {
        # Versioned files (with ?v= or content hash in filename): cache forever
        location ~* \.[a-f0-9]{8,}\.(js|css)$ {
            expires 1y;
            add_header Cache-Control "public, immutable";
        }
        # Unversioned: revalidate
        expires 1h;
        add_header Cache-Control "public, must-revalidate";
        try_files $uri =404;
    }
}
```

**Expected gains:**
- JSON API response size: 60–80% reduction (gzip)
- Static asset re-downloads: eliminated for versioned files
- Bandwidth: significant reduction

**Risk:** 🟢 Low.

---

### P1-F · Remove redundant re-fetches in `updatePurchasePartial` (BN-13)
**File:** [PurchaseService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/PurchaseService.kt#L544-L560)

```kotlin
// Before (lines 544–560):
val savedPurchase = purchaseRepository.saveAndFlush(purchaseToSave)
val freshPurchase = purchaseRepository.findById(id).orElse(null)  // REMOVE
val purchaseToReturn = freshPurchase ?: savedPurchase

// ...

purchaseWorkflowService.recomputeByPurchaseId(id)
return purchaseRepository.findById(id).orElse(purchaseToReturn)  // REMOVE, return savedPurchase

// After:
val savedPurchase = purchaseRepository.save(purchaseToSave)
purchaseWorkflowService.recomputeByPurchaseId(id)
return purchaseRepository.findById(id).orElse(savedPurchase)  // Keep only one re-fetch (for workflow update)
```

**Expected gains:**
- 2 fewer DB queries per PATCH request
- Latency per update: 20–30% improvement

**Risk:** 🟡 Low-Medium — test JPA cache behavior after remove.

---

## Phase 2 — Structural Improvements (Medium Risk, High ROI)
*Estimated effort: 3–5 days. Requires targeted testing.*

### P2-A · Bulk UPDATE queries to eliminate N+1 in batch operations (BN-03, BN-12)
**Files:** [PurchaseService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/PurchaseService.kt), [PurchaseRepository.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/repository/PurchaseRepository.kt), [PurchaseWorkflowService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/PurchaseWorkflowService.kt)

**Add to PurchaseRepository:**
```kotlin
@Modifying
@Transactional
@Query("UPDATE Purchase p SET p.bookingRequested = true, p.updatedAt = :now WHERE p.id IN :ids")
fun bulkSetBookingRequested(@Param("ids") ids: List<Long>, @Param("now") now: LocalDateTime): Int

@Modifying
@Transactional
@Query("UPDATE Purchase p SET p.invoiceConfirmed = true, p.updatedAt = :now WHERE p.id IN :ids")
fun bulkSetInvoiceConfirmed(@Param("ids") ids: List<Long>, @Param("now") now: LocalDateTime): Int

@Modifying
@Transactional
@Query("UPDATE Purchase p SET p.rixoRequested = 'TRUE', p.updatedAt = :now WHERE p.id IN :ids")
fun bulkSetRixoRequested(@Param("ids") ids: List<Long>, @Param("now") now: LocalDateTime): Int

@Modifying
@Transactional
@Query("UPDATE Purchase p SET p.bookingRequested = false, p.updatedAt = :now WHERE p.chassis IN :chassisValues")
fun bulkClearBookingRequestedByChassis(@Param("chassisValues") chassisValues: List<String>, @Param("now") now: LocalDateTime): Int
```

**Refactor PurchaseWorkflowService:**
```kotlin
fun recomputeByPurchaseIds(ids: Iterable<Long>) {
    val idSet = ids.toSet()
    if (idSet.isEmpty()) return
    val purchases = purchaseRepository.findAllById(idSet)
    val toUpdate = mutableListOf<Purchase>()
    for (p in purchases) {
        val next = computeStatus(p)
        if (p.workflowStatus != next) {
            toUpdate.add(p.copy(workflowStatus = next, workflowStatusUpdatedAt = LocalDateTime.now(), updatedAt = LocalDateTime.now()))
        }
    }
    if (toUpdate.isNotEmpty()) purchaseRepository.saveAll(toUpdate)
}
```

**Expected gains:**
- Batch of 50: from 150+ queries → 3–5 queries
- Booking workflow latency: 90%+ reduction

**Risk:** 🟡 Medium — add integration tests for bulk UPDATE edge cases.

---

### P2-B · Apply Spring Cache to all reference data (BN-18)
**Files:** [MasterMenuService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/MasterMenuService.kt), [CarBrandMappingService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/CarBrandMappingService.kt), [PurchaseService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/PurchaseService.kt), [build.gradle.kts (backend)](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/build.gradle.kts)

**Add Caffeine dependency:**
```kotlin
// backend/build.gradle.kts
implementation("com.github.ben-manes.caffeine:caffeine:3.1.8")
implementation("org.springframework.boot:spring-boot-starter-cache")
```

**Configure cache:**
```kotlin
// New file: CacheConfig.kt
@Configuration
@EnableCaching
class CacheConfig {
    @Bean
    fun cacheManager(): CacheManager {
        val spec = CaffeineSpec.parse("maximumSize=500,expireAfterWrite=10m")
        return CaffeineCacheManager().apply { setCaffeineSpec(spec) }
    }
}
```

**Annotate methods:**
```kotlin
// MasterMenuService.kt
@Cacheable("masterMenu")
fun getAllMenuItems(): List<MasterMenu> { ... }

@CacheEvict("masterMenu", allEntries = true)
fun createOrUpdateMenuItem(...) { ... }

// PurchaseService.kt
@Cacheable("distinctCountries")
fun getDistinctCountriesForBooking(): List<String> { ... }

@Cacheable("distinctStockLocations")
fun getDistinctStockLocations(): List<String> { ... }
```

**Expected gains:**
- Reference data endpoints: from 20–100ms (DB) → <1ms (cache)
- Database load: 60–70% reduction for read-heavy pages
- All dropdown loads served from memory

**Risk:** 🟡 Medium — invalidate cache on write operations; test cache eviction.

---

### P2-C · Eliminate N+1 in `RixoHistoryService.listAllRows()` (BN-04, BN-15)
**File:** [RixoHistoryService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/RixoHistoryService.kt)

**Strategy:** Pre-fetch all purchases for all chassis tokens in one query, then resolve in-memory.

```kotlin
fun listAllRows(): List<RixoHistoryRowDto> {
    val sort = Sort.by(Sort.Direction.DESC, "id")
    val allRows = rixoHistoryRepository.findAll(sort)

    // Collect ALL chassis tokens from all rows
    val allTokens = allRows.flatMap { parseChassisTokens(it.chassis) }.toSet()

    // Single bulk fetch of all relevant purchases
    val purchasesByToken: Map<String, List<Purchase>> = if (allTokens.isEmpty()) emptyMap() else {
        val allPurchases = purchaseRepository.findByChassisTokenIn(allTokens)  // new bulk query
        allPurchases.groupBy { it.chassis.trim().uppercase(Locale.ROOT) }
    }

    return allRows.map { e ->
        RixoHistoryRowDto(
            id = e.id ?: 0L,
            // ... compute rixoConfirmed, hasBookingRequested from purchasesByToken (no more DB calls)
        )
    }
}
```

**Add to PurchaseRepository:**
```kotlin
@Query("SELECT p FROM Purchase p WHERE UPPER(TRIM(COALESCE(p.chassis,''))) IN :tokens")
fun findByChassisTokenIn(@Param("tokens") tokens: Set<String>): List<Purchase>
```

**Expected gains:**
- Rixo History page: from 150+ queries → 2 queries (1 rixo_history + 1 purchases)
- Page load: from 5–15 seconds → under 500ms

**Risk:** 🟡 Medium — ensure logic correctness in tests.

---

### P2-D · Eliminate N+1 in `InvoiceHistoryService.listAllRows()` (BN-05)
**File:** [InvoiceHistoryService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/InvoiceHistoryService.kt)

**Strategy:** Fetch all lines in a single query grouped by header ID.

```kotlin
fun listAllRows(): List<InvoiceHistoryRowDto> {
    val sort = Sort.by(Sort.Direction.DESC, "createdAt")
    val headers = invoiceHistoryRepository.findAll(sort)
    val headerIds = headers.mapNotNull { it.id }

    // One query to get ALL lines for ALL headers
    val allLines: Map<Long, List<InvoiceHistoryLine>> = if (headerIds.isEmpty()) emptyMap() else {
        invoiceHistoryLineRepository.findByInvoiceHistoryIdIn(headerIds)
            .groupBy { it.invoiceHistoryId }
    }
    return headers.map { h ->
        val lines = allLines[h.id!!] ?: emptyList()
        // ... build DTO from lines (no more DB calls in the loop)
    }
}
```

**Add to InvoiceHistoryLineRepository:**
```kotlin
fun findByInvoiceHistoryIdIn(ids: List<Long>): List<InvoiceHistoryLine>
```

**Expected gains:**
- Invoice History page: from 51+ queries → 2 queries
- Page load: 80%+ improvement

**Risk:** 🟢 Low.

---

### P2-E · Eliminate N+1 in `ShippingHistoryService.listAllRows()` (BN-06)
**File:** [ShippingHistoryService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/ShippingHistoryService.kt)

```kotlin
fun listAllRows(): List<ShippingHistoryRowDto> {
    val sort = Sort.by(Sort.Direction.DESC, "id")
    val rows = shippingHistoryRepository.findAll(sort)
    val allChassis = rows.map { it.chassis }.toSet()

    // One query to check all chassis at once
    val invoicedChassis: Set<String> = if (allChassis.isEmpty()) emptySet() else {
        invoiceHistoryLineRepository.findChassisWhereExists(allChassis)  // new query
    }
    return rows.map { e ->
        ShippingHistoryRowDto(
            ...
            invoiceCreated = e.chassis in invoicedChassis,  // in-memory lookup
        )
    }
}
```

**Add to InvoiceHistoryLineRepository:**
```kotlin
@Query("SELECT DISTINCT l.chassis FROM InvoiceHistoryLine l WHERE l.chassis IN :chassisValues")
fun findChassisWhereExists(@Param("chassisValues") chassisValues: Set<String>): Set<String>
```

**Expected gains:**
- Shipping History page: from N+1 → 2 queries
- Latency: 70%+ improvement

**Risk:** 🟢 Low.

---

### P2-F · Optimize CSV purchase import (BN-17)
**File:** [PurchaseService.kt](file:///Users/sumaiyabinterafiq/Development/Automan-Audit-Test/backend/src/main/kotlin/com/automan/backend/service/PurchaseService.kt#L942-L1008)

**Strategy:**
1. Pre-load all existing chassis values into a `Set<String>`.
2. Pre-load all client name → id mappings into a `Map<String, Long>`.
3. Use `saveAll()` instead of individual `save()` calls.
4. Defer workflow recompute to after `saveAll()`.

```kotlin
fun importPurchases(file: MultipartFile): ImportResponse {
    // ... parsing logic unchanged ...

    // Pre-fetch all existing chassis in one query
    val existingChassis: Map<String, Purchase> = purchaseRepository.findAllByChassisIn(
        purchases.map { it.chassis }.toSet()
    ).associateBy { it.chassis }

    // Pre-fetch all clients for name resolution
    val clientsByName: Map<String, Long> = clientRepository.findAll()
        .filter { it.clientName != null }
        .associate { it.clientName.lowercase() to it.id!! }

    val toSave = purchases.map { purchase ->
        val existing = existingChassis[purchase.chassis]
        val clientId = purchase.clientId ?: clientsByName[purchase.clientName?.lowercase()]
        if (existing != null) {
            existing.copy(/* upsert fields */)
        } else {
            purchase.copy(clientId = clientId)
        }
    }

    val saved = purchaseRepository.saveAll(toSave)  // Batch insert
    purchaseWorkflowService.recomputeByPurchaseIds(saved.mapNotNull { it.id })
    // ...
}
```

**Expected gains:**
- 500-row import: from 3,000+ queries → ~30 queries
- Import time: from minutes → seconds

**Risk:** 🟡 Medium — add test for upsert correctness.

---

### P2-G · Fix `EventService.resolveClientIdFromName` per-purchase-ID fetch pattern (BN-26)
**File:** Multiple — `InvoiceHistoryService.resolveClientIdForCreditCheck` and similar

```kotlin
// Before:
val fromPurchases = request.purchaseIds.mapNotNull { purchaseService.getPurchaseById(it)?.clientId }

// After:
val fromPurchases = purchaseRepository.findAllById(request.purchaseIds)
    .mapNotNull { it.clientId }
```

**Risk:** 🟢 Low.

---

## Phase 3 — Architectural Improvements (Higher Effort)
*Estimated effort: 1–2 weeks. More invasive changes.*

### P3-A · FULLTEXT search for purchases (BN-01)

Replace the wildcard `LIKE` queries on `purchases` with MySQL FULLTEXT index:

```sql
ALTER TABLE purchases ADD FULLTEXT INDEX ft_purchase_search (chassis, car_name, brand, client_name, auction_house, notes);
```

```kotlin
// PurchaseRepository.kt – add:
@Query(value = "SELECT * FROM purchases WHERE MATCH(chassis, car_name, brand, client_name, auction_house) AGAINST (:q IN BOOLEAN MODE)", nativeQuery = true)
fun fullTextSearch(@Param("q") q: String, pageable: Pageable): Page<Purchase>
```

**Expected gains:**
- Search latency: from 2–10 seconds → 50–200ms
- Database CPU: 90%+ reduction on search queries

**Risk:** 🟠 Medium-High — MySQL FULLTEXT has different tokenisation; near-match behaviour changes slightly.

---

### P3-B · Paginate all list endpoints (BN-02, BN-16)

Replace `findAll()` with paginated queries using `Pageable` on all remaining endpoints that load unbounded data.

**Target endpoints:**
- `GET /purchases` (already has paginated version — remove the non-paginated one)
- `GET /events` (EventService.getAllEvents)
- `GET /clients` (ClientService.getAllClients — add pagination)
- `GET /rixo-history` (add pagination if list grows)

**Risk:** 🟡 Medium — frontend must be updated to handle paginated responses.

---

### P3-C · Incremental balance recalculation (BN-14)

Instead of recalculating all events for a client on every change:

```kotlin
fun recalculateFromEvent(clientId: Long, fromEventId: Long) {
    val allEvents = eventRepository.findByClientIdAndIdGreaterThanEqualOrderByEventDateAscCreatedAtAsc(clientId, fromEventId)
    val priorBalance = eventRepository.findById(fromEventId - 1).orElse(null)?.runningBalance ?: 0.0
    // ...
}
```

**Risk:** 🟠 Medium — edge cases around deleted events.

---

### P3-D · Add HTTP/2 to Nginx (BN-29)

```nginx
listen 443 ssl http2;
```
Requires TLS certificate setup (Let's Encrypt recommended).

---

## Verification Plan

### Automated Tests
- Add integration tests for all `@Modifying` bulk UPDATE queries
- Verify `saveAll()` batch behavior with `@DataJpaTest`
- Cache eviction tests: verify data is refreshed after write operations
- Regression test for `importPurchases` with 100-row CSV

### Metrics to Capture (Before & After)
1. **Rixo History page load time** (target: < 500ms from > 5s)
2. **`markPurchasesAsBookingRequested` with 50 items** (target: < 500ms from > 3s)
3. **CSV import 200 rows** (target: < 10s from > 60s)
4. **DB query count per request** (use Hibernate Statistics or P6Spy)
5. **Heap usage under simulated load** (JVM VisualVM or Micrometer metrics via `/actuator/metrics`)

### Manual Verification
- Confirm dropdown data still loads correctly after caching enabled
- Test cache invalidation: update master menu → verify next load reflects change
- Verify FULLTEXT search returns same results as LIKE (acceptance tests)

---

## Open Questions

> [!IMPORTANT]
> **Q1: Cache Technology Choice** — Should we use Caffeine (local in-memory, no infra) or Redis (distributed, needed if multiple backend instances)?
> The current Docker setup runs 1 backend container, so Caffeine is sufficient and has zero additional infrastructure cost. If horizontal scaling is planned, Redis should be chosen instead.

> [!IMPORTANT]
> **Q2: Search Semantics** — The `searchPurchases` endpoint currently does `LIKE '%term%'` which matches anywhere in the string. FULLTEXT search uses word-boundary tokenisation, which may not match partial chassis numbers (e.g. searching "ABC" won't match "KABC123"). Should partial-match behaviour be preserved via a prefix-indexed chassis column, or is word-boundary FULLTEXT acceptable?

> [!NOTE]
> **Q3: Pagination Breaking Change** — The `GET /purchases` endpoint that returns `List<Purchase>` (used by `sortPurchases`) currently has no pagination. Adding it is correct but requires the frontend to handle paginated responses. Is a migration window acceptable?

> [!NOTE]
> **Q4: Phase Priority** — Do you want to proceed with all phases in order, or focus only on Phase 1 (quick wins) now and Phase 2 later?
