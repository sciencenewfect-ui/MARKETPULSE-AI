package com.aglayugtech.trading

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class SwingPoint(
    val index: Int,
    val price: Double,
    val isHigh: Boolean
)

data class TrendLine(
    val start: SwingPoint,
    val end: SwingPoint
) {
    fun at(index: Int): Double {
        val dx = (end.index - start.index).toDouble()
        if (dx == 0.0) return end.price
        return start.price + (end.price - start.price) *
            (index - start.index) / dx
    }

    val slope: Double
        get() = (end.price - start.price) /
            (end.index - start.index).toDouble()
}

data class FullAnalysis(
    val trend: String,
    val pressure: String,
    val pressureScore: Double,
    val supportLine: TrendLine?,
    val resistanceLine: TrendLine?,
    val originalSupport: TrendLine?,
    val originalResistance: TrendLine?,
    val scenario: String,
    val gapState: String,
    val bsl: List<Double>,
    val ssl: List<Double>,
    val sweep: String,
    val signal: String,
    val entry: Double?,
    val stop: Double?,
    val target: Double?,
    val riskReward: Double?,
    val explanation: List<String>
)

object MarketAnalysisEngine {

    fun analyze(candles: List<Candle>): FullAnalysis {

        if (candles.size < 30) {
            return FullAnalysis(
                "Insufficient data",
                "Insufficient data",
                0.0,
                null, null, null, null,
                "Insufficient data",
                "Unknown",
                emptyList(),
                emptyList(),
                "Not assessed",
                "WAIT",
                null, null, null, null,
                listOf("At least 30 candles are required.")
            )
        }

        val c = candles.takeLast(180)
        val pivots = findPivots(c, 3, 3)

        val highs = pivots.filter { it.isHigh }
        val lows = pivots.filter { !it.isHigh }

        val trend = classifyTrend(highs, lows)

        val pressureScore = pressure(c.takeLast(5))

        val pressure = when {
            pressureScore >= 0.35 ->
                "Strong buying pressure (OHLC proxy)"
            pressureScore >= 0.12 ->
                "Medium buying pressure (OHLC proxy)"
            pressureScore <= -0.35 ->
                "Strong selling pressure (OHLC proxy)"
            pressureScore <= -0.12 ->
                "Medium selling pressure (OHLC proxy)"
            else ->
                "Weak / balanced pressure (OHLC proxy)"
        }

        val support = if (lows.size >= 2)
            TrendLine(lows[lows.size - 2], lows.last())
        else null

        val resistance = if (highs.size >= 2)
            TrendLine(highs[highs.size - 2], highs.last())
        else null

        val originalSupport = if (lows.size >= 2)
            TrendLine(lows.first(), lows[1])
        else null

        val originalResistance = if (highs.size >= 2)
            TrendLine(highs.first(), highs[1])
        else null

        val scenario = classifyScenario(
            support, resistance, c.lastIndex
        )

        val gap = gapState(
            support, resistance,
            c.lastIndex, c.lastIndex - 8
        )

        val bsl = findEqualLevels(
            highs.map { it.price }, c.last().close
        )

        val ssl = findEqualLevels(
            lows.map { it.price }, c.last().close
        )

        val prior = c.dropLast(1).takeLast(20)
        val previousHigh = prior.maxOf { it.high }
        val previousLow = prior.minOf { it.low }

        val last = c.last()

        val bslSweep =
            last.high > previousHigh &&
            last.close < previousHigh

        val sslSweep =
            last.low < previousLow &&
            last.close > previousLow

        val sweep = when {
            bslSweep ->
                "Possible BSL sweep: wick above high, close back below"

            sslSweep ->
                "Possible SSL sweep: wick below low, close back above"

            else ->
                "No sweep detected on latest candle"
        }

        val signal = when {
            sslSweep &&
                pressureScore > 0.12 &&
                (trend.contains("Bullish") ||
                    trend.contains("Sideways")) ->
                "BUY SETUP WATCH"

            bslSweep &&
                pressureScore < -0.12 &&
                (trend.contains("Bearish") ||
                    trend.contains("Sideways")) ->
                "SELL SETUP WATCH"

            else -> "WAIT"
        }

        val entry = last.close
        val atr = atr(c.takeLast(14))

        val stop = when (signal) {
            "BUY SETUP WATCH" ->
                min(
                    last.low,
                    support?.at(c.lastIndex) ?: last.low
                ) - atr * 0.15

            "SELL SETUP WATCH" ->
                max(
                    last.high,
                    resistance?.at(c.lastIndex) ?: last.high
                ) + atr * 0.15

            else -> null
        }

        val target = when (signal) {
            "BUY SETUP WATCH" ->
                bsl.firstOrNull { it > entry }
                    ?: highs.lastOrNull {
                        it.price > entry
                    }?.price

            "SELL SETUP WATCH" ->
                ssl.firstOrNull { it < entry }
                    ?: lows.lastOrNull {
                        it.price < entry
                    }?.price

            else -> null
        }

        val rr = if (stop != null && target != null) {
            val risk = abs(entry - stop)
            if (risk > 0)
                abs(target - entry) / risk
            else null
        } else null

        val notes = mutableListOf<String>()

        notes += "Trend: $trend"
        notes += pressure
        notes += "Original trendlines use earliest confirmed pivots."
        notes += "Migration trendlines use latest confirmed pivots."
        notes += "Scenario: $scenario"
        notes += "Trendline gap: $gap"
        notes += "Potential BSL: ${bsl.joinToString { fmt(it) }}"
        notes += "Potential SSL: ${ssl.joinToString { fmt(it) }}"
        notes += sweep
        notes += "Signal is experimental, not validated trading advice."

        if (stop != null) notes += "Illustrative stop: ${fmt(stop)}"
        if (target != null) notes += "Structural target: ${fmt(target)}"
        if (rr != null) notes += "Gross reward/risk: ${fmt(rr)}"

        return FullAnalysis(
            trend,
            pressure,
            pressureScore,
            support,
            resistance,
            originalSupport,
            originalResistance,
            scenario,
            gap,
            bsl,
            ssl,
            sweep,
            signal,
            entry.takeIf { signal != "WAIT" },
            stop,
            target,
            rr,
            notes
        )
    }

