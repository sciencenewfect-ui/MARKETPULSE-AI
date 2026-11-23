package com.aglayugtech.trading

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Research-oriented four-step / six-scenario market structure engine. */
data class PulsePressure(
    val buying: Double,
    val selling: Double,
    val buyingGrade: String,
    val sellingGrade: String
)

data class PulseTrendLine(
    val startIndex: Int,
    val startPrice: Double,
    val endIndex: Int,
    val endPrice: Double
) {
    fun at(index: Int): Double {
        if (endIndex == startIndex) return endPrice
        return startPrice + (endPrice - startPrice) *
            (index - startIndex).toDouble() / (endIndex - startIndex)
    }
    val slope: Double get() = if (endIndex == startIndex) 0.0
        else (endPrice - startPrice) / (endIndex - startIndex)
}

data class PulseAnalysis(
    val trend: String,
    val trendOrigin: Double?,
    val pressure: PulsePressure,
    val scenarioNumber: Int,
    val scenarioName: String,
    val scenarioDetail: String,
    val supportLine: PulseTrendLine?,
    val resistanceLine: PulseTrendLine?,
    val apexDistance: Int?,
    val patternSignal: String,
    val patternConfirmation: String,
    val entryType: String,
    val entry: Double?,
    val stopLoss: Double?,
    val target: Double?,
    val volumeContext: String,
    val failedFirstSignal: String,
    val notes: List<String>
)

object MarketPulseScenarioEngine {
    private data class Pivot(val index: Int, val price: Double, val high: Boolean)

    // Experimental classification boundaries; tune only after out-of-sample backtesting.
    private const val WEAK_MAX = 0.38
    private const val MEDIUM_MAX = 0.58
    private const val PIVOT_SIDE = 3

    private fun grade(v: Double): String = when {
        v < WEAK_MAX -> "Weak"
        v < MEDIUM_MAX -> "Medium"
        else -> "Strong"
    }

    private fun line(a: Pivot, b: Pivot) = PulseTrendLine(
        a.index, a.price, b.index, b.price
    )

