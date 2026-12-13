package org.paw.app.ui

import java.math.BigDecimal

internal fun fxText(value: Float, percent: Boolean = false): String {
    val number = BigDecimal(value.toString())
    return (if (percent) number.movePointRight(2) else number).stripTrailingZeros().toPlainString()
}

internal fun parseFx(text: String, min: Float, max: Float, integer: Boolean, percent: Boolean = false): Float? {
    val input = text.trim().replace(',', '.').replace('−', '-')
    if (input.length > 64 || !input.matches(Regex("""[+-]?(?:[0-9]+\.?[0-9]*|\.[0-9]+)"""))) return null
    val decimal = BigDecimal(input)
    if (integer && decimal.stripTrailingZeros().scale() > 0) return null
    val value = if (percent) decimal.movePointLeft(2) else decimal
    if (value < BigDecimal(min.toString()) || value > BigDecimal(max.toString())) return null
    return value.toFloat().takeIf { it.isFinite() && (it != 0f || value.signum() == 0) }
}