    private fun findPivots(
        c: List<Candle>,
        left: Int,
        right: Int
    ): List<SwingPoint> {

        val out = mutableListOf<SwingPoint>()

        for (i in left until c.size - right) {
            val x = c[i]

            val high = (i - left until i + right + 1)
                .all { j -> j == i || x.high >= c[j].high }

            val low = (i - left until i + right + 1)
                .all { j -> j == i || x.low <= c[j].low }

            if (high) out += SwingPoint(i, x.high, true)
            if (low) out += SwingPoint(i, x.low, false)
        }

        return out.sortedBy { it.index }
    }

    private fun classifyTrend(
        h: List<SwingPoint>,
        l: List<SwingPoint>
    ): String {

        if (h.size < 2 || l.size < 2)
            return "Developing / insufficient swing structure"

        val hh = h.takeLast(2).let {
            it[1].price > it[0].price
        }

        val hl = l.takeLast(2).let {
            it[1].price > it[0].price
        }

        val lh = h.takeLast(2).let {
            it[1].price < it[0].price
        }

        val ll = l.takeLast(2).let {
            it[1].price < it[0].price
        }

        return when {
            hh && hl -> "Bullish structure (HH / HL)"
            lh && ll -> "Bearish structure (LH / LL)"
            else -> "Sideways / mixed structure"
        }
    }

    private fun pressure(c: List<Candle>): Double {
        if (c.isEmpty()) return 0.0

        return c.map { x ->
            val range = (x.high - x.low).coerceAtLeast(1e-12)
            val body = (x.close - x.open) / range
            val closeLocation =
                ((x.close - x.low) / range - 0.5) * 2.0

            (body * 0.65 + closeLocation * 0.35)
                .coerceIn(-1.0, 1.0)
        }.average()
    }

    private fun classifyScenario(
        s: TrendLine?,
        r: TrendLine?,
        index: Int
    ): String {

        if (s == null || r == null)
            return "Insufficient trendlines"

        val s1 = s.at(index - 8)
        val r1 = r.at(index - 8)
        val s2 = s.at(index)
        val r2 = r.at(index)

        val gap1 = abs(r1 - s1)
        val gap2 = abs(r2 - s2)

        if (gap1 <= 0.0)
            return "Invalid / overlapping geometry"

        val ratio = gap2 / gap1

        val supportMoves = abs(s2 - s1) > gap1 * 0.015
        val resistanceMoves = abs(r2 - r1) > gap1 * 0.015

        return when {
            ratio < 0.85 && supportMoves && resistanceMoves ->
                "Dual-line convergence"

            ratio > 1.15 && supportMoves && resistanceMoves ->
                "Dual-line divergence / expansion"

            ratio in 0.85..1.15 &&
                supportMoves && resistanceMoves ->
                "Parallel / near-constant channel"

            !supportMoves && resistanceMoves ->
                "Fixed support; resistance migration"

            supportMoves && !resistanceMoves ->
                "Fixed resistance; support migration"

            else -> "Mixed / unclear migration"
        }
    }

    private fun gapState(
        s: TrendLine?,
        r: TrendLine?,
        now: Int,
        then: Int
    ): String {

        if (s == null || r == null) return "Unknown"

        val a = abs(r.at(then) - s.at(then))
        val b = abs(r.at(now) - s.at(now))

        if (a <= 0.0) return "Unknown"

        val ratio = b / a

        return when {
            ratio < 0.85 -> "Shrinking"
            ratio > 1.15 -> "Widening"
            else -> "Approximately stable"
        }
    }

    private fun findEqualLevels(
        levels: List<Double>,
        price: Double
    ): List<Double> {

        if (levels.size < 2) return emptyList()

        val result = mutableListOf<Double>()

        for (level in levels) {
            val cluster = levels.filter {
                abs(it - level) / max(abs(level), 1e-9) < 0.0015
            }

            if (cluster.size >= 2) {
                val avg = cluster.average()

                if (
                    abs(avg - price) > price * 0.0001 &&
                    result.none {
                        abs(it - avg) / max(abs(avg), 1e-9) < 0.001
                    }
                ) {
                    result += avg
                }
            }
        }

        return result.sorted()
    }

    private fun atr(c: List<Candle>): Double {
        if (c.size < 2)
            return c.lastOrNull()?.let {
                it.high - it.low
            } ?: 0.0

        return c.zipWithNext().map { (a, b) ->
            max(
                b.high - b.low,
                max(
                    abs(b.high - a.close),
                    abs(b.low - a.close)
                )
            )
        }.average()
    }

    private fun fmt(v: Double) = "%.4f".format(v)
}
