package io.github.kaeferfreund.socketio.parser

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.util.Date
import kotlin.math.pow
import kotlin.random.Random

/** Numbers keep their value in both directions. */
class NumberPrecisionTest {
    @Test
    fun everyLongIsParsedExactly() {
        for (value in listOf(Long.MIN_VALUE, Long.MIN_VALUE + 1, -1_000_000_000_000_000_001, -1, 0, 1, 1_000_000_000_000_000_001, Long.MAX_VALUE)) {
            assertEquals(value, SocketIOJson.parse("$value").long)
            assertEquals("[$value]", SocketIOJson.stringify(SocketIOJson.parse("[$value]")))
        }
        // One beyond either end is a double, as before.
        assertEquals(-9.223372036854775808E18, SocketIOJson.parse("-9223372036854775809").double)
        assertEquals(9.223372036854775807E18, SocketIOJson.parse("9223372036854775808").double)
    }

    /** ECMAScript `Number::toString` straight from its definition: the fewest digits that read back, the closest of them, the even one of two. */
    private fun specification(value: Double): BigDecimal {
        val exact = BigDecimal(value)
        for (precision in 1..17) {
            val candidates = listOf(RoundingMode.FLOOR, RoundingMode.CEILING).map { exact.round(MathContext(precision, it)) }
            candidates
                .filter { it.toDouble() == value }
                .minWithOrNull(compareBy({ it.subtract(exact).abs() }, { it.unscaledValue().testBit(0) }))
                ?.let { return it }
        }
        error("unreachable")
    }

    @Test
    fun shortDecimalsAreWrittenLikeAnyOtherDouble() {
        val random = Random(18)
        val values = ArrayList<Double>()
        // Coordinates, prices and measurements, with every number of digits and decimal places …
        for (places in 0..13) {
            repeat(400) { values += random.nextLong(1, 10.0.pow(random.nextInt(1, 18)).toLong()) / 10.0.pow(places) }
        }
        // … results of arithmetic, which need 16 or 17 digits, their neighbours, and any double at all.
        repeat(2_000) {
            values += random.nextInt(1, 1_000) * 0.1 + random.nextInt(1, 1_000) * 0.01
            values += Math.nextUp(random.nextInt(1, 1_000_000) / 1_000.0)
            values += random.nextDouble()
            values += Double.fromBits(random.nextLong() and Long.MAX_VALUE).takeIf { it.isFinite() && it != 0.0 } ?: 0.1
        }
        values += listOf(1e-3, Math.nextDown(1e-3), 1e15, Math.nextDown(1e15), 999_999_999_999_999.0, 0.1 + 0.2, 1e21, 5e-324, Double.MAX_VALUE)
        for (value in values) {
            val written = SocketIOJson.formatDouble(value)
            assertEquals(0, specification(value).compareTo(BigDecimal(written)), "$value was written as $written")
            assertEquals("-$written", SocketIOJson.formatDouble(-value))
            if ('e' !in written && '.' in written) assertEquals(false, written.endsWith('0'), written)
        }
    }

    @Test
    fun everyKindOfDateIsConverted() {
        val time = 1_767_006_000_123
        for (date in listOf(Date(time), java.sql.Timestamp(time), java.sql.Date(time), java.sql.Time(time))) {
            assertEquals("2025-12-29T11:00:00.123Z", SocketIOValue.of(date).string, date::class.java.name)
        }
    }
}