    fun analyze(input: List<Candle>): PulseAnalysis {
        val candles = input.takeLast(500)
        if (candles.size < 20) return emptyResult()

        // STEP 1 — confirmed pivots (three candles on either side).
        val pivots = mutableListOf<Pivot>()
        for (i in PIVOT_SIDE until candles.size - PIVOT_SIDE) {
            val c = candles[i]
            val leftHigh = (1..PIVOT_SIDE).all { c.high > candles[i-it].high }
            val rightHigh = (1..PIVOT_SIDE).all { c.high >= candles[i+it].high }
            val leftLow = (1..PIVOT_SIDE).all { c.low < candles[i-it].low }
            val rightLow = (1..PIVOT_SIDE).all { c.low <= candles[i+it].low }
            if (leftHigh && rightHigh) pivots += Pivot(i, c.high, true)
            if (leftLow && rightLow) pivots += Pivot(i, c.low, false)
        }
        val highs = pivots.filter { it.high }
        val lows = pivots.filter { !it.high }
        val hh = highs.size >= 2 && highs.last().price > highs[highs.lastIndex-1].price
        val lh = highs.size >= 2 && highs.last().price < highs[highs.lastIndex-1].price
        val hl = lows.size >= 2 && lows.last().price > lows[lows.lastIndex-1].price
        val ll = lows.size >= 2 && lows.last().price < lows[lows.lastIndex-1].price
        val up = hh && hl
        val down = lh && ll
        val trend = when { up -> "UPTREND"; down -> "DOWNTREND"; else -> "RANGE / TRANSITION" }
        val support = if (lows.size >= 2) line(lows[lows.lastIndex-1], lows.last()) else null
        val resistance = if (highs.size >= 2) line(highs[highs.lastIndex-1], highs.last()) else null
        val origin = when { up -> lows.firstOrNull()?.price; down -> highs.firstOrNull()?.price; else -> null }

        // STEP 2 — both sides are measured on every candle in the active trend window.
        val start = when { up -> lows.firstOrNull()?.index ?: 0; down -> highs.firstOrNull()?.index ?: 0; else -> max(0, candles.size-100) }
        var buy = 0.0; var sell = 0.0; var count = 0
        for (c in candles.drop(start)) {
            val range = (c.high-c.low).coerceAtLeast(1e-12)
            val body = abs(c.close-c.open)
            val upper = (c.high-max(c.open,c.close)).coerceAtLeast(0.0)
            val lower = (min(c.open,c.close)-c.low).coerceAtLeast(0.0)
            // Both green and red candles contribute to both sides.
            val buyerControl = if (c.close >= c.open) body+lower else lower
            val sellerControl = if (c.close < c.open) body+upper else upper
            buy += (buyerControl/range).coerceIn(0.0,1.0)
            sell += (sellerControl/range).coerceIn(0.0,1.0)
            count++
        }
        val buyAvg = if (count == 0) 0.0 else buy/count
        val sellAvg = if (count == 0) 0.0 else sell/count
        val pressure = PulsePressure(buyAvg,sellAvg,grade(buyAvg),grade(sellAvg))

        // STEP 3 — compare recent line levels at two points in time.
        val last = candles.lastIndex
        val beforeIndex = max(0,last-8)
        val sNow = support?.at(last); val sBefore = support?.at(beforeIndex)
        val rNow = resistance?.at(last); val rBefore = resistance?.at(beforeIndex)
        val sShift = if (sNow != null && sBefore != null) sNow-sBefore else 0.0
        val rShift = if (rNow != null && rBefore != null) rNow-rBefore else 0.0
        val bearSignal = up && (sShift < 0.0 || rShift < 0.0)
        val bearConfirm = up && sShift < 0.0 && rShift < 0.0
        val bullSignal = down && (sShift > 0.0 || rShift > 0.0)
        val bullConfirm = down && sShift > 0.0 && rShift > 0.0
        val signal = when { bearSignal -> "BEARISH PATTERN SIGNAL"; bullSignal -> "BULLISH PATTERN SIGNAL"; else -> "NO OPPOSITE PATTERN SIGNAL" }
        val confirmation = when { bearConfirm -> "BEARISH PATTERN CONFIRMATION"; bullConfirm -> "BULLISH PATTERN CONFIRMATION"; else -> "NO CONFIRMATION" }

        // STEP 4 — classify the six structural scenarios.
        val gapNow = if (sNow != null && rNow != null) rNow-sNow else 0.0
        val gapBefore = if (sBefore != null && rBefore != null) rBefore-sBefore else gapNow
        val gapChange = gapNow-gapBefore
        val px = candles.last().close
        val position = if (gapNow > 0 && sNow != null) ((px-sNow)/gapNow).coerceIn(-1.0,2.0) else 0.5
        val converging = gapNow > 0 && gapChange < -abs(gapBefore)*0.025
        val diverging = gapNow > 0 && gapChange > abs(gapBefore)*0.025
        val nearApex = converging && (position < 0.18 || position > 0.82)
        val parallel = support != null && resistance != null &&
            abs(support.slope-resistance.slope) <= max(1e-9, max(abs(support.slope),abs(resistance.slope))*0.25) &&
            abs(gapChange) <= abs(gapBefore)*0.025
        fun countTests(isHigh: Boolean, level: Double?): Int {
            if (level == null) return 0
            return candles.takeLast(15).count { c ->
                val value = if (isHigh) c.high else c.low
                abs(value-level) <= max(abs(level)*0.001, gapNow*0.12)
            }
        }
        val testsHigh = countTests(true,rNow)
        val testsLow = countTests(false,sNow)
        val recent = candles.takeLast(10)
        val supportFollow = up && support != null && recent.withIndex().count { (i,c) ->
            abs(c.low-support.at(candles.size-recent.size+i)) <= max(abs(c.low)*0.001,gapNow*0.15)
        } >= 3
        val resistanceFollow = down && resistance != null && recent.withIndex().count { (i,c) ->
            abs(c.high-resistance.at(candles.size-recent.size+i)) <= max(abs(c.high)*0.001,gapNow*0.15)
        } >= 3
        val scenario = when {
            nearApex -> 2
            converging -> 3
            diverging -> 4
            parallel -> 1
            (up && testsHigh >= 3) || (down && testsLow >= 3) -> 5
            (supportFollow && pressure.buyingGrade == "Weak") || (resistanceFollow && pressure.sellingGrade == "Weak") -> 6
            else -> 0
        }
        val scenarioName = when(scenario) {
            1 -> "SCENARIO 1 — CHANNEL"
            2 -> "SCENARIO 2 — TRIANGLE NEAR APEX"
            3 -> "SCENARIO 3 — TRIANGLE MIDDLE"
            4 -> "SCENARIO 4 — DIVERGING TREND LINES"
            5 -> "SCENARIO 5 — REPEATED OUTER-LINE TEST"
            6 -> "SCENARIO 6 — ONE-LINE FOLLOW / REVERSAL"
            else -> "STRUCTURE UNCLASSIFIED"
        }
        val detail = when(scenario) {
            1 -> "Parallel support/resistance boundaries; opposite boundary is a candidate objective."
            2 -> "Converging boundaries near the estimated apex; wait for a confirmed break/reversal."
            3 -> "Converging boundaries away from apex; monitor structure and breakout/breakdown."
            4 -> "Trendline distance is expanding; combine direction, pressure and confirmation."
            5 -> "Repeated tests near one outer boundary; opposite boundary is a candidate target."
            6 -> "Price follows one boundary while its controlling pressure is weak; watch for repeated opposite signals."
            else -> "No scenario currently meets the provisional geometric conditions."
        }
        val apexDistance = if (converging && support != null && resistance != null) {
            (gapNow/(abs(support.slope-resistance.slope).coerceAtLeast(1e-9))).toInt().coerceAtLeast(0)
        } else null

        // Volume is contextual: inspect pivot candle and nearby candles, not volume alone.
        val volBase = candles.takeLast(21).dropLast(1).map { it.volume }.average().takeIf { it > 0.0 } ?: 0.0
        val importantPivot = if (up) highs.lastOrNull() else lows.lastOrNull()
        val nearby = importantPivot?.let { p -> candles.subList(max(0,p.index-2),min(candles.size,p.index+4)) }.orEmpty()
        val pivotVol = nearby.map { it.volume }.average().takeIf { it > 0.0 } ?: 0.0
        val volumeRatio = if (volBase > 0.0) pivotVol/volBase else 0.0
        val volumeContext = "Important pivot + nearby 4–5 candles: ${"%.2f".format(volumeRatio)}x recent average. Volume alone does not confirm reversal."

        // Flag the first structural failure; this is a watch-state, not a persisted sequence state machine.
        val failedFirst = when {
            up && pressure.buyingGrade == "Weak" && ll -> "Possible first bearish signal / lower-low event. Later bearish signal AND confirmation must be tracked separately."
            down && pressure.sellingGrade == "Weak" && hh -> "Possible first bullish signal / higher-high event. Later bullish signal AND confirmation must be tracked separately."
            else -> "No possible failed-first-signal event detected in current pivots."
        }

        val confirmedBuy = bullConfirm && pressure.sellingGrade == "Weak"
        val confirmedSell = bearConfirm && pressure.buyingGrade == "Weak"
        val earlyBuy = down && bullSignal && pressure.sellingGrade == "Weak" && scenario in 2..3
        val earlySell = up && bearSignal && pressure.buyingGrade == "Weak" && scenario in 2..3
        val entryType = when { confirmedBuy -> "CONFIRMED BUY"; confirmedSell -> "CONFIRMED SELL"; earlyBuy -> "EARLY BUY — HIGHER RISK"; earlySell -> "EARLY SELL — HIGHER RISK"; else -> "WAIT" }
        val entry = if (entryType == "WAIT") null else px
        val avgRange = candles.takeLast(14).map { it.high-it.low }.average()
        val stop = when {
            entryType.contains("BUY") -> lows.lastOrNull()?.price?.minus(avgRange*0.1)
            entryType.contains("SELL") -> highs.lastOrNull()?.price?.plus(avgRange*0.1)
            else -> null
        }
        val target = when {
            scenario == 6 -> origin
            entryType.contains("BUY") && scenario == 5 -> rNow
            entryType.contains("SELL") && scenario == 5 -> sNow
            entryType.contains("BUY") -> rNow ?: highs.lastOrNull()?.price
            entryType.contains("SELL") -> sNow ?: lows.lastOrNull()?.price
            else -> null
        }
        return PulseAnalysis(
            trend,origin,pressure,scenario,scenarioName,detail,support,resistance,apexDistance,
            signal,confirmation,entryType,entry,stop,target,volumeContext,failedFirst,
            listOf(
                "Step 1: trend and confirmed pivots evaluated independently for this timeframe.",
                "Step 2: both buying and selling contributions include green and red candles.",
                "Step 3: signal and confirmation are separate labels.",
                "Step 4: six scenarios use provisional geometry and touch-count rules.",
                "No active-trade state is stored: trailing stop and true multi-event sequence tracking require persistent trade state.",
                "Pressure cutoffs and scenario tolerances require historical out-of-sample validation."
            )
        )
    }

    private fun emptyResult() = PulseAnalysis(
        "INSUFFICIENT DATA",null,PulsePressure(0.0,0.0,"—","—"),0,
        "WAITING FOR DATA","At least 20 candles are required.",null,null,null,
        "WAIT","WAIT","WAIT",null,null,null,"Not assessed",
        "Not assessed",listOf("Waiting for at least 20 candles.")
    )
}
