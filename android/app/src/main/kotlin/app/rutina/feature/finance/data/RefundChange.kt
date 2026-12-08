package app.rutina.feature.finance.data

import org.json.JSONObject
import java.time.LocalDate
import java.util.UUID

internal data class RefundDraft(
    val amount: Long,
    val date: LocalDate,
)

internal data class RefundChange(
    val purchaseId: Long,
    val refundId: Long?,
    val generation: UUID,
    val version: Long,
    val draft: RefundDraft?,
) {
    fun path(): String {
        val base = "/finance/purchases/$purchaseId/refunds"
        return when {
            refundId == null -> base
            draft == null -> "$base/$refundId/delete"
            else -> "$base/$refundId/edit"
        }
    }

    fun body(id: UUID): JSONObject =
        JSONObject()
            .put("submission_id", id.toString())
            .put("generation", generation.toString())
            .put("version", version)
            .apply {
                draft?.let {
                    put("amount_kopecks", it.amount)
                    put("received_on", it.date.toString())
                }
            }
}
