
package com.aglayugtech.trading

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * MARKETPULSE AI
 * Four-Step Market Structure / Six-Scenario Research Engine
 *
 * Step 1: Trend identification
 * Step 2: Buying / Selling pressure
 * Step 3: Support / Resistance structure and pattern shifts
 * Step 4: Six scenario classification
 *
 * All thresholds are provisional research parameters.
 * Historical backtesting is required before live-risk use.
 */

data class PulsePressure(
    val buying: Double,
    val selling: Double,
    val buyingGrade: String,
    val sellingGrade: String
)

data class PulseLine(
    val startIndex: Int,
    val startPrice: Double,
    val endIndex: Int,
    val endPrice: Double
) {
    fun at(index: Int): Double {
        if (endIndex == startIndex) return endPrice
        return startPrice +
            (endPrice - startPrice) *
            (index - startIndex).toDouble() /
            (endIndex - startIndex)
    }

    val slope: Double
        get() = if (endIndex == startIndex) 0.0
        else (endPrice - startPrice) / (endIndex - startIndex)
}

data class PulseResult(
    val trend: String,
    val trendOrigin: Double?,
    val pressure: PulsePressure,
    val scenarioNumber: Int,
    val scenarioName: String,
    val scenarioDetail: String,
    val support: PulseLine?,
    val resistance: PulseLine?,
    val apexDistance: Int?,
    val patternSignal: String,
    val patternConfirmation: String,
    val entryType: String,
    val entry: Double?,
    val stopLoss: Double?,
    val target: Double?,
    val volumeContext: String,
    val failedFirstSignal: String,
    val trailingStop: Double?,
    val notes: List<String>
)

object MarketPulseScenarioEngine {

    private data class Pivot(
        val index: Int,
        val price: Double,
        val isHigh: Boolean
    )

    private fun grade(value: Double): String =
        when {
            value >= 0.58 -> "Strong"
            value >= 0.38 -> "Medium"
            else -> "Weak"
        }

    private fun makeLine(
        first: Pivot,
        second: Pivot
    ) = PulseLine(
        first.index,
        first.price,
        second.index,
        second.price
    )

