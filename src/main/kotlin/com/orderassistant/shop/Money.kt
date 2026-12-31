package com.orderassistant.shop

import java.math.BigDecimal

/** Formats minor units for customers: 35000 -> "GHS 350", 9050 -> "GHS 90.50". */
object Money {
    fun format(minor: Long, currency: String = "GHS"): String {
        val major = BigDecimal.valueOf(minor, 2).stripTrailingZeros()
        val text = if (major.scale() <= 0) major.toPlainString() else BigDecimal.valueOf(minor, 2).toPlainString()
        return "$currency $text"
    }
}
