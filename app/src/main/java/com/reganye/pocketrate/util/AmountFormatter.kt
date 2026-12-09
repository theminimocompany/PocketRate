package com.reganye.pocketrate.util

import java.util.Currency
import java.util.Locale
import kotlin.math.pow

/**
 * Currency-aware amount formatting and minor-unit scaling.
 *
 * Currencies do not all use two decimal places: KWD/BHD/OMR use 3 fraction
 * digits and JPY/KRW use 0. Every user-facing amount format and every
 * integer-unit split should go through here so the behaviour is driven by a
 * single source of truth ([java.util.Currency]) instead of hard-coded 2s.
 */
object AmountFormatter {

    /**
     * Fraction digits for [code] (2 for USD, 3 for KWD, 0 for JPY).
     * Blank or unknown codes fall back to 2.
     */
    fun fractionDigits(code: String?): Int =
        code?.takeIf { it.isNotBlank() }
            ?.let { runCatching { Currency.getInstance(it).defaultFractionDigits }.getOrNull() }
            ?: 2

    /**
     * Multiplier that turns a major-unit amount into an integer count of
     * minor units (100.0 for USD, 1000.0 for KWD, 1.0 for JPY).
     */
    fun scale(code: String?): Double = 10.0.pow(fractionDigits(code))

    /** Formats [value] in the US locale using [code]'s real fraction digits. */
    fun format(value: Double, code: String?): String =
        "%.${fractionDigits(code)}f".format(Locale.US, value)
}