    fun analyze(input: List<Candle>): PulseResult {

        val candles = input.takeLast(500)

        if (candles.size < 20) {
            return PulseResult(
                trend = "INSUFFICIENT DATA",
                trendOrigin = null,
                pressure = PulsePressure(
                    0.0, 0.0, "—", "—"
                ),
                scenarioNumber = 0,
                scenarioName = "WAITING FOR DATA",
                scenarioDetail = "At least 20 candles are required.",
                support = null,
                resistance = null,
                apexDistance = null,
                patternSignal = "WAIT",
                patternConfirmation = "WAIT",
                entryType = "NONE",
                entry = null,
                stopLoss = null,
                target = null,
                volumeContext = "Not assessed",
                failedFirstSignal = "Not assessed",
                trailingStop = null,
                notes = listOf("Waiting for sufficient candle data.")
            )
        }

        // -------------------------------------------------
        // STEP 1: CONFIRMED SWING POINTS AND TREND
        // -------------------------------------------------

        val pivots = mutableListOf<Pivot>()

        for (i in 3 until candles.size - 3) {

            val candle = candles[i]

            val confirmedHigh = (1..3).all { offset ->
                candle.high > candles[i - offset].high &&
                    candle.high >= candles[i + offset].high
            }

            val confirmedLow = (1..3).all { offset ->
                candle.low < candles[i - offset].low &&
                    candle.low <= candles[i + offset].low
            }

            if (confirmedHigh) {
                pivots.add(
                    Pivot(i, candle.high, true)
                )
            }

            if (confirmedLow) {
                pivots.add(
                    Pivot(i, candle.low, false)
                )
            }
        }

        val highs = pivots.filter { it.isHigh }
        val lows = pivots.filter { !it.isHigh }

        val lastTwoHighs = highs.takeLast(2)
        val lastTwoLows = lows.takeLast(2)

        val higherHighs =
            highs.size >= 2 &&
                highs.last().price >
                highs[highs.lastIndex - 1].price

        val higherLows =
            lows.size >= 2 &&
                lows.last().price >
                lows[lows.lastIndex - 1].price

        val lowerHighs =
            highs.size >= 2 &&
                highs.last().price <
                highs[highs.lastIndex - 1].price

        val lowerLows =
            lows.size >= 2 &&
                lows.last().price <
                lows[lows.lastIndex - 1].price

        val isUptrend = higherHighs && higherLows
        val isDowntrend = lowerHighs && lowerLows

        val trend = when {
            isUptrend -> "UPTREND"
            isDowntrend -> "DOWNTREND"
            else -> "RANGE / TRANSITION"
        }

        val support =
            if (lastTwoLows.size == 2)
                makeLine(lastTwoLows[0], lastTwoLows[1])
            else null

        val resistance =
            if (lastTwoHighs.size == 2)
                makeLine(lastTwoHighs[0], lastTwoHighs[1])
            else null

        val trendOrigin = when {
            isUptrend -> lows.firstOrNull()?.price
            isDowntrend -> highs.firstOrNull()?.price
            else -> null
        }

        // -------------------------------------------------
        // STEP 2: BUYING AND SELLING PRESSURE
        // Both sides are calculated from every candle.
        // -------------------------------------------------

        var buyingTotal = 0.0
        var sellingTotal = 0.0
        var candleCount = 0

        val calculationStart = when {
            isUptrend -> lows.firstOrNull()?.index ?: 0
            isDowntrend -> highs.firstOrNull()?.index ?: 0
            else -> max(0, candles.size - 100)
        }

        candles.drop(calculationStart).forEach { candle ->

            val range = max(
                1e-9,
                candle.high - candle.low
            )

            val body = abs(
                candle.close - candle.open
            )

            val upperWick = max(
                0.0,
                candle.high - max(candle.open, candle.close)
            )

            val lowerWick = max(
                0.0,
                min(candle.open, candle.close) - candle.low
            )

            val buyerControl =
                if (candle.close >= candle.open)
                    body + lowerWick
                else
                    lowerWick

            val sellerControl =
                if (candle.close < candle.open)
                    body + upperWick
                else
                    upperWick

            buyingTotal += buyerControl / range
            sellingTotal += sellerControl / range

            candleCount++
        }

        val buyingPressure =
            if (candleCount > 0)
                buyingTotal / candleCount
            else 0.0

        val sellingPressure =
            if (candleCount > 0)
                sellingTotal / candleCount
            else 0.0

        val pressure = PulsePressure(
            buying = buyingPressure,
            selling = sellingPressure,
            buyingGrade = grade(buyingPressure),
            sellingGrade = grade(sellingPressure)
        )

        // -------------------------------------------------
        // STEP 3: SUPPORT / RESISTANCE LINE MOVEMENT
        // -------------------------------------------------

        val lastIndex = candles.lastIndex

        val supportNow =
            support?.at(lastIndex)

        val resistanceNow =
            resistance?.at(lastIndex)

        val supportBefore =
            support?.at(max(0, lastIndex - 8))

        val resistanceBefore =
            resistance?.at(max(0, lastIndex - 8))

        val supportShift =
            if (supportNow != null && supportBefore != null)
                supportNow - supportBefore
            else 0.0

        val resistanceShift =
            if (resistanceNow != null && resistanceBefore != null)
                resistanceNow - resistanceBefore
            else 0.0

        val bearishSignal =
            isUptrend &&
                (supportShift < 0 || resistanceShift < 0)

        val bearishConfirmation =
            isUptrend &&
                supportShift < 0 &&
                resistanceShift < 0

        val bullishSignal =
            isDowntrend &&
                (supportShift > 0 || resistanceShift > 0)

        val bullishConfirmation =
            isDowntrend &&
                supportShift > 0 &&
                resistanceShift > 0

        val signal = when {
            bearishSignal -> "BEARISH PATTERN SIGNAL"
            bullishSignal -> "BULLISH PATTERN SIGNAL"
            else -> "NO OPPOSITE PATTERN SIGNAL"
        }

        val confirmation = when {
            bearishConfirmation ->
                "BEARISH PATTERN CONFIRMATION"

            bullishConfirmation ->
                "BULLISH PATTERN CONFIRMATION"

            else -> "NO CONFIRMATION"
        }

        // -------------------------------------------------
        // STEP 4: SIX SCENARIOS
        // -------------------------------------------------

        val gapNow =
            if (supportNow != null && resistanceNow != null)
                resistanceNow - supportNow
            else 0.0

        val gapBefore =
            if (supportBefore != null && resistanceBefore != null)
                resistanceBefore - supportBefore
            else gapNow

        val gapChange = gapNow - gapBefore

        val price = candles.last().close

        val pricePosition =
            if (gapNow > 0 &&
                supportNow != null &&
                resistanceNow != null
            ) {
                (price - supportNow) / gapNow
            } else 0.5

        val converging =
            gapNow > 0 &&
                gapChange < -abs(gapBefore) * 0.025

        val diverging =
            gapNow > 0 &&
                gapChange > abs(gapBefore) * 0.025

        val nearApex =
            converging &&
                (pricePosition < 0.18 ||
                    pricePosition > 0.82)

        val repeatedResistance =
            resistanceNow != null &&
                candles.takeLast(12).count {
                    abs(it.high - resistanceNow) <
                        max(0.001, gapNow * 0.12)
                } >= 3

        val repeatedSupport =
            supportNow != null &&
                candles.takeLast(12).count {
                    abs(it.low - supportNow) <
                        max(0.001, gapNow * 0.12)
                } >= 3

        val recentCandles = candles.takeLast(8)

        val followsSupport =
            isUptrend &&
                support != null &&
                recentCandles.withIndex().count { (index, candle) ->
                    abs(
                        candle.low -
                            support.at(
                                candles.size -
                                    recentCandles.size +
                                    index
                            )
                    ) < max(1e-9, gapNow * 0.15)
                } >= 3

        val followsResistance =
            isDowntrend &&
                resistance != null &&
                recentCandles.withIndex().count { (index, candle) ->
                    abs(
                        candle.high -
                            resistance.at(
                                candles.size -
                                    recentCandles.size +
                                    index
                            )
                    ) < max(1e-9, gapNow * 0.15)
                } >= 3

        val channel =
            support != null &&
                resistance != null &&
                abs(support.slope - resistance.slope) <
                    max(1e-9, abs(support.slope) * 0.25) &&
                abs(gapChange) <
                    abs(gapBefore) * 0.025

        val scenarioNumber = when {
            nearApex -> 2
            converging -> 3
            diverging -> 4
            channel -> 1
            (isUptrend && repeatedResistance) ||
                (isDowntrend && repeatedSupport) -> 5
            (followsSupport &&
                pressure.buyingGrade == "Weak") ||
                (followsResistance &&
                    pressure.sellingGrade == "Weak") -> 6
            else -> 0
        }

        val scenarioName = when (scenarioNumber) {
            1 -> "CHANNEL"
            2 -> "TRIANGLE — NEAR APEX"
            3 -> "TRIANGLE — MIDDLE"
            4 -> "DIVERGING TREND LINES"
            5 -> "REPEATED OUTER-LINE TEST"
            6 -> "ONE-LINE FOLLOW / REVERSAL WATCH"
            else -> "UNCLASSIFIED STRUCTURE"
        }

        val scenarioDetail = when (scenarioNumber) {
            1 ->
                "Parallel boundaries; opposite boundary is a candidate objective."

            2 ->
                "Converging lines with price near the apex; wait for signal and confirmation."

            3 ->
                "Converging lines away from apex; monitor breakout or breakdown."

            4 ->
                "Trendline separation is expanding; combine with pressure and confirmation."

            5 ->
                "Repeated tests near one outer line; opposite boundary is a candidate target."

            6 ->
                "Price follows one trendline; weak pressure may warn of a reversal toward origin."

            else ->
                "Current structure does not meet the provisional scenario rules."
        }

        // -------------------------------------------------
        // VOLUME CONTEXT
        // -------------------------------------------------

        val previousVolumes =
            candles.takeLast(21)
                .dropLast(1)
                .map { it.volume }

        val averageVolume =
            previousVolumes.average()
                .takeIf { it > 0.0 } ?: 0.0

        val volumeRatio =
            if (averageVolume > 0.0)
                candles.last().volume / averageVolume
            else 0.0

        val volumeContext =
            "Latest volume ${"%.2f".format(volumeRatio)}x " +
                "20-candle average. Review important pivot and nearby " +
                "4–5 candles. Volume alone is not confirmation."

        // -------------------------------------------------
        // FAILED FIRST SIGNAL WATCH
        // -------------------------------------------------

        val failedFirstSignal = when {
            isUptrend &&
                pressure.buyingGrade == "Weak" &&
                lows.size >= 2 &&
                lows.last().price <
                lows[lows.lastIndex - 1].price ->

                "Possible failed first bearish signal. " +
                    "Wait for a later bearish signal and confirmation."

            isDowntrend &&
                pressure.sellingGrade == "Weak" &&
                highs.size >= 2 &&
                highs.last().price >
                highs[highs.lastIndex - 1].price ->

                "Possible failed first bullish signal. " +
                    "Wait for a later bullish signal and confirmation."

            else ->
                "No failed-first-signal sequence identified."
        }

        // -------------------------------------------------
        // ENTRY CLASSIFICATION
        // -------------------------------------------------

        val confirmedBuy =
            bullishConfirmation &&
                pressure.sellingGrade == "Weak"

        val confirmedSell =
            bearishConfirmation &&
                pressure.buyingGrade == "Weak"

        val earlyBuy =
            isDowntrend &&
                pressure.sellingGrade == "Weak" &&
                scenarioNumber in 2..3 &&
                bullishSignal

        val earlySell =
            isUptrend &&
                pressure.buyingGrade == "Weak" &&
                scenarioNumber in 2..3 &&
                bearishSignal

        val entryType = when {
            confirmedBuy -> "CONFIRMED BUY"
            confirmedSell -> "CONFIRMED SELL"
            earlyBuy -> "EARLY BUY (HIGHER RISK)"
            earlySell -> "EARLY SELL (HIGHER RISK)"
            else -> "WAIT"
        }

        val entry =
            if (entryType == "WAIT") null
            else price

        // -------------------------------------------------
        // STOP LOSS
        // -------------------------------------------------

        val averageRange =
            candles.takeLast(14)
                .map { it.high - it.low }
                .average()

        val stopLoss = when {
            entryType.contains("BUY") ->
                (lows.lastOrNull()?.price
                    ?: candles.last().low) -
                    averageRange * 0.1

            entryType.contains("SELL") ->
                (highs.lastOrNull()?.price
                    ?: candles.last().high) +
                    averageRange * 0.1

            else -> null
        }

        // -------------------------------------------------
        // TARGET
        // -------------------------------------------------

        val target = when {
            entryType.contains("BUY") &&
                scenarioNumber == 5 ->
                resistanceNow

            entryType.contains("SELL") &&
                scenarioNumber == 5 ->
                supportNow

            scenarioNumber == 6 ->
                trendOrigin

            entryType.contains("BUY") ->
                resistanceNow ?: highs.lastOrNull()?.price

            entryType.contains("SELL") ->
                supportNow ?: lows.lastOrNull()?.price

            else -> null
        }

        // -------------------------------------------------
        // TRIANGLE APEX DISTANCE
        // -------------------------------------------------

        val apexDistance =
            if (converging &&
                support != null &&
                resistance != null
            ) {
                max(
                    0,
                    (
                        gapNow /
                            (
                                abs(support.slope) +
                                    abs(resistance.slope)
                                ).coerceAtLeast(1e-9)
                        ).toInt()
                )
            } else null

        // -------------------------------------------------
        // RESULT NOTES
        // -------------------------------------------------

        val notes = listOf(
            "Step 1: $trend. Swings require three candles on each side.",
            "Step 2: Buying ${"%.3f".format(buyingPressure)} " +
                "(${pressure.buyingGrade}); Selling " +
                "${"%.3f".format(sellingPressure)} " +
                "(${pressure.sellingGrade}).",
            "Step 3: $signal; $confirmation.",
            "Step 4: $scenarioName — $scenarioDetail",
            "Pressure grades and geometric tolerances are provisional.",
            "Volume is contextual evidence, not standalone confirmation.",
            "Trailing stop is not persisted by this stateless analysis."
        )

        return PulseResult(
            trend = trend,
            trendOrigin = trendOrigin,
            pressure = pressure,
            scenarioNumber = scenarioNumber,
            scenarioName = scenarioName,
            scenarioDetail = scenarioDetail,
            support = support,
            resistance = resistance,
            apexDistance = apexDistance,
            patternSignal = signal,
            patternConfirmation = confirmation,
            entryType = entryType,
            entry = entry,
            stopLoss = stopLoss,
            target = target,
            volumeContext = volumeContext,
            failedFirstSignal = failedFirstSignal,
            trailingStop = null,
            notes = notes
        )
    }
}
