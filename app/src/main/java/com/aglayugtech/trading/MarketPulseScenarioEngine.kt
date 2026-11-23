
package com.aglayugtech.trading

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * MARKETPULSE AI
 * Six Scenario Analysis Engine
 *
 * Uses the existing Candle model from MainActivity.kt.
 * Thresholds are experimental research defaults, not validated trading rules.
 */

data class PulseSwing(
    val index: Int,
    val price: Double,
    val high: Boolean
)

data class PulseLine(
    val first: PulseSwing,
    val last: PulseSwing
) {
    fun at(index: Int): Double {
        val dx = last.index - first.index
        if (dx == 0) return last.price

        return first.price + (last.price - first.price) *
            (index - first.index).toDouble() / dx.toDouble()
    }

    val slope: Double
        get() = if (last.index == first.index) 0.0
        else (last.price - first.price) /
            (last.index - first.index).toDouble()
}

enum class PulseScenario {
    CHANNEL,
    TRIANGLE_NEAR_APEX,
    TRIANGLE_MIDDLE,
    DIVERGING_LINES,
    OUTER_LINE_REPEATED_TEST,
    SINGLE_LINE_FOLLOW_REVERSAL,
    UNCLASSIFIED
}

enum class PulseSignal {
    NONE,
    BEARISH_SIGNAL,
    BEARISH_CONFIRMATION,
    BULLISH_SIGNAL,
    BULLISH_CONFIRMATION
}

enum class PulseEntryType {
    NONE,
    EARLY_BUY,
    EARLY_SELL,
    CONFIRMED_BUY,
    CONFIRMED_SELL
}

data class PulsePressure(
    val buying: Double,
    val selling: Double,
    val buyingStrength: String,
    val sellingStrength: String
)

data class PulseScenarioResult(
    val trend: String,
    val scenario: PulseScenario,
    val scenarioName: String,
    val pressure: PulsePressure,
    val signal: PulseSignal,
    val entryType: PulseEntryType,
    val entry: Double?,
    val stopLoss: Double?,
    val target: Double?,
    val supportLine: PulseLine?,
    val resistanceLine: PulseLine?,
    val apexDistanceCandles: Int?,
    val volumeContext: String,
    val explanation: List<String>
)

