package com.automan.backend.service

import com.automan.backend.model.Purchase
import com.automan.backend.model.WorkflowStatus
import com.automan.backend.repository.PurchaseRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDateTime
import java.util.Locale

@Service
class PurchaseWorkflowService(
    private val purchaseRepository: PurchaseRepository,
) {
    companion object {
        fun isRixoFlagTrue(raw: String?): Boolean {
            val v = raw?.trim()?.uppercase(Locale.ROOT).orEmpty()
            return v == "TRUE" || v == "1"
        }
    }

    fun computeStatus(p: Purchase): WorkflowStatus {
        if (p.invoiceConfirmed == true) return WorkflowStatus.INVOICE_CONFIRMED
        if (p.bookingRequested) return WorkflowStatus.BOOKING_REQUESTED
        if (isRixoFlagTrue(p.rixoConfirmed)) return WorkflowStatus.RIXO_CONFIRMED
        if (isRixoFlagTrue(p.rixoRequested)) return WorkflowStatus.RIXO_REQUESTED
        return WorkflowStatus.PURCHASED
    }

    @Transactional
    fun recomputeByPurchaseId(id: Long) {
        val p = purchaseRepository.findById(id).orElse(null) ?: return
        applyIfChanged(p)
    }

    /**
     * Batch-computes workflow status for all [ids] in two queries:
     * 1. SELECT … WHERE id IN (:ids)
     * 2. Batch UPDATE for the subset whose status actually changed.
     * Previously this was N×(SELECT+UPDATE).
     */
    @Transactional
    fun recomputeByPurchaseIds(ids: Iterable<Long>) {
        val idSet = ids.toSet()
        if (idSet.isEmpty()) return
        val purchases = purchaseRepository.findAllById(idSet)
        val now = LocalDateTime.now()
        val toUpdate = purchases.mapNotNull { p ->
            val next = computeStatus(p)
            if (p.workflowStatus == next) null
            else p.copy(workflowStatus = next, workflowStatusUpdatedAt = now, updatedAt = now)
        }
        if (toUpdate.isNotEmpty()) {
            purchaseRepository.saveAll(toUpdate)
        }
    }


    private fun applyIfChanged(p: Purchase) {
        if (p.id == null) return
        val next = computeStatus(p)
        if (p.workflowStatus == next) return
        val now = LocalDateTime.now()
        purchaseRepository.save(
            p.copy(
                workflowStatus = next,
                workflowStatusUpdatedAt = now,
                updatedAt = now,
            ),
        )
    }
}
