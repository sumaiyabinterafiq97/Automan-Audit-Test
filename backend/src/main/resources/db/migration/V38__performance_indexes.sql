-- V38: Performance indexes (BN-07, BN-08, BN-10)
-- Adds composite indexes for the most common multi-column query predicates and
-- missing single-column indexes identified in the performance audit.

-- -------------------------------------------------------------------------
-- purchases: composite indexes for booking/invoice/rixo workflow filters
-- -------------------------------------------------------------------------

-- Booking page: filter by booking_requested + rixo_confirmed (used in findDistinctCountriesWithPendingBooking, etc.)
CREATE INDEX idx_purchase_booking_rixo
    ON purchases (booking_requested, rixo_confirmed);

-- Booking page: country + pol + booking_requested (used in findFilteredPurchasesByCountryAndPol)
CREATE INDEX idx_purchase_country_pol_booking
    ON purchases (country(64), pol(64), booking_requested);

-- Workflow status filtering (used in workflow-status search endpoints)
CREATE INDEX idx_purchase_workflow_status
    ON purchases (workflow_status);

-- Vessel + shipment date + booking (used in ship-by-vessel queries)
CREATE INDEX idx_purchase_vessel_shipdate
    ON purchases (vessel(64), shippment_date(32), booking_requested);

-- Invoice confirmed flag (used in invoice-slice filtering)
CREATE INDEX idx_purchase_invoice_confirmed
    ON purchases (invoice_confirmed);

-- -------------------------------------------------------------------------
-- events: invoice_number lookup (used in openInvoiceLedgerCharge, syncInvoiceLedger)
-- -------------------------------------------------------------------------

CREATE INDEX idx_event_invoice_number
    ON events (invoice_number(64));

-- Composite index for (client_id, invoice_number) — the most common combined predicate
CREATE INDEX idx_event_client_invoice
    ON events (client_id, invoice_number(64));

-- -------------------------------------------------------------------------
-- invoice_history_line: chassis lookup (used in existsByChassis, countByNormalizedChassis)
-- -------------------------------------------------------------------------

CREATE INDEX idx_invoice_line_chassis
    ON invoice_history_line (chassis(100));
