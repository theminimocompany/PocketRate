package com.reganye.pocketrate.domain.usecase

import com.reganye.pocketrate.domain.model.Companion
import com.reganye.pocketrate.domain.model.Expense
import com.reganye.pocketrate.domain.model.ExpenseSplit
import com.reganye.pocketrate.domain.model.SettlementResult
import com.reganye.pocketrate.util.AmountFormatter
import kotlin.math.pow

object SettlementCalculator {

    data class CompanionSummary(
        val companionId: String,
        val name: String,
        val paid: Double,
        val owed: Double,
        val net: Double
    )

    /**
     * Calculates who owes whom.
     *
     * If [settlementCurrency] is provided and differs from an expense's home
     * currency, the expense's stored [Expense.settlementAmount] is used. An
     * expense without one is excluded from the totals (and the result flagged
     * as estimated) instead of falling back to home-currency values, which
     * would mix two currencies in the same ledger.
     */
    fun calculate(
        companions: List<Companion>,
        expenses: List<Expense>,
        splits: Map<String, List<ExpenseSplit>>,
        settlementCurrency: String = ""
    ): List<SettlementResult> {
        if (companions.isEmpty()) return emptyList()

        // Only IDs belonging to this trip's companions take part in the
        // ledger. A stale payerId (e.g. from a deleted companion) must not
        // create a phantom balance entry that surfaces as an anonymous
        // debtor or creditor in the settlement results.
        val knownCompanionIds = companions.mapTo(mutableSetOf()) { it.id }
        val netBalances = companions.associate { it.id to 0.0 }.toMutableMap()
        var hasEstimatedSettlement = false

        expenses.forEach { expense ->
            // An expense with no payer would credit nobody but debit everyone,
            // inventing debt — skip it entirely.
            if (expense.payerId.isBlank() || expense.payerId !in knownCompanionIds) return@forEach

            val useSettlement = usesSettlementCurrency(expense, settlementCurrency)
            val paidAmount = if (useSettlement) {
                val base = expense.settlementAmountWithBuffer()
                if (base == null) {
                    hasEstimatedSettlement = true
                    return@forEach
                }
                base
            } else {
                expense.convertedAmount
            }
            hasEstimatedSettlement = hasEstimatedSettlement || expense.isEstimated

            netBalances[expense.payerId] = (netBalances[expense.payerId] ?: 0.0) + paidAmount

            val expenseSplits = splits[expense.id].orEmpty()
            if (expenseSplits.isEmpty()) {
                val share = paidAmount / companions.size
                companions.forEach {
                    netBalances[it.id] = (netBalances[it.id] ?: 0.0) - share
                }
            } else {
                expenseSplits.forEach { split ->
                    // Negative shares are corrupt data, and splits pointing at
                    // deleted/unknown companions would create phantom balances
                    // — skip both rather than let them pollute the ledger.
                    if (split.share < 0.0 || split.companionId !in knownCompanionIds) return@forEach
                    val share = if (useSettlement) {
                        expense.shareInSettlementCurrency(split.share)
                    } else {
                        split.share * expense.rateUsed
                    }
                    netBalances[split.companionId] = (netBalances[split.companionId] ?: 0.0) - share
                }
            }
        }

        return settle(netBalances, companions, settlementCurrency, hasEstimatedSettlement)
    }

