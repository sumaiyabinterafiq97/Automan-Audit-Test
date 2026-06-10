# Performance Refactor — Task Tracker

## Phase 1 — Quick Wins
- `[x]` **P1-A** Fix TRACE SQL logging in Docker/prod (`application.yml`, `application-docker.yml`)
- `[x]` **P1-B** Inject `ObjectMapper` as Spring bean in `PurchaseService`
- `[x]` **P1-C** Replace loop `save()` → `saveAll()` in batch methods
- `[x]` **P1-D** Add missing DB indexes (Flyway migration)
- `[x]` **P1-E** Fix Nginx gzip + cache headers
- `[x]` **P1-F** Remove redundant re-fetches in `updatePurchasePartial`

## Phase 2 — Structural Improvements
- `[x]` **P2-A** Bulk UPDATE queries (`@Modifying` / `saveAll`) + `recomputeByPurchaseIds` batch fix
- `[x]` **P2-B** Spring Cache (Caffeine) for reference data
- `[x]` **P2-C** Eliminate N+1 in `RixoHistoryService.listAllRows()`
- `[x]` **P2-D** Eliminate N+1 in `InvoiceHistoryService.listAllRows()`
- `[x]` **P2-E** Eliminate N+1 in `ShippingHistoryService.listAllRows()`
- `[x]` **P2-F** Optimize CSV purchase import (bulk pre-fetch + `saveAll`)
- `[x]` **P2-G** Fix per-purchase-ID fetch pattern in `InvoiceHistoryService`

## Phase 3 — Architectural (deferred)
- `[ ]` **P3-A** FULLTEXT search for purchases
- `[ ]` **P3-B** Paginate all list endpoints
- `[ ]` **P3-C** Incremental balance recalculation
- `[ ]` **P3-D** HTTP/2 on Nginx