class MarketPulseScenarioEngine(
    private val pivotBars: Int = 2,
    private val lineMoveTolerance: Double = 0.015,
    private val nearLineTolerance: Double = 0.012,
    private val weakPressureMaximum: Double = 0.42
) {

    init {
        require(pivotBars >= 1)
        require(lineMoveTolerance > 0.0)
        require(nearLineTolerance > 0.0)
    }

    fun analyze(candles: List<Candle>): PulseScenarioResult {

        if (candles.size < max(30, pivotBars * 2 + 8)) {
            return emptyResult()
        }

        val data = candles.takeLast(240)

        val swings = findConfirmedSwings(data)
        val highs = swings.filter { it.high }
        val lows = swings.filter { !it.high }

        val support = lineFromLastTwo(lows)
        val resistance = lineFromLastTwo(highs)

        val originalSupport = lineFromFirstTwo(lows)
        val originalResistance = lineFromFirstTwo(highs)

        val trend = trendOf(highs, lows)
        val pressure = calculatePressure(data.takeLast(30))

        val geometry = classifyScenario(
            data,
            support,
            resistance
        )

        val signal = detectPatternSignal(
            trend,
            support,
            resistance,
            originalSupport,
            originalResistance,
            data.lastIndex
        )

        val entryType = classifyEntry(
            trend,
            pressure,
            signal,
            data.last(),
            support,
            resistance
        )

        val entry =
            if (entryType == PulseEntryType.NONE) null
            else data.last().close

        val atr = averageRange(data.takeLast(14))

        val stop = when (entryType) {

            PulseEntryType.EARLY_BUY,
            PulseEntryType.CONFIRMED_BUY -> {
                (lows.lastOrNull()?.price ?: data.last().low) -
                    atr * 0.15
            }

            PulseEntryType.EARLY_SELL,
            PulseEntryType.CONFIRMED_SELL -> {
                (highs.lastOrNull()?.price ?: data.last().high) +
                    atr * 0.15
            }

            PulseEntryType.NONE -> null
        }

        val target = targetFor(
            geometry.first,
            entryType,
            data,
            support,
            resistance,
            originalSupport,
            originalResistance,
            highs,
            lows
        )

        val apexDistance =
            if (
                geometry.first == PulseScenario.TRIANGLE_NEAR_APEX ||
                geometry.first == PulseScenario.TRIANGLE_MIDDLE
            ) geometry.second
            else null

        val volumeText = volumeContext(data, swings)

        val notes = mutableListOf<String>()

        notes += "Scenario detection uses confirmed swing points only."
        notes += "Trend: $trend"
        notes += "Scenario: ${geometry.first}"

        notes += "Buying pressure=${fmt(pressure.buying)} (${pressure.buyingStrength}); " +
            "selling pressure=${fmt(pressure.selling)} (${pressure.sellingStrength})."

        notes += "Pattern state: $signal"

        notes += "Volume is contextual evidence only; it does not confirm a reversal by itself."

        if (entryType != PulseEntryType.NONE) {
            notes += "Entry classification: $entryType (experimental; requires chart review)."
        }

        if (stop != null) {
            notes += "Illustrative structural stop: ${fmt(stop)}"
        }

        if (target != null) {
            notes += "Scenario-based structural target: ${fmt(target)}"
        }

        return PulseScenarioResult(
            trend,
            geometry.first,
            geometry.first.name,
            pressure,
            signal,
            entryType,
            entry,
            stop,
            target,
            support,
            resistance,
            apexDistance,
            volumeText,
            notes
        )
    }

    private fun findConfirmedSwings(
        c: List<Candle>
    ): List<PulseSwing> {

        val result = mutableListOf<PulseSwing>()

        for (i in pivotBars until c.size - pivotBars) {

            val x = c[i]

            val left = (i - pivotBars until i)
                .map { c[it] }

            val right = (i + 1..i + pivotBars)
                .map { c[it] }

            if (
                left.all { x.high > it.high } &&
                right.all { x.high > it.high }
            ) {
                result += PulseSwing(i, x.high, true)
            }

            if (
                left.all { x.low < it.low } &&
                right.all { x.low < it.low }
            ) {
                result += PulseSwing(i, x.low, false)
            }
        }

        return result.sortedBy { it.index }
    }

    private fun lineFromLastTwo(
        points: List<PulseSwing>
    ): PulseLine? =
        if (points.size < 2) null
        else PulseLine(
            points[points.size - 2],
            points.last()
        )

    private fun lineFromFirstTwo(
        points: List<PulseSwing>
    ): PulseLine? =
        if (points.size < 2) null
        else PulseLine(points[0], points[1])

    private fun trendOf(
        highs: List<PulseSwing>,
        lows: List<PulseSwing>
    ): String {

        if (highs.size < 2 || lows.size < 2) {
            return "DEVELOPING / INSUFFICIENT STRUCTURE"
        }

        val hh =
            highs.last().price >
                highs[highs.lastIndex - 1].price

        val lh =
            highs.last().price <
                highs[highs.lastIndex - 1].price

        val hl =
            lows.last().price >
                lows[lows.lastIndex - 1].price

        val ll =
            lows.last().price <
                lows[lows.lastIndex - 1].price

        return when {
            hh && hl -> "UPTREND"
            lh && ll -> "DOWNTREND"
            else -> "SIDEWAYS / MIXED"
        }
    }

    /**
     * User's wick/body ownership model.
     * Green and red candles both contribute to buyer and seller averages.
     */
    private fun calculatePressure(
        c: List<Candle>
    ): PulsePressure {

        var buyer = 0.0
        var seller = 0.0
        var count = 0

        for (x in c) {

            val range =
                (x.high - x.low).coerceAtLeast(1e-12)

            val body = abs(x.close - x.open)

            val upper =
                (x.high - max(x.open, x.close))
                    .coerceAtLeast(0.0)

            val lower =
                (min(x.open, x.close) - x.low)
                    .coerceAtLeast(0.0)

            if (x.close >= x.open) {

                buyer += (body + lower) / range
                seller += upper / range

            } else {

                seller += (body + upper) / range
                buyer += lower / range
            }

            count++
        }

        val b =
            if (count == 0) 0.0
            else buyer / count

        val s =
            if (count == 0) 0.0
            else seller / count

        return PulsePressure(
            b,
            s,
            strength(b),
            strength(s)
        )
    }

    private fun strength(v: Double): String =
        when {
            v < weakPressureMaximum -> "WEAK"
            v < 0.68 -> "MEDIUM"
            else -> "STRONG"
        }

    /**
     * Six scenario families.
     */
    private fun classifyScenario(
        c: List<Candle>,
        s: PulseLine?,
        r: PulseLine?
    ): Pair<PulseScenario, Int?> {

        if (s == null || r == null) {
            return PulseScenario.UNCLASSIFIED to null
        }

        val now = c.lastIndex
        val back = (now - 12).coerceAtLeast(0)

        val sNow = s.at(now)
        val rNow = r.at(now)

        val sOld = s.at(back)
        val rOld = r.at(back)

        val oldGap = abs(rOld - sOld)
        val newGap = abs(rNow - sNow)

        if (oldGap <= 1e-12 || newGap <= 1e-12) {
            return PulseScenario.UNCLASSIFIED to null
        }

        val ratio = newGap / oldGap

        val movedS =
            abs(sNow - sOld) > oldGap * lineMoveTolerance

        val movedR =
            abs(rNow - rOld) > oldGap * lineMoveTolerance

        val price = c.last().close

        val nearSupport =
            abs(price - sNow) / max(abs(sNow), 1e-9) <=
                nearLineTolerance

        val nearResistance =
            abs(price - rNow) / max(abs(rNow), 1e-9) <=
                nearLineTolerance

        val windowStart = (c.size - 24).coerceAtLeast(0)

        val touchesSupport =
            (windowStart until c.size).count { i ->
                val level = s.at(i)

                abs(c[i].low - level) /
                    max(abs(level), 1e-9) <= nearLineTolerance
            }

        val touchesResistance =
            (windowStart until c.size).count { i ->
                val level = r.at(i)

                abs(c[i].high - level) /
                    max(abs(level), 1e-9) <= nearLineTolerance
            }

        val repeatedOuterTest =
            max(touchesSupport, touchesResistance) >= 3

        val converging =
            ratio < 0.85 && movedS && movedR

        val diverging =
            ratio > 1.15 && movedS && movedR

        val stableChannel =
            ratio in 0.85..1.15 && movedS && movedR

        val apexDistance =
            if (converging) estimateApexDistance(s, r, now)
            else null

        return when {

            converging &&
                apexDistance != null &&
                apexDistance <= 5 -> {
                PulseScenario.TRIANGLE_NEAR_APEX to apexDistance
            }

            converging -> {
                PulseScenario.TRIANGLE_MIDDLE to apexDistance
            }

            diverging -> {
                PulseScenario.DIVERGING_LINES to null
            }

            repeatedOuterTest &&
                (
                    nearSupport ||
                    nearResistance ||
                    touchesSupport >= 3 ||
                    touchesResistance >= 3
                ) -> {
                PulseScenario.OUTER_LINE_REPEATED_TEST to null
            }

            stableChannel -> {
                PulseScenario.CHANNEL to null
            }

            (nearSupport && !movedS && movedR) ||
                (nearResistance && movedS && !movedR) -> {
                PulseScenario.SINGLE_LINE_FOLLOW_REVERSAL to null
            }

            else -> {
                PulseScenario.UNCLASSIFIED to null
            }
        }
    }

    private fun estimateApexDistance(
        s: PulseLine,
        r: PulseLine,
        now: Int
    ): Int? {

        val slopeDiff = s.slope - r.slope

        if (abs(slopeDiff) < 1e-12) return null

        val x = (
            r.first.price -
                s.first.price +
                s.slope * s.first.index -
                r.slope * r.first.index
            ) / slopeDiff

        return (x - now).toInt().takeIf { it >= 0 }
    }

    private fun detectPatternSignal(
        trend: String,
        s: PulseLine?,
        r: PulseLine?,
        os: PulseLine?,
        or: PulseLine?,
        now: Int
    ): PulseSignal {

        if (s == null || r == null || os == null || or == null) {
            return PulseSignal.NONE
        }

        val oldS = os.at(now)
        val oldR = or.at(now)

        val newS = s.at(now)
        val newR = r.at(now)

        val downS = newS < oldS
        val downR = newR < oldR

        val upS = newS > oldS
        val upR = newR > oldR

        return when (trend) {

            "UPTREND" -> when {
                downS && downR ->
                    PulseSignal.BEARISH_CONFIRMATION

                downS || downR ->
                    PulseSignal.BEARISH_SIGNAL

                else -> PulseSignal.NONE
            }

            "DOWNTREND" -> when {
                upS && upR ->
                    PulseSignal.BULLISH_CONFIRMATION

                upS || upR ->
                    PulseSignal.BULLISH_SIGNAL

                else -> PulseSignal.NONE
            }

            else -> PulseSignal.NONE
        }
    }

    private fun classifyEntry(
        trend: String,
        p: PulsePressure,
        signal: PulseSignal,
        last: Candle,
        s: PulseLine?,
        r: PulseLine?
    ): PulseEntryType {

        val weakBuy =
            p.buyingStrength == "WEAK"

        val weakSell =
            p.sellingStrength == "WEAK"

        if (
            trend == "UPTREND" &&
            signal == PulseSignal.BEARISH_CONFIRMATION &&
            weakBuy
        ) {
            return PulseEntryType.CONFIRMED_SELL
        }

        if (
            trend == "DOWNTREND" &&
            signal == PulseSignal.BULLISH_CONFIRMATION &&
            weakSell
        ) {
            return PulseEntryType.CONFIRMED_BUY
        }

        if (
            trend == "UPTREND" &&
            signal == PulseSignal.BEARISH_SIGNAL &&
            weakBuy &&
            r != null
        ) {
            return PulseEntryType.EARLY_SELL
        }

        if (
            trend == "DOWNTREND" &&
            signal == PulseSignal.BULLISH_SIGNAL &&
            weakSell &&
            s != null
        ) {
            return PulseEntryType.EARLY_BUY
        }

        return PulseEntryType.NONE
    }

    private fun targetFor(
        scenario: PulseScenario,
        entryType: PulseEntryType,
        c: List<Candle>,
        s: PulseLine?,
        r: PulseLine?,
        os: PulseLine?,
        or: PulseLine?,
        highs: List<PulseSwing>,
        lows: List<PulseSwing>
    ): Double? {

        val i = c.lastIndex

        return when (entryType) {

            PulseEntryType.EARLY_BUY,
            PulseEntryType.CONFIRMED_BUY -> when (scenario) {

                PulseScenario.CHANNEL,
                PulseScenario.OUTER_LINE_REPEATED_TEST ->
                    r?.at(i)

                PulseScenario.SINGLE_LINE_FOLLOW_REVERSAL ->
                    or?.first?.price

                PulseScenario.TRIANGLE_NEAR_APEX,
                PulseScenario.TRIANGLE_MIDDLE,
                PulseScenario.DIVERGING_LINES ->
                    highs.lastOrNull()?.price

                else -> highs.lastOrNull()?.price
            }

            PulseEntryType.EARLY_SELL,
            PulseEntryType.CONFIRMED_SELL -> when (scenario) {

                PulseScenario.CHANNEL,
                PulseScenario.OUTER_LINE_REPEATED_TEST ->
                    s?.at(i)

                PulseScenario.SINGLE_LINE_FOLLOW_REVERSAL ->
                    os?.first?.price

                PulseScenario.TRIANGLE_NEAR_APEX,
                PulseScenario.TRIANGLE_MIDDLE,
                PulseScenario.DIVERGING_LINES ->
                    lows.lastOrNull()?.price

                else -> lows.lastOrNull()?.price
            }

            PulseEntryType.NONE -> null
        }
    }

    private fun volumeContext(
        c: List<Candle>,
        swings: List<PulseSwing>
    ): String {

        if (c.size < 8) {
            return "Insufficient volume history"
        }

        val avg = c.takeLast(21)
            .dropLast(1)
            .map { it.volume }
            .average()

        val important =
            swings.lastOrNull()
                ?: return "Average volume ${fmt(avg)}; no confirmed swing to inspect"

        val from =
            (important.index - 4).coerceAtLeast(0)

        val to =
            (important.index + 5).coerceAtMost(c.lastIndex)

        val local = c.subList(from, to + 1)
            .map { it.volume }
            .average()

        val relation = when {

            avg <= 0.0 -> "unavailable"

            local / avg >= 2.5 -> "very elevated"

            local / avg >= 1.5 -> "elevated"

            else -> "not elevated"
        }

        return "Swing-neighbourhood volume is $relation vs prior average " +
            "(ratio ${fmt(if (avg > 0) local / avg else 0.0)}); research candidate only"
    }

    private fun averageRange(
        c: List<Candle>
    ): Double =
        c.map { it.high - it.low }
            .average()
            .takeIf { it.isFinite() }
            ?: 0.0

    private fun fmt(v: Double): String =
        "%.4f".format(v)

    private fun emptyResult() =
        PulseScenarioResult(
            "INSUFFICIENT DATA",
            PulseScenario.UNCLASSIFIED,
            PulseScenario.UNCLASSIFIED.name,
            PulsePressure(
                0.0,
                0.0,
                "UNKNOWN",
                "UNKNOWN"
            ),
            PulseSignal.NONE,
            PulseEntryType.NONE,
            null,
            null,
            null,
            null,
            null,
            null,
            "Insufficient candle/volume history",
            listOf("At least 30 candles are required.")
        )
}