    /**
     * Returns per-companion paid/owed/net totals using the same rules as [calculate].
     */
    fun calculateSummary(
        companions: List<Companion>,
        expenses: List<Expense>,
        splits: Map<String, List<ExpenseSplit>>,
        settlementCurrency: String = ""
    ): List<CompanionSummary> {
        if (companions.isEmpty()) return emptyList()

        // Same known-ID filter as calculate(): phantom companions never appear.
        val knownCompanionIds = companions.mapTo(mutableSetOf()) { it.id }
        val paid = companions.associate { it.id to 0.0 }.toMutableMap()
        val owed = companions.associate { it.id to 0.0 }.toMutableMap()

        expenses.forEach { expense ->
            // Same guard as calculate(): no payer -> no ledger entry at all.
            if (expense.payerId.isBlank() || expense.payerId !in knownCompanionIds) return@forEach

            val useSettlement = usesSettlementCurrency(expense, settlementCurrency)
            val paidAmount = if (useSettlement) {
                // Same policy as calculate(): skip expenses with no
                // settlement-currency amount rather than mixing units.
                expense.settlementAmountWithBuffer() ?: return@forEach
            } else {
                expense.convertedAmount
            }

            paid[expense.payerId] = (paid[expense.payerId] ?: 0.0) + paidAmount

            val expenseSplits = splits[expense.id].orEmpty()
            if (expenseSplits.isEmpty()) {
                val share = paidAmount / companions.size
                companions.forEach {
                    owed[it.id] = (owed[it.id] ?: 0.0) + share
                }
            } else {
                expenseSplits.forEach { split ->
                    // Same filter as calculate(): negative shares and unknown
                    // companions are skipped.
                    if (split.share < 0.0 || split.companionId !in knownCompanionIds) return@forEach
                    val share = if (useSettlement) {
                        expense.shareInSettlementCurrency(split.share)
                    } else {
                        split.share * expense.rateUsed
                    }
                    owed[split.companionId] = (owed[split.companionId] ?: 0.0) + share
                }
            }
        }

        return companions.map {
            val p = paid[it.id] ?: 0.0
            val o = owed[it.id] ?: 0.0
            CompanionSummary(it.id, it.name, p, o, p - o)
        }
    }

    private fun usesSettlementCurrency(expense: Expense, settlementCurrency: String): Boolean =
        settlementCurrency.isNotBlank() &&
            !settlementCurrency.equals(expense.homeCurrency, ignoreCase = true)

    private fun Expense.settlementAmountWithBuffer(): Double? {
        val base = settlementAmount ?: return null
        return base * (1 + settlementBufferPercent)
    }

    private fun Expense.shareInSettlementCurrency(shareInExpenseCurrency: Double): Double {
        val baseSettlement = settlementAmount ?: return shareInExpenseCurrency * rateUsed
        val bufferMultiplier = 1 + settlementBufferPercent
        return if (amount == 0.0) {
            0.0
        } else {
            (shareInExpenseCurrency / amount) * baseSettlement * bufferMultiplier
        }
    }

    private fun settle(
        netBalances: MutableMap<String, Double>,
        companions: List<Companion>,
        currency: String,
        isEstimated: Boolean
    ): List<SettlementResult> {
        val results = mutableListOf<SettlementResult>()
        val names = companions.associate { it.id to it.name }
        // Round each payment to the currency's minor units so nobody is asked
        // to pay fractional cents. Balances that never exceed one minor unit
        // (0.01 for USD, 0.001 for KWD, 1 for JPY) can never produce a
        // payable payment, so they are treated as settled instead of looping
        // forever. Blank/unknown currencies default to 2 fraction digits.
        val fractionDigits = AmountFormatter.fractionDigits(currency)
        val dustThreshold = 10.0.pow(-fractionDigits)

        while (true) {
            val debtor = netBalances.filter { it.value < -dustThreshold }.minByOrNull { it.value }
            val creditor = netBalances.filter { it.value > dustThreshold }.maxByOrNull { it.value }
            if (debtor == null || creditor == null) break

            val amount = java.math.BigDecimal.valueOf(minOf(-debtor.value, creditor.value))
                .setScale(fractionDigits, java.math.RoundingMode.HALF_UP)
                .toDouble()
            // For 0-digit currencies a sub-unit residual rounds to zero; stop
            // instead of emitting empty payments forever.
            if (amount <= 0.0) break
            results.add(
                SettlementResult(
                    fromId = debtor.key,
                    fromName = names[debtor.key] ?: debtor.key,
                    toId = creditor.key,
                    toName = names[creditor.key] ?: creditor.key,
                    amount = amount,
                    currency = currency,
                    isEstimated = isEstimated
                )
            )

            netBalances[debtor.key] = netBalances[debtor.key]!! + amount
            netBalances[creditor.key] = netBalances[creditor.key]!! - amount
        }

        return results
    }
}
