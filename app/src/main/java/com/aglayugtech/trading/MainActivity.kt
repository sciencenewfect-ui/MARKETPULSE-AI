package com.aglayugtech.trading

import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val ADMIN_UID = "633wZSCp4rYXP9hcPtn3rAZsoiL2"
private const val COINSWITCH_URL =
    "https://coinswitch.co/pro/signup?code=ZUBQFCc"

data class Candle(
    val time: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double,
    // False while Binance is still updating the current interval candle.
    val isClosed: Boolean = true
)

/** Ordered live-price observations for the separate Rule 3 interaction layer. */
data class Rule3PricePath(
    val candleTime: Long,
    val firstPrice: Double,
    val lastPrice: Double,
    val high: Double,
    val low: Double,
    val firstObservedDirection: String,
    val movedAboveOpen: Boolean,
    val movedBelowOpen: Boolean,
    val observationCount: Int,
    // Ordered Binance trade prices are retained so Rule 3 can distinguish
    // above-then-below from below-then-above inside the same candle.
    val priceSequence: MutableList<Double> = mutableListOf(),
    val tradeTimes: MutableList<Long> = mutableListOf(),
    val streamConnectedAt: Long
)

/**
 * Captures individual trade events' intrabar path independently from the closed-candle
 * Rule 1 and Rule 2 engines. It records data only; it does not alter S/R.
 */
data class Rule3ConfirmedSwing(
    val candleTime: Long,
    val price: Double,
    val high: Boolean
)

/** Keeps confirmed Rule 3 levels after their short-lived raw tick paths expire. */
class Rule3ConfirmedSwingStore {
    private val events = mutableMapOf<String, MutableList<Rule3ConfirmedSwing>>()

    @Synchronized
    fun merge(symbol: String, timeframe: String, incoming: List<Rule3ConfirmedSwing>) {
        val key = "$symbol|$timeframe"
        val stored = events.getOrPut(key) { mutableListOf() }
        incoming.forEach { candidate ->
            if (stored.none {
                    it.candleTime == candidate.candleTime &&
                        it.high == candidate.high && it.price == candidate.price
                }) stored += candidate
        }
        stored.sortBy { it.candleTime }
        if (stored.size > 1_000) stored.subList(0, stored.size - 1_000).clear()
    }

    @Synchronized
    fun snapshot(symbol: String, timeframe: String): List<Rule3ConfirmedSwing> =
        events["$symbol|$timeframe"]?.toList().orEmpty()
}

class Rule3LivePricePathTracker {
    private val paths = mutableMapOf<String, Rule3PricePath>()

    @Synchronized
    fun record(
        symbol: String,
        timeframe: String,
        candleTime: Long,
        candleOpen: Double,
        price: Double,
        tradeTime: Long,
        streamConnectedAt: Long
    ): Rule3PricePath {
        val key = "$symbol|$timeframe|$candleTime"
        val previous = paths[key]
        val firstObservedDirection = previous?.firstObservedDirection ?: when {
            price > candleOpen -> "UP_FIRST"
            price < candleOpen -> "DOWN_FIRST"
            else -> "UNDECIDED"
        }
        val updated = if (previous == null) {
            Rule3PricePath(
                candleTime, price, price,
                max(price, candleOpen), min(price, candleOpen),
                firstObservedDirection, price > candleOpen, price < candleOpen, 1,
                mutableListOf(price), mutableListOf(tradeTime), streamConnectedAt
            )
        } else {
            previous.copy(
                lastPrice = price,
                high = max(previous.high, price),
                low = min(previous.low, price),
                movedAboveOpen = previous.movedAboveOpen || price > candleOpen,
                movedBelowOpen = previous.movedBelowOpen || price < candleOpen,
                observationCount = previous.observationCount + 1,
                priceSequence = previous.priceSequence.apply {
                    add(price)
                    if (size > MAX_PRICE_OBSERVATIONS_PER_CANDLE) removeAt(0)
                },
                tradeTimes = previous.tradeTimes.apply {
                    add(tradeTime)
                    if (size > MAX_PRICE_OBSERVATIONS_PER_CANDLE) removeAt(0)
                },
                streamConnectedAt = max(previous.streamConnectedAt, streamConnectedAt)
            )
        }
        paths[key] = updated

        val prefix = "$symbol|$timeframe|"
        paths.keys.filter { it.startsWith(prefix) }
            .sortedBy { it.substringAfterLast("|").toLongOrNull() ?: 0L }
            .dropLast(20)
            .forEach(paths::remove)
        return updated
    }

    @Synchronized
    fun snapshot(symbol: String, timeframe: String, candleTime: Long): Rule3PricePath? =
        paths["$symbol|$timeframe|$candleTime"]?.let {
            it.copy(priceSequence = it.priceSequence.toMutableList(), tradeTimes = it.tradeTimes.toMutableList())
        }

    @Synchronized
    fun snapshots(symbol: String, timeframe: String): List<Rule3PricePath> {
        val prefix = "$symbol|$timeframe|"
        return paths.filterKeys { it.startsWith(prefix) }.values.sortedBy { it.candleTime }
            .map { it.copy(priceSequence = it.priceSequence.toMutableList(), tradeTimes = it.tradeTimes.toMutableList()) }
    }

    companion object {
        // Bound memory even during unusually active market candles.
        private const val MAX_PRICE_OBSERVATIONS_PER_CANDLE = 10_000
    }
}

/** Merge REST history with websocket updates; live candle wins for matching open time. */
private fun mergeCandleLists(
    history: List<Candle>,
    live: List<Candle>,
    limit: Int = 1000
): List<Candle> {
    return (history + live)
        .groupBy { it.time }
        .map { (_, versions) -> versions.last() }
        .sortedBy { it.time }
        .takeLast(limit)
}

/**
 * Canonical active-trend slice shared by analytics and dashboard.
 * Uses exchange candle-open timestamps, not chart indexes or visible/zoomed bars.
 */
private fun activeClosedCandlesFromOrigin(
    candles: List<Candle>,
    originTime: Long?
): List<Candle> {
    if (originTime == null) return emptyList()
    return candles.asSequence()
        .filter { it.time >= originTime && it.isClosed }
        .distinctBy { it.time }
        .sortedBy { it.time }
        .toList()
}

enum class PressureStrength {
    WEAK, MEDIUM, STRONG
}

private fun classifyPressure(value: Double): PressureStrength = when {
    value >= 90.0 -> PressureStrength.STRONG      // 90–100%
    value >= 70.0 -> PressureStrength.MEDIUM      // 70–89%
    else -> PressureStrength.WEAK                 // 0–69%
}

private fun PressureStrength.displayName(): String = when (this) {
    PressureStrength.WEAK -> "WEAK"
    PressureStrength.MEDIUM -> "MEDIUM"
    PressureStrength.STRONG -> "STRONG"
}

data class TrendOrigin(
    val direction: String,
    val candleIndex: Int,
    val price: Double
)

data class Step12Analysis(
    val trend: String,
    val trendState: String,
    val trendStartIndex: Int?,
    // Stable exchange timestamp for the actual origin candle.
    val trendStartTime: Long? = null,
    val trendStartLevel: Double?,
    val historicalOrigins: List<TrendOrigin>,
    val supportLevel: Double?,
    val resistanceLevel: Double?,
    val buyingPercent: Double,
    val sellingPercent: Double,
    val buyingSignal: String,
    val sellingSignal: String,
    val dominantSide: String,
    val pressure: String,
    // Legacy BSL/SSL aliases retained for downstream compatibility.
    val bsl: Double?,
    val ssl: Double?,
    val analyzedCandles: Int,
    val message: String,
    // Step 1 diagnostics: expose the exact structure references used by the engine.
    val debugReferenceHigh: String = "—",
    val debugReferenceLow: String = "—",
    val debugCandidateHigh: String = "—",
    val debugCandidateLow: String = "—",
    val debugReversalStatus: String = "WAITING",
    // Confirmed pivots at/after the current trend origin; historical pivots remain available separately.
    val activeSwingIndices: List<Int> = emptyList(),
    // Latest confirmed wick pivot drives the bright yellow structure reference line.
    // This is deliberately separate from trendStartLevel (the immutable trend origin).
    val latestConfirmedSwingLevel: Double? = null,
    val latestConfirmedSwingIsHigh: Boolean? = null,
    val latestConfirmedSwingIndex: Int? = null,
    // A closed candle crossed the active trend-origin invalidation level.
    // This does not itself confirm the opposite trend.
    val trendInvalidated: Boolean = false,
    // Candle-colour pressure matrix, all calculated over the same active-trend slice.
    val greenBuyingPercent: Double = 0.0,
    val greenSellingPercent: Double = 0.0,
    val redBuyingPercent: Double = 0.0,
    val redSellingPercent: Double = 0.0,
    // Keep the two rule streams independently inspectable; indices identify
    // which rule supplied the newest confirmed level on each side.
    val rule1SupportLevel: Double? = null,
    val rule1SupportIndex: Int? = null,
    val rule1ResistanceLevel: Double? = null,
    val rule1ResistanceIndex: Int? = null,
    val rule2SupportLevel: Double? = null,
    val rule2SupportIndex: Int? = null,
    val rule2ResistanceLevel: Double? = null,
    val rule2ResistanceIndex: Int? = null,
    // Rule 3 is an additive stream; Rule 1 and Rule 2 outputs remain untouched.
    val rule3SupportLevel: Double? = null,
    val rule3SupportIndex: Int? = null,
    val rule3ResistanceLevel: Double? = null,
    val rule3ResistanceIndex: Int? = null
) {
    // Structure/trade engines use the newest confirmed level across the three
    // separately retained rule streams, never an untracked legacy pivot value.
    val confirmedSupportForStructure: Double?
        get() = listOfNotNull(
            rule1SupportIndex?.let { it to rule1SupportLevel },
            rule2SupportIndex?.let { it to rule2SupportLevel },
            rule3SupportIndex?.let { it to rule3SupportLevel }
        ).maxByOrNull { it.first }?.second

    val confirmedResistanceForStructure: Double?
        get() = listOfNotNull(
            rule1ResistanceIndex?.let { it to rule1ResistanceLevel },
            rule2ResistanceIndex?.let { it to rule2ResistanceLevel },
            rule3ResistanceIndex?.let { it to rule3ResistanceLevel }
        ).maxByOrNull { it.first }?.second
}

data class Step12Swing(
    val index: Int,
    val price: Double,
    val high: Boolean,
    val sourceRule: String = "RULE_1",
    // True only when a Rule 2 full-engulfing candle has a full High-Low
    // range greater than the immediately preceding fully closed candle.
    val largeEngulfing: Boolean = false
)

private data class StructurePlotPoint(
    val index: Int,
    val point: Offset,
    val active: Boolean,
    val high: Boolean,
    val label: String
)

/** Separate Rule 3 interaction-candle detector. It consumes only closed candles and
 * ordered live trade observations; Rule 1 / Rule 2 calculations are not modified. */
private fun confirmedRule3InteractionSwings(
    candles: List<Candle>,
    paths: List<Rule3PricePath>,
    trend: String
): List<Rule3ConfirmedSwing> {
    if (trend != "UPTREND" && trend != "DOWNTREND") return emptyList()
    val pathByTime = paths.associateBy { it.candleTime }
    // Rule 3 starts only from an already confirmed pivot candle. Its own logic
    // remains separate and never changes how that original pivot was confirmed.
    val confirmedBasePivots = MarketPulseStep12Engine.confirmedSwingsForChart(candles)
    val closed = candles.mapIndexedNotNull { index, candle ->
        if (candle.isClosed) index to candle else null
    }
    val result = mutableListOf<Rule3ConfirmedSwing>()

    fun firstIndex(sequence: List<Double>, predicate: (Double) -> Boolean): Int =
        sequence.indexOfFirst(predicate)

    for (position in 1 until closed.size) {
        val interaction = closed[position].second
        val (pivotIndex, pivot) = closed[position - 1]
        val requiredPivotSideIsHigh = trend == "UPTREND"
        if (confirmedBasePivots.none { it.index == pivotIndex && it.high == requiredPivotSideIsHigh }) continue
        val path = pathByTime[interaction.time] ?: continue
        val prices = path.priceSequence
        val firstTradeTime = path.tradeTimes.firstOrNull() ?: continue
        // The trade socket must have been connected before the candle opened;
        // reconnecting mid-candle invalidates that candle's path for Rule 3.
        if (path.streamConnectedAt > interaction.time || firstTradeTime < interaction.time) continue
        if (prices.size < 2) continue

        if (trend == "UPTREND") {
            if (pivot.close <= pivot.open || interaction.close >= interaction.open) continue
            val firstAbove = firstIndex(prices) { it > pivot.high }
            val firstBelow = firstIndex(prices) { it < pivot.low }
            val directDownThreshold = if (pivot.low < pivot.open) pivot.low else pivot.open
            val firstBelowOpenOrWick = firstIndex(prices) { it < directDownThreshold }
            val insidePivotBody = interaction.close >= pivot.open && interaction.close <= pivot.close

            // Red interaction candle sweeps above the green pivot high and then
            // closes red: its actual upper wick is the Rule 3 Resistance.
            if (firstAbove >= 0 && interaction.close < interaction.open &&
                interaction.close < pivot.high) {
                result += Rule3ConfirmedSwing(interaction.time, interaction.high, true)
            }
            // Red candle trades below the green pivot low and closes inside the
            // green body or below its low: its actual lower wick is Support.
            if (firstBelow >= 0 && prices.first() >= directDownThreshold &&
                (firstAbove < 0 || firstAbove < firstBelow) &&
                (insidePivotBody || interaction.close < pivot.low)) {
                result += Rule3ConfirmedSwing(interaction.time, interaction.low, false)
            }
            // Direct downside rejection: the green pivot's close becomes Resistance.
            if (prices.first() < directDownThreshold && firstBelowOpenOrWick == 0 &&
                interaction.close < interaction.open) {
                result += Rule3ConfirmedSwing(pivot.time, pivot.close, true)
            }
        } else {
            if (pivot.close >= pivot.open || interaction.close <= interaction.open) continue
            val firstBelow = firstIndex(prices) { it < pivot.low }
            val firstAbove = firstIndex(prices) { it > pivot.high }
            val directUpThreshold = if (pivot.high > pivot.open) pivot.high else pivot.open
            val firstAboveOpenOrWick = firstIndex(prices) { it > directUpThreshold }
            val bodyLow = pivot.close
            val bodyHigh = pivot.open
            val insidePivotBody = interaction.close >= bodyLow && interaction.close <= bodyHigh

            // Green interaction candle sweeps below the red pivot low and then
            // closes green: its actual lower wick is the Rule 3 Support.
            if (firstBelow >= 0 && interaction.close > interaction.open &&
                interaction.close > pivot.low) {
                result += Rule3ConfirmedSwing(interaction.time, interaction.low, false)
            }
            // Green candle trades above the red pivot high and closes in its body
            // or above its high: its actual upper wick is Resistance.
            if (firstAbove >= 0 && prices.first() <= directUpThreshold &&
                (firstBelow < 0 || firstBelow < firstAbove) &&
                (insidePivotBody || interaction.close > pivot.high)) {
                result += Rule3ConfirmedSwing(interaction.time, interaction.high, true)
            }
            // Direct upside rejection: the red pivot's close becomes Support.
            if (prices.first() > directUpThreshold && firstAboveOpenOrWick == 0 &&
                interaction.close > interaction.open) {
                result += Rule3ConfirmedSwing(pivot.time, pivot.close, false)
            }
        }
    }
    return result.distinctBy { Triple(it.candleTime, it.high, it.price) }
        .sortedBy { it.candleTime }
}


/**
 * Automatic descending-triangle detector.
 *
 * A triangle is accepted only when:
 * 1) the two latest confirmed support pivots are descending (lower lows),
 * 2) the two latest confirmed resistance pivots are descending (lower highs),
 * 3) both fitted boundary lines slope downward,
 * 4) the vertical gap between resistance and support is contracting,
 * 5) their projected intersection (apex) lies after the latest pivot.
 *
 * This detector only identifies geometry. It does NOT create a trade signal;
 * breakout, closed reversal-pattern, volume and pressure filters remain separate.
 */
data class TriangleLine(
    val firstIndex: Int,
    val firstPrice: Double,
    val secondIndex: Int,
    val secondPrice: Double
) {
    fun priceAt(index: Double): Double {
        val dx = (secondIndex - firstIndex).toDouble()
        if (dx == 0.0) return secondPrice
        val slope = (secondPrice - firstPrice) / dx
        return firstPrice + slope * (index - firstIndex)
    }

    fun slopePerCandle(): Double {
        val dx = (secondIndex - firstIndex).toDouble()
        return if (dx == 0.0) 0.0 else (secondPrice - firstPrice) / dx
    }
}

data class DescendingTriangleResult(
    val detected: Boolean,
    val supportLine: TriangleLine? = null,
    val resistanceLine: TriangleLine? = null,
    val apexIndex: Double? = null,
    val reason: String
)

object MarketPulseTriangleEngine {
    fun detect(
        candles: List<Candle>,
        confirmedPivots: List<Step12Swing>
    ): DescendingTriangleResult {
        val closed = candles.withIndex().filter { it.value.isClosed }
        if (closed.size < 5) return wait("Not enough closed candles")

        val validPivots = confirmedPivots
            .filter { it.index in candles.indices && candles[it.index].isClosed }
            .distinctBy { "${it.index}:${it.high}" }
            .sortedBy { it.index }

        val lows = validPivots.filter { !it.high }.takeLast(2)
        val highs = validPivots.filter { it.high }.takeLast(2)
        if (lows.size < 2 || highs.size < 2) {
            return wait("Need two confirmed support lows and two confirmed resistance highs")
        }

        val s1 = lows[0]
        val s2 = lows[1]
        val r1 = highs[0]
        val r2 = highs[1]

        if (s2.index <= s1.index || r2.index <= r1.index) {
            return wait("Pivot order is invalid")
        }
        if (s2.price >= s1.price) {
            return wait("Support has not shifted downward: lower-low sequence missing")
        }
        if (r2.price >= r1.price) {
            return wait("Resistance has not shifted downward: lower-high sequence missing")
        }

        val support = TriangleLine(s1.index, s1.price, s2.index, s2.price)
        val resistance = TriangleLine(r1.index, r1.price, r2.index, r2.price)
        val supportSlope = support.slopePerCandle()
        val resistanceSlope = resistance.slopePerCandle()

        if (supportSlope >= 0.0 || resistanceSlope >= 0.0) {
            return wait("Both boundaries must slope downward")
        }
        if (resistanceSlope >= supportSlope) {
            return wait("Boundaries are not converging; resistance must descend faster than support")
        }

        val latestIndex = maxOf(s2.index, r2.index)
        val currentGap = resistance.priceAt(latestIndex.toDouble()) -
            support.priceAt(latestIndex.toDouble())
        if (currentGap <= 0.0) {
            return wait("Triangle boundaries have crossed or have no positive gap")
        }

        val denominator = supportSlope - resistanceSlope
        if (denominator == 0.0) return wait("Parallel boundaries; no apex")
        val apex = (resistance.firstPrice - support.firstPrice +
            resistanceSlope * resistance.firstIndex -
            supportSlope * support.firstIndex) / denominator

        if (!apex.isFinite() || apex <= latestIndex.toDouble()) {
            return wait("Projected apex is not ahead of the latest confirmed pivot")
        }

        return DescendingTriangleResult(
            detected = true,
            supportLine = support,
            resistanceLine = resistance,
            apexIndex = apex,
            reason = "Descending triangle confirmed from two lower lows and two lower highs"
        )
    }

    private fun wait(reason: String) = DescendingTriangleResult(
        detected = false,
        reason = reason
    )
}

object MarketPulseStep12Engine {
    private const val LEFT_BARS = 1
    private const val RIGHT_BARS = 2

    fun detectDescendingTriangle(candles: List<Candle>): DescendingTriangleResult =
        MarketPulseTriangleEngine.detect(candles, confirmedRawSwings(candles))

    // LOCKED TREND-ORIGIN RULE:
    // An UPTREND origin is the actual lowest closed-candle wick between the
    // two confirmed support pivots that complete its structure. A DOWNTREND
    // origin is the actual highest closed-candle wick between its resistance
    // pivots. This is assigned only after the structure has been confirmed.
    private fun confirmedOriginExtreme(
        candles: List<Candle>,
        firstIndex: Int,
        secondIndex: Int,
        findHigh: Boolean
    ): Step12Swing? {
        if (candles.isEmpty()) return null
        val start = minOf(firstIndex, secondIndex).coerceIn(0, candles.lastIndex)
        val end = maxOf(firstIndex, secondIndex).coerceIn(start, candles.lastIndex)
        val index = (start..end)
            .filter { candles[it].isClosed }
            .let { closedIndices ->
                if (findHigh) closedIndices.maxByOrNull { candles[it].high }
                else closedIndices.minByOrNull { candles[it].low }
            } ?: return null
        val candle = candles[index]
        return if (findHigh) {
            Step12Swing(index, candle.high, true, "TREND_ORIGIN")
        } else {
            Step12Swing(index, candle.low, false, "TREND_ORIGIN")
        }
    }

    fun analyze(candles: List<Candle>): Step12Analysis {
        if (candles.size < LEFT_BARS + RIGHT_BARS + 5) {
            return empty("Waiting for enough candles to confirm trend structure")
        }

        // Keep every confirmed pivot for live S/R. The alternating swing
        // sequence is a separate structure stream used only by trend logic.
        val confirmedPivots = confirmedRawSwings(candles)
        val swings = toAlternatingSwings(confirmedPivots)
        val highs = confirmedPivots.filter { it.high }
        val lows = confirmedPivots.filter { !it.high }
        if (highs.size < 2 || lows.size < 2) {
            // S/R are independent of trend classification. Keep whichever side
            // already has a confirmed wick even while HH+HL / LH+LL is pending.
            return empty("Waiting for two confirmed swing highs and lows").copy(
                supportLevel = lows.lastOrNull()?.price,
                resistanceLevel = highs.lastOrNull()?.price,
                ssl = lows.lastOrNull()?.price,
                bsl = highs.lastOrNull()?.price,
                latestConfirmedSwingLevel = confirmedPivots.lastOrNull()?.price,
                latestConfirmedSwingIsHigh = confirmedPivots.lastOrNull()?.high,
                latestConfirmedSwingIndex = confirmedPivots.lastOrNull()?.index,
                rule1SupportLevel = confirmedPivots.lastOrNull { !it.high && it.sourceRule == "RULE_1" }?.price,
                rule1SupportIndex = confirmedPivots.lastOrNull { !it.high && it.sourceRule == "RULE_1" }?.index,
                rule1ResistanceLevel = confirmedPivots.lastOrNull { it.high && it.sourceRule == "RULE_1" }?.price,
                rule1ResistanceIndex = confirmedPivots.lastOrNull { it.high && it.sourceRule == "RULE_1" }?.index,
                rule2SupportLevel = confirmedPivots.lastOrNull { !it.high && it.sourceRule == "RULE_2" }?.price,
                rule2SupportIndex = confirmedPivots.lastOrNull { !it.high && it.sourceRule == "RULE_2" }?.index,
                rule2ResistanceLevel = confirmedPivots.lastOrNull { it.high && it.sourceRule == "RULE_2" }?.price,
                rule2ResistanceIndex = confirmedPivots.lastOrNull { it.high && it.sourceRule == "RULE_2" }?.index
            )
        }

        var direction = ""
        var originIndex = -1
        var originPrice: Double? = null
        val origins = mutableListOf<TrendOrigin>()
        var referenceHigh: Step12Swing? = null
        var referenceLow: Step12Swing? = null
        var candidateHigh: Step12Swing? = null
        var candidateLow: Step12Swing? = null

        val chronological = swings.sortedBy { it.index }
        for (position in chronological.indices) {
            val swing = chronological[position]

            if (direction.isEmpty()) {
                // Initial direction is recognized from the latest four
                // consecutive alternating pivots: exactly two highs/two lows.
                val window = chronological.subList(max(0, position - 3), position + 1)
                if (window.size != 4) continue
                val windowHighs = window.filter { it.high }
                val windowLows = window.filter { !it.high }
                if (windowHighs.size != 2 || windowLows.size != 2) continue

                val oldHigh = windowHighs[0]
                val newHigh = windowHighs[1]
                val oldLow = windowLows[0]
                val newLow = windowLows[1]
                direction = when {
                    newHigh.price > oldHigh.price && newLow.price > oldLow.price -> "UPTREND"
                    newHigh.price < oldHigh.price && newLow.price < oldLow.price -> "DOWNTREND"
                    else -> ""
                }
                if (direction.isNotEmpty()) {
                    referenceHigh = newHigh
                    referenceLow = newLow
                    // Lock the origin to the actual extreme wick between the
                    // confirmed support pair (UPTREND) or resistance pair (DOWNTREND).
                    val origin = if (direction == "UPTREND") {
                        confirmedOriginExtreme(candles, oldLow.index, newLow.index, findHigh = false)
                            ?: listOf(oldLow, newLow).minBy { it.price }
                    } else {
                        confirmedOriginExtreme(candles, oldHigh.index, newHigh.index, findHigh = true)
                            ?: listOf(oldHigh, newHigh).maxBy { it.price }
                    }
                    originIndex = origin.index
                    originPrice = origin.price
                    origins += TrendOrigin(direction, origin.index, origin.price)
                }
                continue
            }

            val baseHigh = referenceHigh ?: continue
            val baseLow = referenceLow ?: continue
            val lockedPairEnd = max(baseHigh.index, baseLow.index)
            if (swing.index <= lockedPairEnd) continue

            // Keep the latest confirmed candidate on each side. Either side
            // may arrive first; no decision is made until both exist.
            if (swing.high) candidateHigh = swing else candidateLow = swing
            val nextHigh = candidateHigh ?: continue
            val nextLow = candidateLow ?: continue
            if (nextHigh.index <= lockedPairEnd || nextLow.index <= lockedPairEnd) continue

            val hh = nextHigh.price > baseHigh.price
            val lh = nextHigh.price < baseHigh.price
            val hl = nextLow.price > baseLow.price
            val ll = nextLow.price < baseLow.price

            val nextDirection = when (direction) {
                "UPTREND" -> when {
                    lh && ll -> "DOWNTREND"
                    hh && hl -> "UPTREND"
                    else -> ""
                }
                "DOWNTREND" -> when {
                    hh && hl -> "UPTREND"
                    lh && ll -> "DOWNTREND"
                    else -> ""
                }
                else -> ""
            }

            if (nextDirection.isNotEmpty()) {
                val reversed = nextDirection != direction
                // Anchor only when direction reverses. The immutable origin is
                // the actual lowest/highest closed-candle wick between the two
                // confirmed support/resistance pivots completing the reversal.
                // Continuation HL/LH pivots must not move this origin.
                if (reversed) {
                    direction = nextDirection
                    val newOrigin = if (direction == "UPTREND") {
                        confirmedOriginExtreme(candles, baseLow.index, nextLow.index, findHigh = false)
                            ?: listOf(baseLow, nextLow).minBy { it.price }
                    } else {
                        confirmedOriginExtreme(candles, baseHigh.index, nextHigh.index, findHigh = true)
                            ?: listOf(baseHigh, nextHigh).maxBy { it.price }
                    }
                    originIndex = newOrigin.index
                    originPrice = newOrigin.price
                    origins += TrendOrigin(direction, newOrigin.index, newOrigin.price)
                }
                referenceHigh = nextHigh
                referenceLow = nextLow
                candidateHigh = null
                candidateLow = null
            }
        }

        // IMPORTANT:
        // Do not independently select the last arbitrary four-swing window as
        // the active trend. That shortcut can anchor a higher-timeframe trend
        // to a recent Lower High / Higher Low instead of the actual swing
        // extreme that preceded the confirmed structure shift.
        //
        // The chronological state machine above is the single source of truth:
        // it confirms HH+HL / LH+LL against the active reference pair and,
        // on a direction change, anchors the new trend to the launch extreme
        // from the pair that caused the confirmed reversal.

        val trend = direction.ifEmpty { "TREND NOT CONFIRMED" }
        val startIndex = if (originIndex >= 0) originIndex else 0
        val startLevel = originPrice
        val activeOriginIndex = startIndex.coerceIn(0, candles.lastIndex)
        val originInvalidated = when (direction) {
            "UPTREND" -> startLevel != null && candles.withIndex().any { (i, candle) ->
                i > activeOriginIndex && candle.isClosed && candle.close < startLevel
            }
            "DOWNTREND" -> startLevel != null && candles.withIndex().any { (i, candle) ->
                i > activeOriginIndex && candle.isClosed && candle.close > startLevel
            }
            else -> false
        }
        val structuralTrendState = when {
            direction.isEmpty() -> "No confirmed trend • waiting for HH+HL or LH+LL"
            candidateHigh == null && candidateLow == null ->
                "Confirmed $direction • waiting for both-level reversal"
            direction == "UPTREND" -> {
                val lh = candidateHigh?.let { it.price < (referenceHigh?.price ?: it.price) } == true
                val ll = candidateLow?.let { it.price < (referenceLow?.price ?: it.price) } == true
                when {
                    lh && ll -> "Bearish LH + LL candidates confirmed"
                    lh -> "Lower High confirmed • waiting for Lower Low (Support Shift)"
                    ll -> "Lower Low confirmed • waiting for Lower High (Resistance Shift)"
                    candidateLow?.let { it.price > (referenceLow?.price ?: it.price) } == true ->
                        "Higher Low confirmed • waiting for Higher High (Resistance Shift)"
                    candidateHigh?.let { it.price > (referenceHigh?.price ?: it.price) } == true ->
                        "Higher High confirmed • waiting for Higher Low (Support Shift)"
                    else -> "UPTREND active • waiting for next confirmed swing"
                }
            }
            else -> {
                val hh = candidateHigh?.let { it.price > (referenceHigh?.price ?: it.price) } == true
                val hl = candidateLow?.let { it.price > (referenceLow?.price ?: it.price) } == true
                val lh = candidateHigh?.let { it.price < (referenceHigh?.price ?: it.price) } == true
                val ll = candidateLow?.let { it.price < (referenceLow?.price ?: it.price) } == true
                when {
                    hh && hl -> "Bullish HL + HH candidates confirmed"
                    hh -> "Higher High confirmed • waiting for Higher Low (Support Shift)"
                    hl -> "Higher Low confirmed • waiting for Higher High (Resistance Shift)"
                    lh -> "Lower High confirmed • waiting for Lower Low (Support Shift)"
                    ll -> "Lower Low confirmed • waiting for Lower High (Resistance Shift)"
                    else -> "DOWNTREND active • waiting for next confirmed swing"
                }
            }
        }

        val trendState = if (originInvalidated) {
            "$direction INVALIDATED • WAITING FOR STRUCTURAL REVERSAL CONFIRMATION (LH + LL / HH + HL)"
        } else {
            structuralTrendState
        }

        // Step 2 must describe ONLY the currently active confirmed trend.
        // Never keep counting candles from the first historical trend origin.
        // The active origin index is timeframe-local and advances only when a
        // new opposite trend is confirmed by the HH+HL / LH+LL structure rule.
        val pressureStart = startIndex.coerceIn(0, candles.lastIndex)
        val activeOriginTime = candles[pressureStart].time
        val pressureCandles = activeClosedCandlesFromOrigin(candles, activeOriginTime)
        // All pressure views use exactly the same active-trend candle slice.
        // Green group: calculate BUY and SELL contributions from green candles.
        // Red group: calculate BUY and SELL contributions from red candles.
        // Overall: combine the underlying candle activities from BOTH groups;
        // BUY + SELL therefore equals 100% (apart from display rounding).
        val totalPressure = calculatePressureAverages(pressureCandles)
        val greenPressure = calculatePressureAverages(
            pressureCandles.filter { it.close > it.open }
        )
        val redPressure = calculatePressureAverages(
            pressureCandles.filter { it.close < it.open }
        )
        val pressure = totalPressure
        val activeTrendPressurePercent = when (direction) {
            "UPTREND" -> pressure.first
            "DOWNTREND" -> pressure.second
            else -> 0.0
        }
        val activeTrendPressureName = if (activeTrendPressurePercent <= 69.0) "WEAK" else classifyPressure(activeTrendPressurePercent).displayName()
        val pressureText = when (direction) {
            "UPTREND" -> "$activeTrendPressureName BUYING PRESSURE (GREEN CANDLES)"
            "DOWNTREND" -> "$activeTrendPressureName SELLING PRESSURE (RED CANDLES)"
            else -> "Not classified"
        }

        // Chart S/R must follow the confirmed alternating structure stream,
        // not every raw Rule 1 / Rule 2 candidate emitted during pattern scanning.
        // Raw pivots remain available below for rule diagnostics, but they must
        // not independently move the primary chart Support/Resistance lines.
        val support = swings.lastOrNull { !it.high }?.price
        val resistance = swings.lastOrNull { it.high }?.price

        val dominant = when {
            pressure.first > pressure.second -> "BUYERS"
            pressure.second > pressure.first -> "SELLERS"
            else -> "BALANCED"
        }
        return Step12Analysis(
            trend = trend,
            trendState = trendState,
            trendStartIndex = if (originIndex >= 0) originIndex else null,
            trendStartTime = if (originIndex >= 0) candles[originIndex].time else null,
            trendStartLevel = startLevel,
            historicalOrigins = origins.distinctBy { Triple(it.direction, it.candleIndex, it.price) },
            supportLevel = support,
            resistanceLevel = resistance,
            buyingPercent = pressure.first,
            sellingPercent = pressure.second,
            buyingSignal = classifyPressure(pressure.first).displayName(),
            sellingSignal = classifyPressure(pressure.second).displayName(),
            dominantSide = dominant,
            pressure = pressureText,
            bsl = resistance,
            ssl = support,
            analyzedCandles = pressure.third,
            message = "Pressure averages use candles from the confirmed trend origin to the latest selected-timeframe candle. The live candle is provisional until it closes.",
            debugReferenceHigh = referenceHigh?.let { "${String.format(Locale.US, "%.4f", it.price)} • candle ${it.index + 1}" } ?: "—",
            debugReferenceLow = referenceLow?.let { "${String.format(Locale.US, "%.4f", it.price)} • candle ${it.index + 1}" } ?: "—",
            debugCandidateHigh = candidateHigh?.let { "${String.format(Locale.US, "%.4f", it.price)} • candle ${it.index + 1}" } ?: "—",
            debugCandidateLow = candidateLow?.let { "${String.format(Locale.US, "%.4f", it.price)} • candle ${it.index + 1}" } ?: "—",
            debugReversalStatus = when {
                direction.isEmpty() -> "WAITING FOR INITIAL CONFIRMED HH+HL / LH+LL"
                direction == "UPTREND" -> when {
                    candidateHigh?.let { referenceHigh != null && it.price < referenceHigh.price } == true &&
                        candidateLow?.let { referenceLow != null && it.price < referenceLow.price } == true -> "BEARISH LH+LL CONFIRMED"
                    candidateHigh?.let { referenceHigh != null && it.price < referenceHigh.price } == true -> "WAITING FOR LOWER LOW (SUPPORT SHIFT)"
                    candidateLow?.let { referenceLow != null && it.price < referenceLow.price } == true -> "WAITING FOR LOWER HIGH (RESISTANCE SHIFT)"
                    candidateHigh != null || candidateLow != null -> "CANDIDATE PRESENT • NO COMPLETE BEARISH SHIFT"
                    else -> "UPTREND ACTIVE • NO REVERSAL CANDIDATE"
                }
                else -> when {
                    candidateHigh?.let { referenceHigh != null && it.price > referenceHigh.price } == true &&
                        candidateLow?.let { referenceLow != null && it.price > referenceLow.price } == true -> "BULLISH HL+HH CONFIRMED"
                    candidateHigh?.let { referenceHigh != null && it.price > referenceHigh.price } == true -> "WAITING FOR HIGHER LOW (SUPPORT SHIFT)"
                    candidateLow?.let { referenceLow != null && it.price > referenceLow.price } == true -> "WAITING FOR HIGHER HIGH (RESISTANCE SHIFT)"
                    candidateHigh != null || candidateLow != null -> "CANDIDATE PRESENT • NO COMPLETE BULLISH SHIFT"
                    else -> "DOWNTREND ACTIVE • NO REVERSAL CANDIDATE"
                }
            },
            activeSwingIndices = if (originIndex >= 0) swings.filter { it.index >= originIndex }.map { it.index } else emptyList(),
            rule1SupportLevel = confirmedPivots.lastOrNull { !it.high && it.sourceRule == "RULE_1" }?.price,
            rule1SupportIndex = confirmedPivots.lastOrNull { !it.high && it.sourceRule == "RULE_1" }?.index,
            rule1ResistanceLevel = confirmedPivots.lastOrNull { it.high && it.sourceRule == "RULE_1" }?.price,
            rule1ResistanceIndex = confirmedPivots.lastOrNull { it.high && it.sourceRule == "RULE_1" }?.index,
            rule2SupportLevel = confirmedPivots.lastOrNull { !it.high && it.sourceRule == "RULE_2" }?.price,
            rule2SupportIndex = confirmedPivots.lastOrNull { !it.high && it.sourceRule == "RULE_2" }?.index,
            rule2ResistanceLevel = confirmedPivots.lastOrNull { it.high && it.sourceRule == "RULE_2" }?.price,
            rule2ResistanceIndex = confirmedPivots.lastOrNull { it.high && it.sourceRule == "RULE_2" }?.index,
            latestConfirmedSwingLevel = swings.lastOrNull()?.price,
            latestConfirmedSwingIsHigh = swings.lastOrNull()?.high,
            latestConfirmedSwingIndex = swings.lastOrNull()?.index,
            trendInvalidated = originInvalidated,
            greenBuyingPercent = greenPressure.first,
            greenSellingPercent = greenPressure.second,
            redBuyingPercent = redPressure.first,
            redSellingPercent = redPressure.second
        )
    }

    /** Step 2: unchanged per-candle allocation and arithmetic averaging. */
    private fun calculatePressureAverages(candles: List<Candle>): Triple<Double, Double, Int> {
        var buyingTotal = 0.0
        var sellingTotal = 0.0
        var count = 0
        candles.forEach { candle ->
            val range = (candle.high - candle.low).coerceAtLeast(0.0)
            if (range <= 0.0) return@forEach
            val body = abs(candle.close - candle.open)
            val upperWick = (candle.high - max(candle.open, candle.close)).coerceAtLeast(0.0)
            val lowerWick = (min(candle.open, candle.close) - candle.low).coerceAtLeast(0.0)
            val isGreen = candle.close >= candle.open
            val buyers = if (isGreen) body + lowerWick else lowerWick
            val sellers = if (isGreen) upperWick else body + upperWick
            buyingTotal += (buyers / range) * 100.0
            sellingTotal += (sellers / range) * 100.0
            count++
        }
        val buyingAverage = if (count == 0) 0.0 else (buyingTotal / count).coerceIn(0.0, 100.0)
        val sellingAverage = if (count == 0) 0.0 else (sellingTotal / count).coerceIn(0.0, 100.0)
        return Triple(buyingAverage, sellingAverage, count)
    }

    // The chart's main swing path uses the same alternating, structure-confirmed
    // pivots as the trend engine. Raw Rule 1 / Rule 2 pivots remain available
    // internally for independent rule diagnostics and level confirmation.
    internal fun confirmedSwingsForChart(candles: List<Candle>): List<Step12Swing> =
        confirmedRawSwings(candles)

    private fun confirmedSwings(candles: List<Candle>): List<Step12Swing> =
        toAlternatingSwings(confirmedRawSwings(candles))

    /** All confirmed wick pivots, including internal/lower highs and higher lows.
     *  Do not collapse same-side pivots here: S/R must follow the newest confirmed
     *  high/low even when it is less extreme than the previous one.
     */
    private fun confirmedRawSwings(candles: List<Candle>): List<Step12Swing> {
        val closed = candles.mapIndexedNotNull { index, candle ->
            if (candle.isClosed) index to candle else null
        }
        val raw = mutableListOf<Step12Swing>()
        // Rule 1 compares with exactly ONE previous closed candle. A candidate is
        // evaluated only after TWO fully closed candles exist to its right.
        if (closed.size < LEFT_BARS + RIGHT_BARS + 1) return raw
        for (position in 1 until (closed.size - RIGHT_BARS)) {
            val (index, pivot) = closed[position]
            val previous = closed[position - 1].second
            val next = closed[position + 1].second
            val pivotGreen = pivot.close > pivot.open
            val pivotRed = pivot.close < pivot.open
            val nextGreen = next.close > next.open
            val nextRed = next.close < next.open
            val lowerWick = min(pivot.open, pivot.close) - pivot.low
            val upperWick = pivot.high - max(pivot.open, pivot.close)

            // UP-TREND TOP / RESISTANCE:
            // Green pivot: next red closes below lower wick, or Open if no lower wick.
            // Red pivot: next red closes below lower wick, or Close if no lower wick.
            val topThreshold = when {
                lowerWick > 0.0 -> pivot.low
                pivotGreen -> pivot.open
                pivotRed -> pivot.close
                else -> Double.NaN
            }
            val topConfirmed = pivot.high > previous.high && (pivotGreen || pivotRed) &&
                nextRed && topThreshold.isFinite() && next.close < topThreshold

            // DOWN-TREND BOTTOM / SUPPORT (exact inverse):
            // Red pivot: next green closes above upper wick, or Open if no upper wick.
            // Green pivot: next green closes above upper wick, or Close if no upper wick.
            val bottomThreshold = when {
                upperWick > 0.0 -> pivot.high
                pivotRed -> pivot.open
                pivotGreen -> pivot.close
                else -> Double.NaN
            }
            val bottomConfirmed = pivot.low < previous.low && (pivotGreen || pivotRed) &&
                nextGreen && bottomThreshold.isFinite() && next.close > bottomThreshold
            val following = closed.getOrNull(position + 2)?.second
            val followingGreen = following?.let { it.close > it.open } == true
            val followingRed = following?.let { it.close < it.open } == true

            // Rule 1 bottom: a green pivot-low may also confirm through TWO
            // consecutive green candles; candle two must close above candle one.
            // This is separate from the one-candle wick/open threshold above.
            val twoGreenBottomConfirmed = pivotGreen && nextGreen && followingGreen &&
                following!!.close > next.close

            // Exact inverse at an uptrend top: two consecutive red candles,
            // with candle two closing below candle one.
            val twoRedTopConfirmed = pivotRed && nextRed && followingRed &&
                following!!.close < next.close

            val finalTopConfirmed = topConfirmed ||
                (pivot.high > previous.high && twoRedTopConfirmed)
            val finalBottomConfirmed = bottomConfirmed ||
                (pivot.low < previous.low && twoGreenBottomConfirmed)

            if (finalTopConfirmed) raw += Step12Swing(index, pivot.high, true, "RULE_1")
            if (finalBottomConfirmed) raw += Step12Swing(index, pivot.low, false, "RULE_1")
        }

        // Rule 2: multi-candle full-engulf candidates. Resistance/support sides
        // confirm independently; one side never auto-confirms the other.
        for (patternPosition in 1 until closed.lastIndex) {
            val (patternIndex, pattern) = closed[patternPosition]
            val isRedPattern = pattern.close < pattern.open
            val isGreenPattern = pattern.close > pattern.open
            if (!isRedPattern && !isGreenPattern) continue
            var cursor = patternPosition - 1
            var groupHigh = Double.NEGATIVE_INFINITY
            var groupLow = Double.POSITIVE_INFINITY
            var groupCount = 0
            while (cursor >= 0) {
                val prior = closed[cursor].second
                val opposite = if (isRedPattern) prior.close > prior.open else prior.close < prior.open
                if (!opposite) break
                groupHigh = max(groupHigh, prior.high)
                groupLow = min(groupLow, prior.low)
                groupCount++
                cursor--
            }
            if (groupCount == 0 || pattern.high < groupHigh || pattern.low > groupLow) continue

            // Large-candle classification belongs INSIDE Rule 2: size alone
            // never creates a pivot. Compare the complete High-Low range
            // (upper wick + body + lower wick) with the immediately previous
            // fully closed candle. It must be strictly larger.
            val previousRange = (closed[patternPosition - 1].second.high -
                closed[patternPosition - 1].second.low).coerceAtLeast(0.0)
            val patternRange = (pattern.high - pattern.low).coerceAtLeast(0.0)
            val isLargeEngulfing = patternRange > previousRange

            val bodyLow = min(pattern.open, pattern.close)
            val bodyHigh = max(pattern.open, pattern.close)
            val patternHasLowerWick = min(pattern.open, pattern.close) > pattern.low
            val patternHasUpperWick = max(pattern.open, pattern.close) < pattern.high
            var resistanceConfirmed = false
            var supportConfirmed = false
            var resistancePrice = pattern.high
            var supportPrice = pattern.low
            var resistanceIndex = patternIndex
            var supportIndex = patternIndex
            var swept = false
            var firstRecovery: Candle? = null
            var firstRecoveryPosition = -1
            for (later in patternPosition + 1 until closed.size) {
                val (laterIndex, candle) = closed[later]
                if (isRedPattern) {
                    // The upper-side Resistance candidate is independent from Support.
                    if (!resistanceConfirmed && candle.high >= pattern.high) {
                        resistanceConfirmed = true
                        resistancePrice = pattern.high
                        resistanceIndex = patternIndex
                    }

                    val green = candle.close > candle.open
                    val lowerBreakLevel = if (patternHasLowerWick) pattern.low else pattern.close
                    val upperTradeLevel = if (patternHasUpperWick) pattern.high else pattern.open
                    val closesInRedBody = candle.close >= bodyLow && candle.close <= bodyHigh

                    if (isLargeEngulfing) {
                        // LARGE RED PATTERN AT A DOWNTREND BOTTOM:
                        // One qualifying green recovery candle can confirm Support.
                        // If the first one does not qualify, two consecutive green
                        // candles closing inside the red body may confirm it; candle
                        // two must close above candle one. Keep the actual lowest wick.
                        if (green && closesInRedBody) {
                            if (firstRecovery == null) {
                                firstRecovery = candle
                                firstRecoveryPosition = later
                                supportConfirmed = true
                                supportPrice = min(pattern.low, candle.low)
                                supportIndex = if (candle.low < pattern.low) laterIndex else patternIndex
                            } else if (
                                later == firstRecoveryPosition + 1 &&
                                candle.close > firstRecovery!!.close
                            ) {
                                val firstGreen = firstRecovery!!
                                supportConfirmed = true
                                supportPrice = min(pattern.low, firstGreen.low)
                                supportIndex = if (firstGreen.low < pattern.low) {
                                    closed.firstOrNull { it.second.time == firstGreen.time }?.first
                                        ?: laterIndex
                                } else {
                                    patternIndex
                                }
                            } else {
                                firstRecovery = candle
                                firstRecoveryPosition = later
                            }
                        } else {
                            firstRecovery = null
                            firstRecoveryPosition = -1
                        }
                    } else {
                        // NORMAL RED ENGULFING AT A DOWNTREND BOTTOM:
                        // First price must trade below the red lower wick (or the
                        // red close when no lower wick exists). Then buying must
                        // push the green candle above the red upper wick (or Open
                        // when no upper wick exists). Its close may be above that
                        // level OR back inside the red body. The green candle's
                        // own low wick becomes Support.
                        if (!swept && candle.low < lowerBreakLevel) {
                            swept = true
                        }
                        val recoveredAboveTop = candle.high > upperTradeLevel &&
                            (candle.close > upperTradeLevel || closesInRedBody)
                        if (!supportConfirmed && swept && green && recoveredAboveTop) {
                            supportConfirmed = true
                            supportPrice = candle.low
                            supportIndex = laterIndex
                        }
                    }
                } else {
                    // The lower-side Support candidate is independent from Resistance.
                    if (!supportConfirmed && candle.low <= pattern.low) {
                        supportConfirmed = true
                        supportPrice = pattern.low
                        supportIndex = patternIndex
                    }

                    val red = candle.close < candle.open
                    val upperBreakLevel = if (patternHasUpperWick) pattern.high else pattern.close
                    val lowerTradeLevel = if (patternHasLowerWick) pattern.low else pattern.open
                    val closesInGreenBody = candle.close >= bodyLow && candle.close <= bodyHigh

                    if (isLargeEngulfing) {
                        // LARGE GREEN PATTERN AT AN UPTREND TOP:
                        // One qualifying red recovery candle can confirm Resistance.
                        // If the first one does not qualify, two consecutive red
                        // candles closing inside the green body may confirm it; candle
                        // two must close below candle one. Keep the highest wick.
                        if (red && closesInGreenBody) {
                            if (firstRecovery == null) {
                                firstRecovery = candle
                                firstRecoveryPosition = later
                                resistanceConfirmed = true
                                resistancePrice = max(pattern.high, candle.high)
                                resistanceIndex = if (candle.high > pattern.high) laterIndex else patternIndex
                            } else if (
                                later == firstRecoveryPosition + 1 &&
                                candle.close < firstRecovery!!.close
                            ) {
                                val firstRed = firstRecovery!!
                                resistanceConfirmed = true
                                resistancePrice = max(pattern.high, firstRed.high)
                                resistanceIndex = if (firstRed.high > pattern.high) {
                                    closed.firstOrNull { it.second.time == firstRed.time }?.first
                                        ?: laterIndex
                                } else {
                                    patternIndex
                                }
                            } else {
                                firstRecovery = candle
                                firstRecoveryPosition = later
                            }
                        } else {
                            firstRecovery = null
                            firstRecoveryPosition = -1
                        }
                    } else {
                        // NORMAL GREEN ENGULFING AT AN UPTREND TOP: exact inverse.
                        // First price trades above the green upper wick (or Close
                        // if no upper wick exists); then selling pushes the red
                        // candle below the lower wick (or Open if none). Its close
                        // may be below that level OR inside the green body. The red
                        // candle's own high wick becomes Resistance.
                        if (!swept && candle.high > upperBreakLevel) {
                            swept = true
                        }
                        val recoveredBelowBottom = candle.low < lowerTradeLevel &&
                            (candle.close < lowerTradeLevel || closesInGreenBody)
                        if (!resistanceConfirmed && swept && red && recoveredBelowBottom) {
                            resistanceConfirmed = true
                            resistancePrice = candle.high
                            resistanceIndex = laterIndex
                        }
                    }
                }
            }
            if (isRedPattern) {
                if (resistanceConfirmed) raw += Step12Swing(resistanceIndex, resistancePrice, true, "RULE_2", isLargeEngulfing)
                if (supportConfirmed) raw += Step12Swing(supportIndex, supportPrice, false, "RULE_2", isLargeEngulfing)
            } else {
                if (supportConfirmed) raw += Step12Swing(supportIndex, supportPrice, false, "RULE_2", isLargeEngulfing)
                if (resistanceConfirmed) raw += Step12Swing(resistanceIndex, resistancePrice, true, "RULE_2", isLargeEngulfing)
            }
        }
        // STRICT SEQUENTIAL S/R GATE:
        // Resistance must be the first confirmed level. Only after it exists may
        // Support be accepted; only after Support may the next Resistance be accepted.
        // While waiting for the opposite side, retain only the most extreme
        // confirmed candidate on the current side. Unconfirmed candidates never
        // reach chart/structure consumers.
        val orderedCandidates = raw
            .distinctBy { "${it.index}:${it.high}:${it.sourceRule}" }
            .sortedWith(compareBy<Step12Swing> { it.index }.thenBy { if (it.high) 0 else 1 })
        val sequential = mutableListOf<Step12Swing>()
        var expectedHigh = true // Resistance-first is intentional and locked.
        orderedCandidates.forEach { candidate ->
            val previous = sequential.lastOrNull()
            if (previous == null) {
                if (candidate.high) sequential += candidate
            } else if (candidate.high == expectedHigh) {
                if (candidate.index <= previous.index) return@forEach
                sequential += candidate
                expectedHigh = !expectedHigh
            } else if (candidate.high == previous.high && candidate.index > previous.index) {
                val moreExtreme = if (candidate.high) candidate.price > previous.price
                    else candidate.price < previous.price
                if (moreExtreme) sequential[sequential.lastIndex] = candidate
            }
        }
        return sequential
    }

    /** Trend structure alternates highs/lows and keeps the more extreme same-side pivot. */
    private fun toAlternatingSwings(raw: List<Step12Swing>): List<Step12Swing> {
        val alternating = mutableListOf<Step12Swing>()
        raw.sortedBy { it.index }.forEach { pivot ->
            val previous = alternating.lastOrNull()
            if (previous == null) {
                alternating += pivot
            } else if (previous.high == pivot.high) {
                val moreExtreme = if (pivot.high) pivot.price > previous.price else pivot.price < previous.price
                if (moreExtreme) alternating[alternating.lastIndex] = pivot
            } else if (pivot.index > previous.index) {
                alternating += pivot
            }
        }
        return alternating
    }

    private fun empty(message: String) = Step12Analysis(
        trend = "TREND NOT CONFIRMED",
        trendState = "Not enough confirmed structure",
        trendStartIndex = null,
        trendStartLevel = null,
        historicalOrigins = emptyList(),
        supportLevel = null,
        resistanceLevel = null,
        buyingPercent = 0.0,
        sellingPercent = 0.0,
        buyingSignal = "WEAK",
        sellingSignal = "WEAK",
        dominantSide = "WAITING",
        pressure = "Not classified",
        bsl = null,
        ssl = null,
        analyzedCandles = 0,
        message = message
    )
}

data class SetupReport(
    val trend: String,
    val pressure: String,
    val bsl: Double?,
    val ssl: Double?,
    val sweep: String,
    val signal: String,
    val reason: String
)

/**
 * Closed-candle reversal setup evaluator. Volume is compared with the average
 * volume of candles belonging to the CURRENT confirmed trend (not a fixed 20 bars).
 * This is a setup detector; execution/order placement is intentionally not included.
 */
data class TradeSetupResult(
    val signal: String,
    val pattern: String,
    val patternVolume: Double?,
    val trendAverageVolume: Double?,
    val volumeConfirmed: Boolean,
    val pressureConfirmed: Boolean,
    val protectiveLevel: Double?,
    val reason: String
)

object MarketPulseTradeSetupEngine {
    private data class PatternMatch(
        val name: String,
        val direction: String,
        val start: Int,
        val end: Int,
        val largeEngulfing: Boolean = false
    )

    fun evaluate(candles: List<Candle>, trend: Step12Analysis): TradeSetupResult {
        val closed = candles.mapIndexedNotNull { index, c -> if (c.isClosed) index to c else null }
        if (closed.size < 3 || trend.trendStartIndex == null ||
            trend.trend !in setOf("UPTREND", "DOWNTREND")
        ) {
            return waiting("Waiting for a confirmed 1m/5m trend and closed candles")
        }
        if (trend.trendInvalidated) {
            return waiting(
                "${trend.trend} origin invalidated by a closed candle; WAIT for confirmed LH + LL / HH + HL before any new-trend trade"
            )
        }

        // Only the newest fully closed candle can confirm a fresh setup.
        val last = closed.lastIndex
        val currentPair = closed[last]
        val current = currentPair.second
        val previous = closed[last - 1].second
        // Rule 2 is full-range engulfing only. A large candle is eligible only
        // when it also fully engulfs the immediately preceding opposite-colour
        // candle group; size alone never creates a pattern.
        val match = detectMultiCandleEngulf(closed)
            ?: return waiting("No full-range engulfing pattern on the latest closed candle")

        // The baseline belongs to this timeframe's active trend and ends
        // immediately before the detected pattern. It is not a fixed 20-bar average.
        val trendCandles = closed
            .filter { it.first >= trend.trendStartIndex && it.first < match.start }
            .map { it.second }
            .filter { it.volume > 0.0 }
        if (trendCandles.size < 2) {
            return waiting("Not enough active-trend candles for a volume baseline")
        }
        val baseline = trendCandles.map { it.volume }.average()
        val patternCandles = closed
            .filter { it.first in (match.start - 1)..match.end }
            .map { it.second }
        val patternVolume = patternCandles.maxOfOrNull { it.volume } ?: 0.0
        val volumeConfirmed = baseline.isFinite() && baseline > 0.0 &&
            patternVolume > baseline

        // BREAKOUT / BREAKDOWN RULE:
        // A confirmed bullish pattern closing through the currently confirmed
        // resistance confirms the upside break immediately. Do not wait for a
        // new resistance pivot above it. The downside rule is the mirror image.
        val bullishBreakout = match.direction == "BULLISH" &&
            trend.confirmedResistanceForStructure != null &&
            previous.close <= trend.confirmedResistanceForStructure!! &&
            current.close > trend.confirmedResistanceForStructure!!

        val bearishBreakdown = match.direction == "BEARISH" &&
            trend.confirmedSupportForStructure != null &&
            previous.close >= trend.confirmedSupportForStructure!! &&
            current.close < trend.confirmedSupportForStructure!!

        if (bullishBreakout || bearishBreakdown) {
            val directionLabel = if (bullishBreakout) "BULLISH BREAKOUT" else "BEARISH BREAKDOWN"
            val signal = if (bullishBreakout) "BUY SETUP" else "SELL SETUP"
            val protective = if (bullishBreakout) current.low else current.high

            // REVERSAL PRESSURE LOCK:
            // Reversal trades are permitted only when the preceding trend's
            // relevant pressure is WEAK or MEDIUM (<=80%). STRONG (>80%)
            // pressure is not a reversal entry: keep the engine in WAIT mode.
            // BUY after DOWNTREND checks that trend's SELLING pressure.
            // SELL after UPTREND checks that trend's BUYING pressure.
            val priorTrendPressureEligible = when {
                bullishBreakout && trend.trend == "DOWNTREND" ->
                    trend.sellingPercent < 90.0
                bearishBreakdown && trend.trend == "UPTREND" ->
                    trend.buyingPercent < 90.0
                else -> false
            }
            val priorPressure = if (bullishBreakout) trend.sellingPercent else trend.buyingPercent
            val pressureClass = classifyPressure(priorPressure)
            val setupRisk = when (pressureClass) {
                PressureStrength.WEAK -> "WEAK pressure (0–69%)"
                PressureStrength.MEDIUM -> "MEDIUM pressure (70–89%); use caution"
                PressureStrength.STRONG -> "STRONG pressure (90–100%); WAIT"
            }
            val reason = when {
                !priorTrendPressureEligible ->
                    "$directionLabel WAIT: $setupRisk; reversal trade is blocked"
                !volumeConfirmed ->
                    "$directionLabel $setupRisk: pattern closed beyond confirmed level, but volume is not above the active-trend average"
                else ->
                    "$directionLabel confirmed: $setupRisk + closed ${match.name} beyond confirmed ${if (bullishBreakout) "resistance" else "support"} + above-trend-average volume"
            }
            return TradeSetupResult(
                signal = if (priorTrendPressureEligible && volumeConfirmed) signal else "WAIT",
                pattern = "$directionLabel • ${match.name}",
                patternVolume = patternVolume,
                trendAverageVolume = baseline,
                volumeConfirmed = volumeConfirmed,
                pressureConfirmed = priorTrendPressureEligible,
                protectiveLevel = protective,
                reason = reason
            )
        }

        // Ordinary reversal entry at the trend extreme is allowed when the
        // relevant pressure in the preceding trend is WEAK or MEDIUM (<=80%).
        // STRONG pressure (>80%) always produces WAIT, never a reversal trade.
        val contextStart = max(0, last - 5)
        val localContext = closed.subList(contextStart, last + 1).map { it.second }
        val atRequiredExtreme = when (match.direction) {
            "BEARISH" -> current.high >= (localContext.maxOfOrNull { it.high } ?: current.high)
            "BULLISH" -> current.low <= (localContext.minOfOrNull { it.low } ?: current.low)
            else -> false
        }
        if (!atRequiredExtreme) {
            return waiting("Pattern is neither a confirmed level breakout nor at the recent top/bottom zone")
        }

        val pressureConfirmed = when (match.direction) {
            "BEARISH" -> trend.buyingPercent < 90.0
            "BULLISH" -> trend.sellingPercent < 90.0
            else -> false
        }
        val signal = when {
            !pressureConfirmed || !volumeConfirmed -> "WAIT"
            match.direction == "BEARISH" -> "SELL SETUP"
            match.direction == "BULLISH" -> "BUY SETUP"
            else -> "WAIT"
        }
        val relevantPriorPressure = if (match.direction == "BEARISH") trend.buyingPercent else trend.sellingPercent
        val pressureClass = classifyPressure(relevantPriorPressure)
        val setupRisk = when (pressureClass) {
            PressureStrength.WEAK -> "WEAK pressure (0–69%)"
            PressureStrength.MEDIUM -> "MEDIUM pressure (70–89%); use caution"
            PressureStrength.STRONG -> "STRONG pressure (90–100%); WAIT"
        }
        val reason = when {
            !pressureConfirmed && match.direction == "BEARISH" ->
                "SELL WAIT: prior uptrend buying pressure is STRONG (>80%); reversal trade blocked"
            !pressureConfirmed && match.direction == "BULLISH" ->
                "BUY WAIT: prior downtrend selling pressure is STRONG (>80%); reversal trade blocked"
            !volumeConfirmed ->
                "$setupRisk: pattern volume is not greater than the active trend's average candle volume"
            match.direction == "BEARISH" ->
                "Closed ${match.name} at top + $setupRisk + above-trend-average volume"
            else ->
                "Closed ${match.name} at bottom + $setupRisk + above-trend-average volume"
        }
        val protective = if (match.direction == "BEARISH") current.high else current.low
        return TradeSetupResult(
            signal, match.name, patternVolume, baseline,
            volumeConfirmed, pressureConfirmed, protective, reason
        )
    }

    /**
     * Rule 2: the latest closed candle may fully engulf one OR MORE immediately
     * preceding consecutive opposite-colour candles. Full range (high and low)
     * of the whole group must be covered. The current candle is the pattern candle.
     */
    private fun detectMultiCandleEngulf(closed: List<Pair<Int, Candle>>): PatternMatch? {
        val end = closed.lastIndex
        if (end < 2) return null
        val current = closed[end].second
        val bullish = current.close > current.open
        val bearish = current.close < current.open
        if (!bullish && !bearish) return null
        var cursor = end - 1
        var groupHigh = Double.NEGATIVE_INFINITY
        var groupLow = Double.POSITIVE_INFINITY
        var count = 0
        while (cursor >= 0) {
            val prior = closed[cursor].second
            val opposite = if (bullish) prior.close < prior.open else prior.close > prior.open
            if (!opposite) break
            groupHigh = max(groupHigh, prior.high)
            groupLow = min(groupLow, prior.low)
            count++
            cursor--
        }
        if (count == 0 || current.high < groupHigh || current.low > groupLow) return null
        val previousRange = (closed[end - 1].second.high - closed[end - 1].second.low).coerceAtLeast(0.0)
        val currentRange = (current.high - current.low).coerceAtLeast(0.0)
        val isLargeEngulfing = currentRange > previousRange
        val baseName = if (bullish) "BULLISH MULTI-CANDLE ENGULFING" else "BEARISH MULTI-CANDLE ENGULFING"
        return PatternMatch(
            name = if (isLargeEngulfing) "LARGE $baseName (RANGE GREATER THAN PREVIOUS CANDLE)" else baseName,
            direction = if (bullish) "BULLISH" else "BEARISH",
            start = closed[cursor + 1].first,
            end = closed[end].first,
            largeEngulfing = isLargeEngulfing
        )
    }

    private fun pressureFor(candles: List<Candle>): Pair<Double, Double> {
        var buy = 0.0; var sell = 0.0; var count = 0
        candles.forEach { c ->
            val range = (c.high - c.low).coerceAtLeast(0.0)
            if (range <= 0.0) return@forEach
            val body = abs(c.close - c.open)
            val upper = (c.high - max(c.open, c.close)).coerceAtLeast(0.0)
            val lower = (min(c.open, c.close) - c.low).coerceAtLeast(0.0)
            val green = c.close >= c.open
            buy += ((if (green) body + lower else lower) / range) * 100.0
            sell += ((if (green) upper else body + upper) / range) * 100.0
            count++
        }
        return if (count == 0) 0.0 to 0.0 else buy / count to sell / count
    }

    private fun waiting(reason: String) = TradeSetupResult("WAIT", "—", null, null, false, false, null, reason)
}

/**
 * Stateful complete support/resistance shift rule.
 * The caller stores this state independently for every symbol/timeframe key.
 * All decisions use fully closed candles only. This engine emits analysis signals;
 * it never submits exchange orders.
 */
data class CompleteStructureShiftState(
    val originalTrend: String = "",
    val baselineSupport: Double? = null,
    val baselineResistance: Double? = null,
    val originalTrendOrigin: Double? = null,
    val originalTrendOriginTime: Long? = null,
    val supportShifted: Boolean = false,
    val resistanceShifted: Boolean = false,
    val firstShiftTime: Long? = null,
    val structureConfirmedTime: Long? = null,
    val patternName: String? = null,
    val patternDirection: String? = null,
    val patternHigh: Double? = null,
    val patternLow: Double? = null,
    val lastProcessedTime: Long? = null,
    val completed: Boolean = false
)

data class CompleteStructureShiftResult(
    val state: CompleteStructureShiftState,
    val stage: String,
    val signal: String,
    val target: Double?,
    val stopLoss: Double?,
    val highVolume: Boolean,
    val reason: String
)

object MarketPulseCompleteStructureShiftEngine {
    private data class Pattern(
        val name: String,
        val direction: String,
        val firstIndex: Int,
        val patternIndex: Int,
        val high: Double,
        val low: Double
    )

    fun advance(
        previous: CompleteStructureShiftState,
        candles: List<Candle>,
        trend: Step12Analysis
    ): CompleteStructureShiftResult {
        val closed = candles.filter { it.isClosed }.distinctBy { it.time }.sortedBy { it.time }
        if (closed.size < 4) return result(previous, "WAITING", "WAIT", false, "Need more fully closed candles")
        val latest = closed.last()
        if (previous.lastProcessedTime != null && latest.time <= previous.lastProcessedTime) {
            return result(previous, stage(previous), "WAIT", false, "No new closed candle")
        }

        var state = previous.copy(lastProcessedTime = latest.time)
        val trendName = trend.trend
        if (state.originalTrend.isBlank() && trendName in setOf("UPTREND", "DOWNTREND") &&
            !trend.trendInvalidated && trend.confirmedSupportForStructure != null && trend.confirmedResistanceForStructure != null &&
            trend.trendStartLevel != null && trend.trendStartTime != null
        ) {
            // Lock the baseline only when both independent S/R references and
            // the immutable trend origin are available. Locking null baselines
            // would permanently disable one or both shift comparisons.
            state = CompleteStructureShiftState(
                originalTrend = trendName,
                baselineSupport = trend.confirmedSupportForStructure,
                baselineResistance = trend.confirmedResistanceForStructure,
                originalTrendOrigin = trend.trendStartLevel,
                originalTrendOriginTime = trend.trendStartTime,
                lastProcessedTime = latest.time
            )
        }

        // Do not replace the old trend/origin once the first side has shifted:
        // the old origin remains the target even if Step12 later labels a new trend.
        if (state.originalTrend !in setOf("UPTREND", "DOWNTREND")) {
            return result(state, "WAITING", "WAIT", false, "Waiting for a confirmed trend and its S/R baseline")
        }
        if (state.completed) {
            if (trendName in setOf("UPTREND", "DOWNTREND") && trendName != state.originalTrend && !trend.trendInvalidated) {
                state = CompleteStructureShiftState(
                    originalTrend = trendName,
                    baselineSupport = trend.confirmedSupportForStructure,
                    baselineResistance = trend.confirmedResistanceForStructure,
                    originalTrendOrigin = trend.trendStartLevel,
                    originalTrendOriginTime = trend.trendStartTime,
                    lastProcessedTime = latest.time
                )
            } else {
                return result(state, "STRUCTURE_SHIFT_CONFIRMED", "WAIT", false, "This structure-shift cycle has already completed")
            }
        }

        val downShift = state.originalTrend == "UPTREND"
        val supportNow = trend.confirmedSupportForStructure
        val resistanceNow = trend.confirmedResistanceForStructure
        val baselineSupport = state.baselineSupport
        val baselineResistance = state.baselineResistance
        val supportShift = when {
            downShift && supportNow != null && baselineSupport != null -> supportNow < baselineSupport
            !downShift && supportNow != null && baselineSupport != null -> supportNow > baselineSupport
            else -> false
        }
        val resistanceShift = when {
            downShift && resistanceNow != null && baselineResistance != null -> resistanceNow < baselineResistance
            !downShift && resistanceNow != null && baselineResistance != null -> resistanceNow > baselineResistance
            else -> false
        }
        val newSupportShifted = state.supportShifted || supportShift
        val newResistanceShifted = state.resistanceShifted || resistanceShift
        val firstShiftNow = (newSupportShifted || newResistanceShifted) && state.firstShiftTime == null

        // User's two-path reversal sequence:
        // UPTREND -> DOWNTREND: (LH then LL) OR (LH then trade below old support).
        // DOWNTREND -> UPTREND: (HL then HH) OR (HL then trade above old resistance).
        // A single side shift is only pending; the second required event confirms.
        val oppositeOldLevelBroken = when {
            downShift && newResistanceShifted && baselineSupport != null -> latest.low < baselineSupport
            !downShift && newSupportShifted && baselineResistance != null -> latest.high > baselineResistance
            else -> false
        }
        val bothStructuralShifts = newSupportShifted && newResistanceShifted
        val structureConfirmedNow = bothStructuralShifts || oppositeOldLevelBroken
        val structureTime = if (structureConfirmedNow && state.structureConfirmedTime == null) latest.time else state.structureConfirmedTime

        // Save the actual pattern candle's extreme, not the later S/R-shift candle.
        val expectedPatternDirection = if (downShift) "BEARISH" else "BULLISH"
        // The wick used for SL must belong to the shift-causing pattern,
        // not a later high-volume confirmation candle.
        val firstShiftCutoff = state.firstShiftTime ?: if (firstShiftNow) latest.time else null
        val selectedPattern = firstShiftCutoff?.let { cutoff ->
            detectMostRecentPattern(closed.filter { it.time <= cutoff })
                ?.takeIf { it.direction == expectedPatternDirection }
        }
        if (selectedPattern != null && (state.patternHigh == null || firstShiftNow)) {
            state = state.copy(
                patternName = selectedPattern.name,
                patternDirection = selectedPattern.direction,
                patternHigh = selectedPattern.high,
                patternLow = selectedPattern.low
            )
        }
        state = state.copy(
            supportShifted = newSupportShifted,
            resistanceShifted = newResistanceShifted,
            firstShiftTime = state.firstShiftTime ?: if (firstShiftNow) latest.time else null,
            structureConfirmedTime = structureTime
        )

        if (!newSupportShifted && !newResistanceShifted) {
            return result(state, "WAITING", "WAIT", false, "No S/R shift against the original trend")
        }
        if (!structureConfirmedNow) {
            val side = if (newSupportShifted) "Support" else "Resistance"
            val waitingFor = if (downShift) "old Support break or confirmed Lower Low" else "old Resistance break or confirmed Higher High"
            return result(state, "EARLY_PATTERN_SIGNAL", if (downShift) "EARLY BEARISH" else "EARLY BULLISH", false,
                "$side shifted first; waiting for $waitingFor. Original ${state.originalTrend} and origin retained")
        }

        // User specified volume AFTER the second required structural event.
        // Therefore the volume-confirmation candle must be later than that event.
        val baselineCandles = closed.filter { c ->
            val originTime = state.originalTrendOriginTime
            originTime != null && c.time >= originTime && c.time < latest.time && c.volume > 0.0
        }
        val averageVolume = baselineCandles.map { it.volume }.average()
        val highVolume = state.structureConfirmedTime != null && latest.time > state.structureConfirmedTime!! &&
            averageVolume.isFinite() && averageVolume > 0.0 && latest.volume > averageVolume
        if (!highVolume) {
            return result(state, "STRUCTURE_SHIFT_CONFIRMED", "WAIT", false,
                "Structural reversal confirmed; waiting for a later fully closed candle with volume above the original trend average")
        }
        if (state.patternHigh == null || state.patternLow == null || state.patternDirection != expectedPatternDirection) {
            return result(state, "STRUCTURE_SHIFT_CONFIRMED", "WAIT", true,
                "High volume confirmed, but the exact shift-causing ${expectedPatternDirection.lowercase()} pattern wick was not captured; no unsafe SL is fabricated")
        }
        val target = state.originalTrendOrigin
        val stop: Double? = if (downShift) state.patternHigh else state.patternLow
        if (target == null || !target.isFinite() || stop == null || !stop.isFinite()) {
            return result(state, "STRUCTURE_SHIFT_CONFIRMED", "WAIT", true, "Missing valid old trend origin or pattern wick")
        }
        val signal = if (downShift) "SELL" else "BUY"
        state = state.copy(completed = true)
        return CompleteStructureShiftResult(
            state, "TRADE_CONFIRMED", signal, target, stop, true,
            "$signal confirmed after the second required structural event and a later closed candle printed above-trend-average volume; target=old ${state.originalTrend} origin; stop=shift pattern wick"
        )
    }

    private fun detectMostRecentPattern(candles: List<Candle>): Pattern? {
        if (candles.size < 2) return null
        // Search backwards for the most recent full-range multi-candle engulfing
        // pattern before the first structural shift. Candle size alone is never
        // accepted as a Rule 2 pattern.
        for (end in candles.lastIndex downTo 1) {
            val current = candles[end]
            val bullish = current.close > current.open
            val bearish = current.close < current.open
            if (!bullish && !bearish) continue

            var cursor = end - 1
            var minLow = Double.POSITIVE_INFINITY
            var maxHigh = Double.NEGATIVE_INFINITY
            var found = false
            var count = 0
            while (cursor >= 0) {
                val prior = candles[cursor]
                val opposite = if (bullish) prior.close < prior.open else prior.close > prior.open
                if (!opposite) break
                minLow = min(minLow, prior.low)
                maxHigh = max(maxHigh, prior.high)
                found = true
                count++
                cursor--
            }
            if (found && current.high >= maxHigh && current.low <= minLow) {
                val groupStart = cursor + 1
                return Pattern(
                    if (bullish) "BULLISH MULTI-CANDLE ENGULFING" else "BEARISH MULTI-CANDLE ENGULFING",
                    if (bullish) "BULLISH" else "BEARISH",
                    groupStart, end, current.high, current.low
                )
            }


        }
        return null
    }

    private fun stage(s: CompleteStructureShiftState): String = when {
        s.completed -> "TRADE_CONFIRMED"
        s.structureConfirmedTime != null -> "STRUCTURE_SHIFT_CONFIRMED"
        s.supportShifted && s.resistanceShifted -> "STRUCTURE_SHIFT_CONFIRMED"
        s.supportShifted || s.resistanceShifted -> "EARLY_PATTERN_SIGNAL"
        else -> "WAITING"
    }

    private fun result(s: CompleteStructureShiftState, stage: String, signal: String, volume: Boolean, reason: String): CompleteStructureShiftResult {
        val structureReady = s.structureConfirmedTime != null || (s.supportShifted && s.resistanceShifted)
        val expectedDirection = if (s.originalTrend == "UPTREND") "BEARISH" else "BULLISH"
        val capturedPattern = structureReady && s.patternDirection == expectedDirection
        val target = s.originalTrendOrigin.takeIf { structureReady }
        val stop = when {
            !capturedPattern -> null
            s.originalTrend == "UPTREND" -> s.patternHigh
            s.originalTrend == "DOWNTREND" -> s.patternLow
            else -> null
        }
        return CompleteStructureShiftResult(s, stage, signal, target, stop, volume, reason)
    }
}

/**
 * Stateful position lifecycle, isolated by the caller for each symbol/timeframe key.
 * Signals are processed once per newly closed candle. No exchange order is sent;
 * this engine produces analysis signals and simulated position state only.
 */
enum class PositionSide { FLAT, BUY, SELL }

data class PositionEngineState(
    val side: PositionSide = PositionSide.FLAT,
    val entryPrice: Double? = null,
    val entryTime: Long? = null,
    val stopLoss: Double? = null,
    val lastProcessedClosedTime: Long? = null,
    val lastAction: String = "WAITING",
    val lastReason: String = "Waiting for the next fully closed candle",
    val realizedExitPrice: Double? = null,
    val targetPrice: Double? = null,
    val structureShiftState: CompleteStructureShiftState = CompleteStructureShiftState()
)

object MarketPulsePositionEngine {
    fun advance(
        previous: PositionEngineState,
        candles: List<Candle>,
        trend: Step12Analysis
    ): PositionEngineState {
        val closed = candles.filter { it.isClosed }.sortedBy { it.time }
        if (closed.isEmpty()) return previous
        val latest = closed.last()
        // On first load, establish a watermark; do not open a stale historical trade.
        if (previous.lastProcessedClosedTime == null) {
            return previous.copy(
                lastProcessedClosedTime = latest.time,
                lastAction = "INITIALIZED",
                lastReason = "Waiting for a new closed candle; historical signals are not replayed"
            )
        }
        if (latest.time <= previous.lastProcessedClosedTime) return previous

        var state = previous.copy(lastProcessedClosedTime = latest.time)
        val price = latest.close
        val shift = MarketPulseCompleteStructureShiftEngine.advance(
            state.structureShiftState, candles, trend
        )
        state = state.copy(structureShiftState = shift.state)

        // Target and stop are both evaluated only on a fully closed candle.
        val activeTarget = state.targetPrice
        if (state.side == PositionSide.BUY && activeTarget != null && price >= activeTarget) {
            return state.copy(side = PositionSide.FLAT, entryPrice = null, entryTime = null,
                stopLoss = null, targetPrice = null, realizedExitPrice = price,
                lastAction = "EXIT BUY • TARGET HIT", lastReason = "Closed candle reached the old trend-origin target")
        }
        if (state.side == PositionSide.SELL && activeTarget != null && price <= activeTarget) {
            return state.copy(side = PositionSide.FLAT, entryPrice = null, entryTime = null,
                stopLoss = null, targetPrice = null, realizedExitPrice = price,
                lastAction = "EXIT SELL • TARGET HIT", lastReason = "Closed candle reached the old trend-origin target")
        }

        // A complete structure-shift trade has priority over ordinary pattern setups.
        if (state.side == PositionSide.FLAT && shift.signal in setOf("BUY", "SELL")) {
            val side = if (shift.signal == "BUY") PositionSide.BUY else PositionSide.SELL
            val validStop = shift.stopLoss != null && if (side == PositionSide.BUY) shift.stopLoss < price else shift.stopLoss > price
            val validTarget = shift.target != null && if (side == PositionSide.BUY) shift.target > price else shift.target < price
            if (validStop && validTarget) {
                return state.copy(side = side, entryPrice = price, entryTime = latest.time,
                    stopLoss = shift.stopLoss, targetPrice = shift.target,
                    lastAction = "${shift.signal} ENTRY • COMPLETE STRUCTURE SHIFT",
                    lastReason = shift.reason)
            }
            return state.copy(lastAction = "WAIT", lastReason = "Structure shift signal blocked: target/SL is not on the correct side of entry")
        }

        // Position SL is fixed at entry from the nearest confirmed structural level.
        // It is checked only on the selected timeframe's candle close.
        val activeStop = state.stopLoss
        if (state.side == PositionSide.BUY && activeStop != null && price <= activeStop) {
            return state.copy(
                side = PositionSide.FLAT, entryPrice = null, entryTime = null, stopLoss = null, targetPrice = null,
                realizedExitPrice = price,
                lastAction = "EXIT BUY • STOP LOSS",
                lastReason = "Closed candle closed at/below the BUY position stop-loss"
            )
        }
        if (state.side == PositionSide.SELL && activeStop != null && price >= activeStop) {
            return state.copy(
                side = PositionSide.FLAT, entryPrice = null, entryTime = null, stopLoss = null, targetPrice = null,
                realizedExitPrice = price,
                lastAction = "EXIT SELL • STOP LOSS",
                lastReason = "Closed candle closed at/above the SELL position stop-loss"
            )
        }

        val setup = MarketPulseTradeSetupEngine.evaluate(candles, trend)

        // A confirmed opposite reversal closes the open position first.
        // The same closed-candle setup may then open the reverse side only
        // after the prior position has been closed.
        if (state.side == PositionSide.BUY && setup.signal == "SELL SETUP") {
            state = state.copy(
                side = PositionSide.FLAT, entryPrice = null, entryTime = null, stopLoss = null, targetPrice = null,
                realizedExitPrice = price,
                lastAction = "EXIT BUY • SELL REVERSAL",
                lastReason = "Confirmed bearish top pattern + weak active-trend buying pressure (<=60%) + volume confirmation"
            )
        } else if (state.side == PositionSide.SELL && setup.signal == "BUY SETUP") {
            state = state.copy(
                side = PositionSide.FLAT, entryPrice = null, entryTime = null, stopLoss = null, targetPrice = null,
                realizedExitPrice = price,
                lastAction = "EXIT SELL • BUY REVERSAL",
                lastReason = "Confirmed bullish bottom pattern + weak active-trend selling pressure (<=60%) + volume confirmation"
            )
        }

        if (state.side == PositionSide.FLAT) {
            when (setup.signal) {
                "BUY SETUP" -> {
                    // Prefer the confirmed trend-origin level when it is on the
                    // protective side; otherwise use the confirmed pattern wick.
                    val originSl = trend.trendStartLevel?.takeIf { it < price }
                    val sl = originSl ?: setup.protectiveLevel?.takeIf { it < price }
                    if (sl != null) {
                        state = state.copy(
                            side = PositionSide.BUY, entryPrice = price,
                            entryTime = latest.time, stopLoss = sl,
                            lastAction = "BUY ENTRY",
                            lastReason = "Confirmed bullish bottom reversal + weak active-trend selling pressure (<=60%) + high-volume confirmation"
                        )
                    } else {
                        state = state.copy(lastAction = "WAIT", lastReason = "BUY blocked: no valid protective SL below entry")
                    }
                }
                "SELL SETUP" -> {
                    val originSl = trend.trendStartLevel?.takeIf { it > price }
                    val sl = originSl ?: setup.protectiveLevel?.takeIf { it > price }
                    if (sl != null) {
                        state = state.copy(
                            side = PositionSide.SELL, entryPrice = price,
                            entryTime = latest.time, stopLoss = sl,
                            lastAction = "SELL ENTRY",
                            lastReason = "Confirmed bearish top reversal + weak active-trend buying pressure (<=60%) + high-volume confirmation"
                        )
                    } else {
                        state = state.copy(lastAction = "WAIT", lastReason = "SELL blocked: no valid protective SL above entry")
                    }
                }
                else -> if (state.lastAction == "INITIALIZED") {
                    state = state.copy(lastAction = "WAIT", lastReason = setup.reason)
                }
            }
        }
        return state
    }
}

class PublicMarketFeed {
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var tickerSocket: WebSocket? = null
    private var candleSocket: WebSocket? = null
    private var tradeSocket: WebSocket? = null
    @Volatile private var latestCandleOpenTime: Long? = null
    @Volatile private var latestCandleOpenPrice: Double? = null
    @Volatile private var tradeStreamConnectedAt: Long? = null

    fun connect(
        symbol: String,
        timeframe: String,
        onPrice: (Double) -> Unit,
        onCandle: (Candle) -> Unit,
        onStatus: (String) -> Unit,
        onLiveCandlePrice: (candleTime: Long, candleOpen: Double, price: Double, tradeTime: Long, streamConnectedAt: Long) -> Unit = { _, _, _, _, _ -> }
    ) {
        close()
        val intervalAmount = timeframe.dropLast(1).toLongOrNull() ?: 1L
        val intervalMillis = intervalAmount * when (timeframe.lastOrNull()) {
            'm' -> 60_000L
            'h' -> 3_600_000L
            'd' -> 86_400_000L
            'w' -> 604_800_000L
            else -> 60_000L
        }

        val ticker = Request.Builder()
            .url("wss://stream.binance.com:9443/ws/${symbol.lowercase()}@ticker")
            .build()

        tickerSocket = client.newWebSocket(
            ticker,
            object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    onStatus("Connected • receiving ticker")
                }

                override fun onMessage(ws: WebSocket, text: String) {
                    try {
                        onPrice(JSONObject(text).getString("c").toDouble())
                        onStatus("LIVE • Binance public market feed")
                    } catch (_: Exception) {
                    }
                }

                override fun onFailure(
                    ws: WebSocket,
                    t: Throwable,
                    response: Response?
                ) {
                    onStatus("Feed error: ${t.message ?: "unknown"}")
                }

                override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                    onStatus("Disconnected")
                }
            }
        )

        val candle = Request.Builder()
            .url("wss://stream.binance.com:9443/ws/${symbol.lowercase()}@kline_$timeframe")
            .build()

        candleSocket = client.newWebSocket(
            candle,
            object : WebSocketListener() {
                override fun onMessage(ws: WebSocket, text: String) {
                    try {
                        val k = JSONObject(text).getJSONObject("k")
                        latestCandleOpenTime = k.getLong("t")
                        latestCandleOpenPrice = k.getString("o").toDouble()
                        onCandle(
                            Candle(
                                time = k.getLong("t"),
                                open = k.getString("o").toDouble(),
                                high = k.getString("h").toDouble(),
                                low = k.getString("l").toDouble(),
                                close = k.getString("c").toDouble(),
                                volume = k.getString("v").toDouble(),
                                isClosed = k.optBoolean("x", false)
                            )
                        )
                    } catch (_: Exception) {
                    }
                }

                override fun onFailure(
                    ws: WebSocket,
                    t: Throwable,
                    response: Response?
                ) {
                    onStatus("Candle stream error: ${t.message ?: "unknown"}")
                }
            }
        )

        // Individual Binance trades preserve the order of intrabar price moves.
        val trades = Request.Builder()
            .url("wss://stream.binance.com:9443/ws/${symbol.lowercase()}@trade")
            .build()

        tradeSocket = client.newWebSocket(
            trades,
            object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    tradeStreamConnectedAt = System.currentTimeMillis()
                }

                override fun onMessage(ws: WebSocket, text: String) {
                    try {
                        val trade = JSONObject(text)
                        val tradePrice = trade.getString("p").toDouble()
                        val tradeTime = trade.optLong("T", System.currentTimeMillis())
                        val eventCandleTime = tradeTime - (tradeTime % intervalMillis)
                        val candleTime = latestCandleOpenTime
                        val candleOpen = latestCandleOpenPrice
                        val connectedAt = tradeStreamConnectedAt
                        // Never attach a trade from the prior interval to a newly
                        // opened kline when the two websocket streams race.
                        if (candleTime != null && candleOpen != null && connectedAt != null &&
                            candleTime == eventCandleTime) {
                            onLiveCandlePrice(candleTime, candleOpen, tradePrice, tradeTime, connectedAt)
                        }
                    } catch (_: Exception) {
                    }
                }

                override fun onFailure(
                    ws: WebSocket,
                    t: Throwable,
                    response: Response?
                ) {
                    tradeStreamConnectedAt = null
                    onStatus("Trade path stream error: ${t.message ?: "unknown"}")
                }

                override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                    tradeStreamConnectedAt = null
                }
            }
        )
    }

    suspend fun candles(symbol: String, tf: String): List<Candle> =
        withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url(
                    "https://api.binance.com/api/v3/klines" +
                        "?symbol=$symbol&interval=$tf&limit=1000"
                )
                .build()

            client.newCall(req).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("HTTP ${response.code}")
                }

                val array = JSONArray(response.body?.string() ?: "[]")
                (0 until array.length()).map { index ->
                    val item = array.getJSONArray(index)
                    Candle(
                        time = item.getLong(0),
                        open = item.getString(1).toDouble(),
                        high = item.getString(2).toDouble(),
                        low = item.getString(3).toDouble(),
                        close = item.getString(4).toDouble(),
                        volume = item.getString(5).toDouble(),
                        // Binance REST kline index 6 is close time in milliseconds.
                        isClosed = item.getLong(6) < System.currentTimeMillis()
                    )
                }
            }
        }

    fun close() {
        tickerSocket?.close(1000, "screen closed")
        candleSocket?.close(1000, "screen closed")
        tradeSocket?.close(1000, "screen closed")
        tickerSocket = null
        candleSocket = null
        tradeSocket = null
        latestCandleOpenTime = null
        latestCandleOpenPrice = null
        tradeStreamConnectedAt = null
    }
}

fun analyze(candles: List<Candle>): SetupReport {
    val full = MarketAnalysisEngine.analyze(candles)
    val currentPrice = candles.lastOrNull()?.close

    val nearestBsl = full.bsl.minByOrNull {
        abs(it - (currentPrice ?: it))
    }
    val nearestSsl = full.ssl.minByOrNull {
        abs(it - (currentPrice ?: it))
    }

    return SetupReport(
        trend = full.trend,
        pressure = full.pressure,
        bsl = nearestBsl,
        ssl = nearestSsl,
        sweep = full.sweep,
        signal = full.signal,
        reason = full.explanation.joinToString(" ")
            .ifBlank { "Insufficient candle data for analysis." }
    )
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            AuthGate { uid, email, status, plan ->
                when {
                    uid == ADMIN_UID -> {
                        AdminPaymentScreen(
                            onBack = {
                                FirebaseAuth.getInstance().signOut()
                            }
                        )
                    }

                    status.equals("active", ignoreCase = true) -> {
                        App()
                    }

                    else -> {
                        PaymentScreen(
                            uid = uid,
                            email = email,
                            onBack = {
                                FirebaseAuth.getInstance().signOut()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun App() {
    var showCoinSwitch by remember { mutableStateOf(false) }

    if (showCoinSwitch) {
        CoinSwitchScreen(onBack = { showCoinSwitch = false })
    } else {
        TradingDashboard(onOpenCoinSwitch = { showCoinSwitch = true })
    }
}

@Composable
fun TradingDashboard(onOpenCoinSwitch: () -> Unit) {
    val feed = remember { PublicMarketFeed() }

    var symbol by remember { mutableStateOf("BTCUSDT") }
    var tf by remember { mutableStateOf("1m") }
    var price by remember { mutableStateOf<Double?>(null) }
    var status by remember { mutableStateOf("Connecting…") }
    var candles by remember { mutableStateOf<List<Candle>>(emptyList()) }
    // Only 1m and 5m are supported by this trading setup. Each timeframe
    // retains its own candle history and independent analysis/position state.
    val candleCache = remember { mutableStateMapOf<String, List<Candle>>() }
    // Rule 3 intrabar observations are stored separately from Rule 1 / Rule 2.
    val rule3PathTracker = remember { Rule3LivePricePathTracker() }
    val rule3ConfirmedStore = remember { Rule3ConfirmedSwingStore() }
    // Independent stateful position lifecycle for every symbol/timeframe.
    val positionStates = remember { mutableStateMapOf<String, PositionEngineState>() }
    var error by remember { mutableStateOf<String?>(null) }
    // Every selected symbol/timeframe has its own feed key. Late callbacks from
    // a previously selected timeframe are ignored.
    var activeFeedKey by remember { mutableStateOf("BTCUSDT|1m") }

    val dark = darkColorScheme(
        primary = Color(0xFF55D6BE),
        secondary = Color(0xFF7AA7FF),
        background = Color(0xFF0B1220),
        surface = Color(0xFF111C2E),
        onBackground = Color(0xFFE8EEF8),
        onSurface = Color(0xFFE8EEF8)
    )

    // Every websocket kline update changes candles; Compose recalculates
    // Step 1 and Step 2 from the latest selected-timeframe candle list.
    val fullReport = remember(candles, tf) {
        MarketPulseStep12Engine.analyze(candles)
    }
    // Rule 3 consumes its own live trade-path history; it is never fed back into
    // Rule 1 / Rule 2 pivot confirmation or their internal state.
    val rule3Paths = rule3PathTracker.snapshots(symbol, tf)
    val newRule3Swings = remember(candles, rule3Paths, fullReport.trend) {
        confirmedRule3InteractionSwings(candles, rule3Paths, fullReport.trend)
    }
    rule3ConfirmedStore.merge(symbol, tf, newRule3Swings)
    val rule3Swings = rule3ConfirmedStore.snapshot(symbol, tf)
    val latestRule3Support = rule3Swings.lastOrNull { !it.high }
    val latestRule3Resistance = rule3Swings.lastOrNull { it.high }
    val effectiveReport = remember(fullReport, latestRule3Support, latestRule3Resistance, candles) {
        fullReport.copy(
            rule3SupportLevel = latestRule3Support?.price,
            rule3SupportIndex = latestRule3Support?.let { event -> candles.indexOfFirst { it.time == event.candleTime }.takeIf { it >= 0 } },
            rule3ResistanceLevel = latestRule3Resistance?.price,
            rule3ResistanceIndex = latestRule3Resistance?.let { event -> candles.indexOfFirst { it.time == event.candleTime }.takeIf { it >= 0 } }
        )
    }
    val positionKey = "$symbol|$tf"
    LaunchedEffect(positionKey, candles, effectiveReport) {
        val old = positionStates[positionKey] ?: PositionEngineState()
        val next = MarketPulsePositionEngine.advance(old, candles, effectiveReport)
        val oldConfirmationTime = old.structureShiftState.structureConfirmedTime
        val newConfirmationTime = next.structureShiftState.structureConfirmedTime
        if (newConfirmationTime != null && newConfirmationTime != oldConfirmationTime) {
            // One short audible notification for each newly confirmed reversal,
            // isolated by symbol/timeframe state so it is not repeated on redraw.
            runCatching {
                val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 75)
                tone.startTone(ToneGenerator.TONE_PROP_BEEP, 180)
                delay(220)
                tone.release()
            }
        }
        if (next != old) positionStates[positionKey] = next
    }

    DisposableEffect(symbol, tf) {
        val feedKey = "$symbol|$tf"
        activeFeedKey = feedKey
        feed.connect(
            symbol = symbol,
            timeframe = tf,
            onPrice = { incomingPrice ->
                if (activeFeedKey == feedKey) price = incomingPrice
            },
            onCandle = { incoming ->
                val updated = mergeCandleLists(candleCache[feedKey].orEmpty(), listOf(incoming))
                candleCache[feedKey] = updated
                if (activeFeedKey == feedKey) candles = updated
            },
            onStatus = { incomingStatus ->
                if (activeFeedKey == feedKey) status = incomingStatus
            },
            onLiveCandlePrice = { candleTime, candleOpen, livePrice, tradeTime, streamConnectedAt ->
                rule3PathTracker.record(
                    symbol = feedKey.substringBefore("|"),
                    timeframe = feedKey.substringAfter("|"),
                    candleTime = candleTime,
                    candleOpen = candleOpen,
                    price = livePrice,
                    tradeTime = tradeTime,
                    streamConnectedAt = streamConnectedAt
                )
            }
        )

        onDispose { feed.close() }
    }

    LaunchedEffect(symbol, tf) {
        val requestSymbol = symbol
        val requestTf = tf
        val requestKey = "$requestSymbol|$requestTf"
        activeFeedKey = requestKey
        // Restore this exact symbol/timeframe cache while REST refreshes.
        candles = candleCache[requestKey].orEmpty()
        error = null
        status = "Loading $requestTf history…"
        try {
            val history = feed.candles(requestSymbol, requestTf)
            // Ignore a late REST response if the user has already changed
            // symbol or timeframe. Preserve websocket candles received meanwhile.
            val merged = mergeCandleLists(history, candleCache[requestKey].orEmpty())
            candleCache[requestKey] = merged
            if (activeFeedKey == requestKey) {
                candles = merged
                error = null
            }
        } catch (exception: Exception) {
            if (activeFeedKey == requestKey) {
                error = exception.message
            }
        }
    }

    MaterialTheme(colorScheme = dark) {
        Scaffold(containerColor = dark.background) { padding ->
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    Text(
                        "MARKETPULSE AI",
                        style = MaterialTheme.typography.headlineMedium,
                        color = dark.primary
                    )
                    Text(
                        "Live Market Intelligence • by AGLAYUG TECH",
                        color = dark.secondary
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = onOpenCoinSwitch,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Open CoinSwitch Affiliate")
                    }
                }

                item {
                    Text("CRYPTO MARKET", style = MaterialTheme.typography.titleMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("BTCUSDT", "ETHUSDT", "SOLUSDT", "BNBUSDT").forEach {
                            selectedSymbol ->
                            FilterChip(
                                selected = symbol == selectedSymbol,
                                onClick = {
                                    activeFeedKey = "$selectedSymbol|$tf"
                                    symbol = selectedSymbol
                                    price = null
                                },
                                label = { Text(selectedSymbol.removeSuffix("USDT")) }
                            )
                        }
                    }

                    Text(
                        "Live Price: " +
                            (price?.let {
                                String.format(Locale.US, "%,.2f USDT", it)
                            } ?: "—")
                    )
                    Text(
                        status,
                        color = if (status.startsWith("LIVE")) {
                            dark.primary
                        } else Color(0xFFFFC16B)
                    )
                    error?.let {
                        Text("History error: $it", color = Color(0xFFFF7185))
                    }
                }

                item {
                    Text("Timeframe")
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf("1m", "5m").forEach {
                            value ->
                            FilterChip(
                                selected = tf == value,
                                onClick = {
                                    activeFeedKey = "$symbol|$value"
                                    tf = value
                                },
                                label = { Text(value) }
                            )
                        }
                    }
                }

                item {
                    Text(
                        "Live Candlestick Chart • $tf",
                        style = MaterialTheme.typography.titleMedium
                    )
                    CandlestickChart(
                        data = candles,
                        livePrice = price,
                        analysis = effectiveReport
                    )
                }

                item {
                    Text(
                        "LIVE STRUCTURE LINE CHART • $tf",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color(0xFF55D6BE)
                    )
                    StructureLineChart(
                        data = candles,
                        analysis = effectiveReport,
                        rule3Swings = rule3Swings
                    )
                }

                item {
                    TrendPressurePanel(
                        report = effectiveReport,
                        timeframe = tf,
                        candles = candles,
                        positionState = positionStates[positionKey] ?: PositionEngineState()
                    )
                }

                item {
                    HorizontalDivider()
                    Text("MEMBERSHIP", style = MaterialTheme.typography.titleMedium)
                    Text("Your membership is active.", color = dark.primary)
                }

                item {
                    Text(
                        "Informational analysis only. No orders, deposits, or guaranteed signals. Always verify market data and test before risking capital.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }
    }
}

@Composable
fun CoinSwitchScreen(onBack: () -> Unit) {
    val context = LocalContext.current

    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Color(0xFF55D6BE),
            background = Color(0xFF0B1220),
            surface = Color(0xFF111C2E)
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            TextButton(onClick = onBack) {
                Text("← Back to Dashboard")
            }
            Text(
                "COINSWITCH",
                style = MaterialTheme.typography.headlineMedium,
                color = Color(0xFF55D6BE)
            )
            Text("Crypto Exchange Registration")
            Text("Continue using the CoinSwitch referral link.")

            Button(
                onClick = {
                    try {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(COINSWITCH_URL))
                        )
                    } catch (_: Exception) {
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Continue to CoinSwitch")
            }

            Text("Referral code: ZUBQFCc", style = MaterialTheme.typography.bodySmall)
            Text(
                "CoinSwitch is an external service. Account creation, KYC and trading are subject to its terms and eligibility requirements.",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

@Composable
fun CandlestickChart(
    data: List<Candle>,
    livePrice: Double?,
    analysis: Step12Analysis
) {
    val up = Color(0xFF089981)
    val down = Color(0xFFF23645)
    val grid = Color(0xFF344054)
    val bg = Color(0xFF0E1726)

    var xZoom by remember { mutableFloatStateOf(1f) }
    var yZoom by remember { mutableFloatStateOf(1f) }
    var panX by remember { mutableFloatStateOf(0f) }
    var panY by remember { mutableFloatStateOf(0f) }
    var selectedIndex by remember { mutableIntStateOf(-1) }

    val latestXZoom by rememberUpdatedState(xZoom)
    val latestYZoom by rememberUpdatedState(yZoom)

    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                if (selectedIndex >= 0 && selectedIndex < data.size) {
                    "Candle ${selectedIndex + 1} selected"
                } else "Tap a candle to select",
                color = Color(0xFFE8EEF8),
                style = MaterialTheme.typography.labelLarge
            )

            TextButton(
                onClick = {
                    xZoom = 1f
                    yZoom = 1f
                    panX = 0f
                    panY = 0f
                    selectedIndex = -1
                }
            ) {
                Text("Reset")
            }
        }

        if (data.isEmpty()) {
            Box(
                Modifier.fillMaxWidth().height(420.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("Waiting for live candles…", color = Color(0xFF9AA9BF))
            }
        } else {
            val visibleCount = 180f
            val displayCount = (visibleCount / xZoom).toInt().coerceIn(30, 1000)
            val visibleCandles = data.takeLast(displayCount)

            val activeTrendOrigin = analysis.historicalOrigins.lastOrNull()
            val visibleStartIndex = data.size - visibleCandles.size
            val historicalOrigins = analysis.historicalOrigins
                .filter { it.candleIndex >= visibleStartIndex }
            // Keep trend origins for historical context and include the latest
            // confirmed wick pivot that drives the bright, moving structure line.
            val structuralPrices = historicalOrigins.map { it.price } +
                listOfNotNull(
                    activeTrendOrigin?.price,
                    analysis.latestConfirmedSwingLevel,
                    analysis.supportLevel,
                    analysis.resistanceLevel
                )
            val candleMin = visibleCandles.minOf { it.low }
            val candleMax = visibleCandles.maxOf { it.high }
            val rawMin = min(candleMin, structuralPrices.minOrNull() ?: candleMin)
            val rawMax = max(candleMax, structuralPrices.maxOrNull() ?: candleMax)
            val rawRange = (rawMax - rawMin).coerceAtLeast(1.0)
            val minPrice = rawMin - rawRange * 0.05
            val maxPrice = rawMax + rawRange * 0.05
            val range = (maxPrice - minPrice).coerceAtLeast(1.0)
            val maxVolume = visibleCandles.maxOf { it.volume }.coerceAtLeast(1.0)

            Text(
                "Horizontal Zoom",
                color = Color(0xFF7AA7FF),
                style = MaterialTheme.typography.labelMedium
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = {
                    xZoom = (xZoom / 1.2f).coerceIn(0.25f, 8f)
                }) { Text("−") }

                Slider(
                    value = xZoom,
                    onValueChange = { xZoom = it.coerceIn(0.25f, 8f) },
                    valueRange = 0.25f..8f,
                    modifier = Modifier.weight(1f)
                )

                TextButton(onClick = {
                    xZoom = (xZoom * 1.2f).coerceIn(0.25f, 8f)
                }) { Text("+") }
            }

            Text(
                "Vertical Zoom",
                color = Color(0xFF7AA7FF),
                style = MaterialTheme.typography.labelMedium
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = {
                    yZoom = (yZoom / 1.2f).coerceIn(0.35f, 8f)
                }) { Text("−") }

                Slider(
                    value = yZoom,
                    onValueChange = { yZoom = it.coerceIn(0.35f, 8f) },
                    valueRange = 0.35f..8f,
                    modifier = Modifier.weight(1f)
                )

                TextButton(onClick = {
                    yZoom = (yZoom * 1.2f).coerceIn(0.35f, 8f)
                }) { Text("+") }
            }

            Text(
                "X %.2f×    Y %.2f×".format(xZoom, yZoom),
                color = Color(0xFF9AA9BF),
                style = MaterialTheme.typography.labelSmall
            )

            Canvas(
                Modifier
                    .fillMaxWidth()
                    .height(500.dp)
                    .pointerInput(data.size) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            do {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }

                                if (pressed.size >= 2) {
                                    val a = pressed[0]
                                    val b = pressed[1]
                                    val oldDx = abs(
                                        a.previousPosition.x - b.previousPosition.x
                                    )
                                    val newDx = abs(a.position.x - b.position.x)
                                    val oldDy = abs(
                                        a.previousPosition.y - b.previousPosition.y
                                    )
                                    val newDy = abs(a.position.y - b.position.y)
                                    val oldCx =
                                        (a.previousPosition.x + b.previousPosition.x) / 2f
                                    val newCx = (a.position.x + b.position.x) / 2f
                                    val oldCy =
                                        (a.previousPosition.y + b.previousPosition.y) / 2f
                                    val newCy = (a.position.y + b.position.y) / 2f

                                    if (oldDx > 24f && newDx > 0f) {
                                        val factor = (newDx / oldDx).coerceIn(0.90f, 1.10f)
                                        val oldZoom = latestXZoom
                                        val nextZoom =
                                            (oldZoom * factor).coerceIn(0.25f, 8f)
                                        val anchor = oldCx - panX
                                        panX = newCx - anchor * (nextZoom / oldZoom)
                                        xZoom = nextZoom
                                    }

                                    if (oldDy > 24f && newDy > 0f) {
                                        val factor = (newDy / oldDy).coerceIn(0.90f, 1.10f)
                                        val oldZoom = latestYZoom
                                        val nextZoom =
                                            (oldZoom * factor).coerceIn(0.35f, 8f)
                                        val anchor = oldCy - panY
                                        panY = newCy - anchor * (nextZoom / oldZoom)
                                        yZoom = nextZoom
                                    }

                                    pressed.forEach { it.consume() }
                                } else if (pressed.size == 1) {
                                    val change = pressed[0]
                                    panX += change.position.x - change.previousPosition.x
                                    panY += change.position.y - change.previousPosition.y
                                    change.consume()
                                }
                            } while (event.changes.any { it.pressed })
                        }
                    }
                    .pointerInput(data.size, xZoom, panX) {
                        detectTapGestures { point ->
                            val left = 8.dp.toPx()
                            val right = size.width - 76.dp.toPx() - 8.dp.toPx()
                            val plotWidth = right - left
                            val slot = plotWidth / visibleCount
                            val index = (
                                (point.x - left - panX) / (slot * xZoom)
                            ).toInt()
                            selectedIndex = index.coerceIn(0, data.lastIndex)
                        }
                    }
            ) {
                drawRect(bg, size = size)

                val scaleWidth = 76.dp.toPx()
                val left = 8.dp.toPx()
                val right = size.width - scaleWidth - 8.dp.toPx()
                val top = 12.dp.toPx()
                val volumeTop = size.height * 0.78f
                val bottom = volumeTop - 10.dp.toPx()
                val volumeBottom = size.height - 8.dp.toPx()
                val plotWidth = right - left
                val slot = plotWidth / visibleCount

                val candleWidth = (slot * 0.68f * xZoom).coerceIn(
                    1.5.dp.toPx(),
                    22.dp.toPx()
                )

                fun baseY(value: Double): Float =
                    bottom - (
                        ((value - minPrice) / range).toFloat() * (bottom - top)
                    )

                fun yFor(value: Double): Float =
                    bottom - (bottom - baseY(value)) * yZoom + panY

                fun xFor(index: Int): Float =
                    left + (index + 0.5f) * slot * xZoom + panX

                for (i in 0..5) {
                    val y = top + (bottom - top) * i / 5f
                    drawLine(grid, Offset(left, y), Offset(right, y), 0.8.dp.toPx())
                }

                drawLine(
                    grid,
                    Offset(left, volumeTop),
                    Offset(right, volumeTop),
                    0.8.dp.toPx()
                )

                drawContext.canvas.save()
                drawContext.canvas.clipRect(left, top, right, volumeBottom)

                visibleCandles.forEachIndexed { index, candle ->
                    val x = xFor(index)
                    val candleColor = if (candle.close >= candle.open) up else down
                    val highY = yFor(candle.high)
                    val lowY = yFor(candle.low)

                    drawLine(
                        candleColor,
                        Offset(x, highY),
                        Offset(x, lowY),
                        1.4.dp.toPx()
                    )

                    val bodyTop = yFor(max(candle.open, candle.close))
                    val bodyBottom = yFor(min(candle.open, candle.close))

                    drawRect(
                        candleColor,
                        Offset(x - candleWidth / 2, bodyTop),
                        Size(
                            candleWidth,
                            (bodyBottom - bodyTop).coerceAtLeast(2.dp.toPx())
                        )
                    )

                    val globalIndex = data.size - visibleCandles.size + index
                    if (selectedIndex == globalIndex) {
                        drawLine(
                            Color(0xFFFFC16B),
                            Offset(x, top),
                            Offset(x, volumeBottom),
                            1.5.dp.toPx()
                        )
                    }

                    val volumeHeight =
                        (candle.volume / maxVolume).toFloat() *
                            (volumeBottom - volumeTop - 4.dp.toPx())
                    val volumeWidth =
                        (slot * 0.68f * xZoom).coerceAtLeast(1.dp.toPx())

                    drawRect(
                        candleColor.copy(alpha = 0.55f),
                        Offset(x - volumeWidth / 2, volumeBottom - volumeHeight),
                        Size(volumeWidth, volumeHeight.coerceAtLeast(1f))
                    )
                }

                // Historical trend origins remain faint and are never deleted.
                // The bright yellow line follows the latest confirmed swing wick
                // (Low -> exact low wick, High -> exact high wick), independently
                // of the immutable origin used by the trend/pressure calculation.
                historicalOrigins.forEach { oldOrigin ->
                    val oldY = yFor(oldOrigin.price)
                    if (oldY in top..bottom) {
                        drawLine(
                            Color(0xFFFFC16B).copy(alpha = 0.28f),
                            Offset(left, oldY),
                            Offset(right, oldY),
                            1.2.dp.toPx()
                        )
                    }
                }

                // Special immutable origin marker: green for a new Uptrend's
                // actual bottom, red for a new Downtrend's actual top.
                analysis.trendStartLevel?.let { trendLevel ->
                    val trendY = yFor(trendLevel)
                    if (trendY in top..bottom) {
                        val originColor = if (analysis.trend == "UPTREND") Color(0xFF35D07F) else Color(0xFFFF4D5A)
                        drawLine(originColor, Offset(left, trendY), Offset(right, trendY), 2.4.dp.toPx())
                        val originLocalIndex = (analysis.trendStartIndex ?: -1) - visibleStartIndex
                        if (originLocalIndex in visibleCandles.indices) {
                            drawCircle(originColor, radius = 9.dp.toPx(), center = Offset(xFor(originLocalIndex), trendY), style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.8.dp.toPx()))
                        }
                        val trendPaint = android.graphics.Paint().apply {
                            color = if (analysis.trend == "UPTREND") android.graphics.Color.rgb(53, 208, 127) else android.graphics.Color.rgb(255, 77, 90)
                            textSize = 10.dp.toPx()
                            isAntiAlias = true
                            isFakeBoldText = true
                        }
                        drawContext.canvas.nativeCanvas.drawText(
                            "${analysis.trend} FROM ${String.format(Locale.US, "%.2f", trendLevel)}",
                            left + 5.dp.toPx(),
                            (trendY - 5.dp.toPx()).coerceAtLeast(top + trendPaint.textSize),
                            trendPaint
                        )
                    }
                }
                val current = livePrice ?: visibleCandles.last().close
                val currentY = yFor(current)

                if (currentY in top..bottom) {
                    drawLine(
                        Color(0xFF55D6BE),
                        Offset(left, currentY),
                        Offset(right, currentY),
                        1.4.dp.toPx()
                    )
                }

                // End the candle/plot clipping before drawing the right axis.
                // Otherwise all price labels beyond the plot edge are clipped.
                drawContext.canvas.restore()

                // Right-side price axis. Keep it outside the candle clip
                // and reserve a fixed right margin for readable labels.
                val axisPaint = android.graphics.Paint().apply {
                    color = android.graphics.Color.rgb(205, 216, 232)
                    textSize = 11.dp.toPx()
                    isAntiAlias = true
                    isFakeBoldText = false
                }

                for (i in 0..6) {
                    val y = top + (bottom - top) * i / 6f
                    val value = minPrice + (
                        ((bottom - (y - panY)) / (bottom - top)) / yZoom * range
                    )
                    val labelY = (y + axisPaint.textSize / 3f)
                        .coerceIn(axisPaint.textSize, size.height - 4.dp.toPx())

                    drawContext.canvas.nativeCanvas.drawText(
                        String.format(Locale.US, "%,.2f", value),
                        right + 7.dp.toPx(),
                        labelY,
                        axisPaint
                    )
                }

                if (currentY in top..bottom) {
                    val labelPaint = android.graphics.Paint(axisPaint).apply {
                        color = android.graphics.Color.rgb(255, 193, 75)
                        textSize = 10.dp.toPx()
                        isFakeBoldText = true
                    }
                    drawContext.canvas.nativeCanvas.drawText(
                        String.format(Locale.US, "%.2f", current),
                        right + 4.dp.toPx(),
                        currentY.coerceIn(12.dp.toPx(), size.height - 4.dp.toPx()),
                        labelPaint
                    )
                }

                // Live Step 2 overlay: both sides are always displayed separately.
                val overlayPaint = android.graphics.Paint().apply {
                    color = android.graphics.Color.WHITE
                    textSize = 10.dp.toPx()
                    isAntiAlias = true
                    isFakeBoldText = true
                    setShadowLayer(3f, 1f, 1f, android.graphics.Color.BLACK)
                }

                val buyingText = String.format(
                    Locale.US,
                    "BUY %.1f%%  %s",
                    analysis.buyingPercent,
                    analysis.buyingSignal
                )
                val sellingText = String.format(
                    Locale.US,
                    "SELL %.1f%%  %s",
                    analysis.sellingPercent,
                    analysis.sellingSignal
                )

                drawContext.canvas.nativeCanvas.drawText(
                    buyingText,
                    left + 6.dp.toPx(),
                    top + 16.dp.toPx(),
                    overlayPaint
                )
                drawContext.canvas.nativeCanvas.drawText(
                    sellingText,
                    left + 6.dp.toPx(),
                    top + 30.dp.toPx(),
                    overlayPaint
                )
            }

            Text(
                "Pinch horizontally: X zoom • Pinch vertically: Y zoom • Drag: move chart • Tap: select candle",
                color = Color(0xFF7AA7FF),
                style = MaterialTheme.typography.labelSmall
            )
        }
    }
}


/**
 * Companion structure chart built from the exact same selected-timeframe candles.
 * It plots confirmed pivot rings and the latest two same-side pivot trendlines; the live close-price trace is intentionally hidden.
 * A pivot is confirmed by the FIRST fully closed candle to its right:
 * bullish close after a Low, bearish close after a High.
 */
@Composable
private fun StructureLineChart(
    data: List<Candle>,
    analysis: Step12Analysis,
    rule3Swings: List<Rule3ConfirmedSwing>
) {
    val triangle = remember(data) {
        MarketPulseStep12Engine.detectDescendingTriangle(data)
    }
    val background = Color(0xFF0E1726)
    val grid = Color(0xFF344054)
    val swingLine = Color(0xFFB66CFF)
    val highColor = Color(0xFFFFC16B)
    val lowColor = Color(0xFF55D6BE)
    val ringTransition = rememberInfiniteTransition(label = "pivot-ring-glow")
    val ringPulse by ringTransition.animateFloat(
        initialValue = 0.55f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(animation = tween(1300), repeatMode = RepeatMode.Reverse),
        label = "pivot-ring-pulse"
    )

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = background)
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "CONFIRMED SWING STRUCTURE",
                    color = Color(0xFFE8EEF8),
                    style = MaterialTheme.typography.labelMedium
                )
                Surface(
                    color = when (analysis.trend) {
                        "UPTREND" -> lowColor.copy(alpha = 0.14f)
                        "DOWNTREND" -> Color(0xFFFF7185).copy(alpha = 0.14f)
                        else -> Color(0xFFFFC16B).copy(alpha = 0.14f)
                    },
                    shape = MaterialTheme.shapes.small
                ) {
                    Text(
                        "TREND: ${analysis.trend}",
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        color = when (analysis.trend) {
                            "UPTREND" -> lowColor
                            "DOWNTREND" -> Color(0xFFFF7185)
                            else -> Color(0xFFFFC16B)
                        },
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
            if (data.size < 8) {
                Box(Modifier.fillMaxWidth().height(220.dp), contentAlignment = Alignment.Center) {
                    Text("Waiting for confirmed structure…", color = Color(0xFF9AA9BF))
                }
            } else {
                val visible = data.takeLast(120)
                val startIndex = data.size - visible.size
                // The chart consumes every independently confirmed raw S/R pivot.
                // Trend classification continues to use its separate alternating stream.
                val allPivots = remember(data, analysis.trend, rule3Swings) {
                    val existingRulePivots = MarketPulseStep12Engine.confirmedSwingsForChart(data)
                    val plottedRule3Pivots = rule3Swings.mapNotNull { event ->
                        val index = data.indexOfFirst { it.time == event.candleTime }
                        if (index < 0) null else Step12Swing(index, event.price, event.high, "RULE_3")
                    }
                    (existingRulePivots + plottedRule3Pivots)
                        .distinctBy { Triple(it.index, it.high, it.price) }
                        .sortedBy { it.index }
                }
                val labelledPivots = remember(allPivots) {
                    var previousHigh: Step12Swing? = null
                    var previousLow: Step12Swing? = null
                    allPivots.map { pivot ->
                        val label = if (pivot.high) {
                            val prior = previousHigh
                            previousHigh = pivot
                            when {
                                prior == null -> "H"
                                pivot.price > prior.price -> "HH"
                                pivot.price < prior.price -> "LH"
                                else -> "EQH"
                            }
                        } else {
                            val prior = previousLow
                            previousLow = pivot
                            when {
                                prior == null -> "L"
                                pivot.price > prior.price -> "HL"
                                pivot.price < prior.price -> "LL"
                                else -> "EQL"
                            }
                        }
                        pivot to label
                    }
                }
                val visiblePivots = labelledPivots.filter { it.first.index >= startIndex }
                // Scale around confirmed swing prices, not every candle wick.
                // A single unconfirmed spike must not squash the whole structure.
                // Include the latest independent S/R wick levels in the scale.
                // Otherwise a valid fresh support/resistance can be outside the
                // structure chart's pivot-only range and its line is silently hidden.
                val pivotPrices = visiblePivots.map { (pivot, _) -> pivot.price } +
                    listOfNotNull(
                        analysis.supportLevel,
                        analysis.resistanceLevel,
                        analysis.trendStartLevel,
                        analysis.rule1SupportLevel,
                        analysis.rule1ResistanceLevel,
                        analysis.rule2SupportLevel,
                        analysis.rule2ResistanceLevel,
                        analysis.rule3SupportLevel,
                        analysis.rule3ResistanceLevel
                    )
                val baseMin = pivotPrices.minOrNull() ?: visible.minOf { it.low }
                val baseMax = pivotPrices.maxOrNull() ?: visible.maxOf { it.high }
                val baseRange = (baseMax - baseMin).coerceAtLeast(
                    max(abs(baseMax) * 0.000001, 0.0000001)
                )
                val scaleMin = baseMin - baseRange * 0.12
                val scaleMax = baseMax + baseRange * 0.12
                val range = (scaleMax - scaleMin).coerceAtLeast(0.0000001)
                val chartMin = scaleMin
                val chartMax = scaleMax
                // Origin and S/R values are already included in the scale above;
                // draw their actual confirmed levels rather than filtering them
                // out because they sit beyond the visible pivot cluster.
                fun isNearVisibleRange(level: Double): Boolean =
                    level.isFinite() && level >= chartMin && level <= chartMax
Text(
                text = if (triangle.detected) {
                    "DESCENDING TRIANGLE • APEX ${triangle.apexIndex?.let { String.format(Locale.US, "%.1f", it) } ?: "—"}"
                } else {
                    "TRIANGLE: WAIT • ${triangle.reason}"
                },
                color = if (triangle.detected) Color(0xFFFFD166) else Color(0xFF9AA4B2),
                style = MaterialTheme.typography.bodySmall
            )
                            Canvas(Modifier.fillMaxWidth().height(250.dp)) {
                    val leftPad = 8.dp.toPx()
                    val rightPad = 8.dp.toPx()
                    val topPad = 12.dp.toPx()
                    val bottomPad = 12.dp.toPx()
                    val plotWidth = (size.width - leftPad - rightPad).coerceAtLeast(1f)
                    val plotHeight = (size.height - topPad - bottomPad).coerceAtLeast(1f)
                    fun xFor(localIndex: Int): Float = leftPad + (localIndex.toFloat() / (visible.size - 1).coerceAtLeast(1)) * plotWidth
                    fun yFor(value: Double): Float = topPad + ((chartMax - value) / range).toFloat() * plotHeight

                    for (fraction in 0..4) {
                        val y = topPad + plotHeight * fraction / 4f
                        drawLine(grid, Offset(leftPad, y), Offset(size.width - rightPad, y), 1.dp.toPx())
                    }

                    // Automatically draw the confirmed descending-triangle boundaries.
                    if (triangle.detected) {
                        fun drawTriangleBoundary(line: TriangleLine?, color: Color) {
                            if (line == null) return
                            val x1 = xFor(line.firstIndex - startIndex)
                            val x2 = xFor(line.secondIndex - startIndex)
                            val y1 = yFor(line.firstPrice)
                            val y2 = yFor(line.secondPrice)
                            drawLine(color, Offset(x1, y1), Offset(x2, y2), 2.6.dp.toPx())
                            triangle.apexIndex?.let { apex ->
                                val apexX = xFor(apex.toInt() - startIndex)
                                val apexY = yFor(line.priceAt(apex))
                                drawLine(
                                    color.copy(alpha = 0.65f),
                                    Offset(x2, y2),
                                    Offset(apexX, apexY),
                                    1.5.dp.toPx()
                                )
                            }
                        }
                        drawTriangleBoundary(triangle.resistanceLine, Color(0xFFFF6B6B))
                        drawTriangleBoundary(triangle.supportLine, Color(0xFF55D6BE))
                        triangle.apexIndex?.let { apex ->
                            val apexX = xFor(apex.toInt() - startIndex)
                            drawLine(
                                Color(0xFFFFD166),
                                Offset(apexX, topPad),
                                Offset(apexX, topPad + plotHeight),
                                1.6.dp.toPx()
                            )
                        }
                    }

                    // Keep the full fetched pivot history for trendline selection;
                    // off-screen points are naturally clipped by Canvas.
                    val plottedPoints: List<StructurePlotPoint> =
                        labelledPivots.map { entry: Pair<Step12Swing, String> ->
                            val pivot: Step12Swing = entry.first
                            val label: String = entry.second
                            StructurePlotPoint(
                                index = pivot.index,
                                point = Offset(
                                    xFor(pivot.index - startIndex),
                                    yFor(pivot.price)
                                ),
                                active = pivot.index in analysis.activeSwingIndices,
                                high = pivot.high,
                                label = label
                            )
                        }

                    // A Support ring is committed only when the next Resistance
                    // is confirmed; a Resistance ring waits for the next Support.
                    // This preserves the user's pivot-to-next-opposite-pivot window.
                    fun segmentPressure(start: Int, end: Int, buying: Boolean): Double {
                        val from = start.coerceIn(0, data.lastIndex)
                        val to = end.coerceIn(from, data.lastIndex)
                        if (to <= from) return 0.0
                        var total = 0.0
                        var count = 0
                        for (i in from until to) {
                            val c = data[i]
                            val candleRange = (c.high - c.low).coerceAtLeast(0.0)
                            if (!c.isClosed || candleRange <= 0.0) continue
                            val body = abs(c.close - c.open)
                            val upper = (c.high - max(c.open, c.close)).coerceAtLeast(0.0)
                            val lower = (min(c.open, c.close) - c.low).coerceAtLeast(0.0)
                            val green = c.close >= c.open
                            val buy = if (green) body + lower else lower
                            val sell = if (green) upper else body + upper
                            total += ((if (buying) buy else sell) / candleRange) * 100.0
                            count++
                        }
                        return if (count == 0) 0.0 else (total / count).coerceIn(0.0, 100.0)
                    }
                    // Keep only confirmed pivots that have a later confirmed pivot
                    // of the opposite side. These are display connections only;
                    // they do not alter pivot confirmation or any trading rules.
                    val committedPoints: List<StructurePlotPoint> =
                        plottedPoints.filter { pivot: StructurePlotPoint ->
                            plottedPoints.any { candidate: StructurePlotPoint ->
                                candidate.index > pivot.index &&
                                    candidate.high != pivot.high
                            }
                        }
                    val committedSupportPoints = committedPoints.filter { !it.high }
                    val committedResistancePoints = committedPoints.filter { it.high }

                    // Draw every consecutive committed Support-to-Support segment.
                    committedSupportPoints.zipWithNext().forEach { pair ->
                        drawLine(
                            Color.White.copy(alpha = 0.92f),
                            pair.first.point,
                            pair.second.point,
                            2.6.dp.toPx()
                        )
                    }

                    // Draw every consecutive committed Resistance-to-Resistance segment.
                    committedResistancePoints.zipWithNext().forEach { pair ->
                        drawLine(
                            Color(0xFFFFD21F).copy(alpha = 0.96f),
                            pair.first.point,
                            pair.second.point,
                            2.6.dp.toPx()
                        )
                    }

                    // Draw the alternating Support/Resistance structure as a zigzag.
                    // This connects the confirmed sequence without changing detection.
                    committedPoints.zipWithNext().forEach { pair ->
                        drawLine(
                            Color(0xFFB66CFF).copy(alpha = 0.88f),
                            pair.first.point,
                            pair.second.point,
                            1.8.dp.toPx()
                        )
                    }

                    committedPoints.forEach { pivot: StructurePlotPoint ->
                        val isResistance: Boolean = pivot.high
                        val nextOpposite: StructurePlotPoint? =
                            committedPoints.firstOrNull { candidate: StructurePlotPoint ->
                                candidate.index > pivot.index && candidate.high != pivot.high
                            }
                        val pressurePercent: Double = nextOpposite?.let { oppositePoint: StructurePlotPoint ->
                            segmentPressure(pivot.index, oppositePoint.index, buying = !isResistance)
                        } ?: 0.0
                        val pressureStrength = classifyPressure(pressurePercent)
                        val ringColor = if (isResistance) Color(0xFFFFD21F) else Color.White
                        // Keep exactly two circle identities (white Support, yellow
                        // Resistance). Pressure changes only shade/glow, never size.
                        val haloAlpha = when (pressureStrength) {
                            PressureStrength.WEAK -> 0.07f
                            PressureStrength.MEDIUM -> 0.15f
                            PressureStrength.STRONG -> 0.25f
                        }
                        val ringAlpha = when (pressureStrength) {
                            PressureStrength.WEAK -> 0.48f
                            PressureStrength.MEDIUM -> 0.72f
                            PressureStrength.STRONG -> 0.98f
                        }
                        val ringRadius = 3.0.dp.toPx()
                        drawCircle(ringColor.copy(alpha = haloAlpha + 0.04f * ringPulse), radius = ringRadius * (1.45f + 0.18f * ringPulse), center = pivot.point)
                        drawCircle(ringColor.copy(alpha = ringAlpha), radius = ringRadius, center = pivot.point, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.4.dp.toPx()))
                        val pivotLabel: String = pivot.label
                        val labelPaint = android.graphics.Paint().apply {
                            color = if (pivot.high) android.graphics.Color.rgb(255, 210, 31)
                                else android.graphics.Color.WHITE
                            textSize = 10.dp.toPx()
                            isAntiAlias = true
                            isFakeBoldText = true
                            alpha = if (pivot.active) 255 else 125
                        }
                        val labelY = if (pivot.high) pivot.point.y - 8.dp.toPx()
                            else pivot.point.y + 15.dp.toPx()
                        if (pivot.point.x in leftPad..(size.width - rightPad)) {
                            drawContext.canvas.nativeCanvas.drawText(
                                pivotLabel,
                                (pivot.point.x - labelPaint.measureText(pivotLabel) / 2f)
                                    .coerceIn(leftPad, size.width - rightPad - labelPaint.measureText(pivotLabel)),
                                labelY.coerceIn(topPad + labelPaint.textSize, topPad + plotHeight),
                                labelPaint
                            )
                        }
                    }

                    // Draw origin levels from the same analysis result used by
                    // the trend panel. Historical levels stay faint; active stays bright.
                    analysis.historicalOrigins.forEach { oldOrigin ->
                        if (oldOrigin.candleIndex >= startIndex && isNearVisibleRange(oldOrigin.price)) {
                            val y = yFor(oldOrigin.price)
                            if (y in topPad..(topPad + plotHeight)) {
                                drawLine(highColor.copy(alpha = 0.24f), Offset(leftPad, y), Offset(size.width - rightPad, y), 1.dp.toPx())
                            }
                        }
                    }
                    analysis.trendStartLevel?.takeIf(::isNearVisibleRange)?.let { trendLevel ->
                        val y = yFor(trendLevel)
                        if (y in topPad..(topPad + plotHeight)) {
                            val originColor = if (analysis.trend == "UPTREND") Color(0xFF35D07F) else Color(0xFFFF4D5A)
                            drawLine(originColor, Offset(leftPad, y), Offset(size.width - rightPad, y), 2.4.dp.toPx())
                            drawCircle(originColor, radius = 9.dp.toPx(), center = Offset(xFor((analysis.trendStartIndex ?: startIndex) - startIndex), y), style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.8.dp.toPx()))
                            val p = android.graphics.Paint().apply {
                                color = if (analysis.trend == "UPTREND") android.graphics.Color.rgb(53, 208, 127) else android.graphics.Color.rgb(255, 77, 90)
                                textSize = 10.dp.toPx()
                                isAntiAlias = true
                                isFakeBoldText = true
                            }
                            val ruleLabel = if (analysis.trend == "UPTREND") "HL + HH" else if (analysis.trend == "DOWNTREND") "LH + LL" else "WAITING FOR STRUCTURE"
                            val label = "${analysis.trend} START • $ruleLabel • ${String.format(Locale.US, "%.2f", trendLevel)}"
                            drawContext.canvas.nativeCanvas.drawText(label, leftPad + 4.dp.toPx(), (y - 5.dp.toPx()).coerceAtLeast(topPad + p.textSize), p)
                        }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                        Text("Swing High", color = highColor, style = MaterialTheme.typography.labelSmall)
                        Text("Swing Low", color = lowColor, style = MaterialTheme.typography.labelSmall)
                    }
                    Text("UPTREND starts on HL + HH • DOWNTREND starts on LH + LL", color = Color(0xFF9AA9BF), style = MaterialTheme.typography.labelSmall)
                    Text("White lines connect confirmed Supports • yellow lines connect confirmed Resistances • purple zigzag connects alternating confirmed pivots", color = Color(0xFF9AA9BF), style = MaterialTheme.typography.labelSmall)
                    Text("Trend origin: green for Uptrend, red for Downtrend", color = swingLine, style = MaterialTheme.typography.labelSmall)
                }
                Text(
                    "Rule 1 and Rule 2 remain unchanged. Rule 3 is an independent interaction-candle layer: it uses ordered Binance trade prices, starts only from an already confirmed pivot, and commits its candidates only after the interaction candle closes. Rule 3 levels are retained separately and then added to structure analysis. White lines connect consecutive committed Support rings, yellow lines connect consecutive committed Resistance rings, and purple zigzag lines connect the alternating committed pivot sequence. These are drawing-only connections; pivot confirmation and trading calculations are unchanged. This view uses the same ${data.size} selected-timeframe candles as the candlestick chart.",
                    color = Color(0xFF9AA9BF),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

@Composable
private fun TrendPressurePanel(
    report: Step12Analysis,
    timeframe: String,
    candles: List<Candle>,
    positionState: PositionEngineState
) {
    val accent = Color(0xFF55D6BE)
    val muted = Color(0xFF9FB0C8)
    val panel = Color(0xFF111827)

    // Count candles strictly from the currently confirmed trend-origin candle.
    // Only closed candles are included so a changing live candle cannot distort counts.
    val activeTrendCandles = remember(report.trendStartTime, candles) {
        activeClosedCandlesFromOrigin(candles, report.trendStartTime)
    }
    val totalTrendCandles = activeTrendCandles.size
    val greenCandles = activeTrendCandles.count { it.close > it.open }
    val redCandles = activeTrendCandles.count { it.close < it.open }
    val dojiCandles = activeTrendCandles.count { it.close == it.open }

    val tradeSetup = remember(report, candles) {
        MarketPulseTradeSetupEngine.evaluate(candles, report)
    }
    val trendColor = when (report.trend) {
        "UPTREND" -> accent
        "DOWNTREND" -> Color(0xFFFF7185)
        else -> Color(0xFFFFC16B)
    }
    val positionColor = when (positionState.side) {
        PositionSide.BUY -> accent
        PositionSide.SELL -> Color(0xFFFF7185)
        PositionSide.FLAT -> Color(0xFFFFC16B)
    }
    val setupColor = when (tradeSetup.signal) {
        "BUY SETUP" -> accent
        "SELL SETUP" -> Color(0xFFFF7185)
        else -> Color(0xFFFFC16B)
    }
    fun price(value: Double?): String =
        value?.let { String.format(Locale.US, "%.2f", it) } ?: "—"
    fun pct(value: Double): String = String.format(Locale.US, "%.1f%%", value)

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF0D1726))
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("MARKETPULSE AI", color = accent, style = MaterialTheme.typography.titleMedium)
                Text(timeframe, color = Color.White, style = MaterialTheme.typography.labelLarge)
            }

            Card(
                colors = CardDefaults.cardColors(containerColor = panel),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("CURRENT TIMEFRAME TREND", color = muted, style = MaterialTheme.typography.labelSmall)
                    Text(report.trend, color = trendColor, style = MaterialTheme.typography.headlineSmall)
                    Text(report.trendState, color = muted, style = MaterialTheme.typography.bodySmall)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column {
                            Text("TREND ORIGIN PRICE", color = muted, style = MaterialTheme.typography.labelSmall)
                            Text(price(report.trendStartLevel), color = Color.White, style = MaterialTheme.typography.titleMedium)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("ACTIVE TREND CANDLES", color = muted, style = MaterialTheme.typography.labelSmall)
                            Text(totalTrendCandles.toString(), color = Color.White, style = MaterialTheme.typography.titleMedium)
                        }
                    }
                }
            }

            Text("ACTIVE TREND CANDLE COUNT", color = accent, style = MaterialTheme.typography.titleSmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Card(
                    modifier = Modifier.weight(1f),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF12352F))
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("TOTAL", color = muted, style = MaterialTheme.typography.labelSmall)
                        Text(totalTrendCandles.toString(), color = Color.White, style = MaterialTheme.typography.headlineMedium)
                        Text("Closed candles", color = muted, style = MaterialTheme.typography.labelSmall)
                    }
                }
                Card(
                    modifier = Modifier.weight(1f),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF12352F))
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("GREEN", color = muted, style = MaterialTheme.typography.labelSmall)
                        Text(greenCandles.toString(), color = accent, style = MaterialTheme.typography.headlineMedium)
                        Text("Bullish candles", color = muted, style = MaterialTheme.typography.labelSmall)
                    }
                }
                Card(
                    modifier = Modifier.weight(1f),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF3A202B))
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("RED", color = muted, style = MaterialTheme.typography.labelSmall)
                        Text(redCandles.toString(), color = Color(0xFFFF7185), style = MaterialTheme.typography.headlineMedium)
                        Text("Bearish candles", color = muted, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            if (dojiCandles > 0) {
                Text("Doji / unchanged candles: $dojiCandles", color = muted, style = MaterialTheme.typography.labelSmall)
            }

            Text("CANDLE-COLOUR PRESSURE", color = accent, style = MaterialTheme.typography.titleSmall)

            @Composable
            fun PressurePair(title: String, buying: Double, selling: Double, titleColor: Color) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = panel),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Text(title, color = titleColor, style = MaterialTheme.typography.titleSmall)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Buying", color = accent)
                            Text(pct(buying), color = Color.White)
                        }
                        LinearProgressIndicator(
                            progress = { (buying / 100.0).toFloat().coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                            color = accent,
                            trackColor = Color(0xFF263548)
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Selling", color = Color(0xFFFF7185))
                            Text(pct(selling), color = Color.White)
                        }
                        LinearProgressIndicator(
                            progress = { (selling / 100.0).toFloat().coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                            color = Color(0xFFFF7185),
                            trackColor = Color(0xFF263548)
                        )
                        Text(
                            "Group total: ${(buying + selling).roundToInt()}%",
                            color = muted,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            PressurePair("GREEN CANDLES • BUY / SELL", report.greenBuyingPercent, report.greenSellingPercent, accent)
            PressurePair("RED CANDLES • BUY / SELL", report.redBuyingPercent, report.redSellingPercent, Color(0xFFFF7185))

            Text("OVERALL PRESSURE • GREEN + RED", color = accent, style = MaterialTheme.typography.titleSmall)
            Card(colors = CardDefaults.cardColors(containerColor = panel), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Total Buying Pressure", color = accent)
                        Text(pct(report.buyingPercent), color = Color.White)
                    }
                    LinearProgressIndicator(
                        progress = { (report.buyingPercent / 100.0).toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = accent,
                        trackColor = Color(0xFF263548)
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Total Selling Pressure", color = Color(0xFFFF7185))
                        Text(pct(report.sellingPercent), color = Color.White)
                    }
                    LinearProgressIndicator(
                        progress = { (report.sellingPercent / 100.0).toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = Color(0xFFFF7185),
                        trackColor = Color(0xFF263548)
                    )
                    Text(
                        "BUY + SELL = ${(report.buyingPercent + report.sellingPercent).roundToInt()}% • ${report.dominantSide}",
                        color = Color.White,
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text("Overall strength: ${report.buyingSignal} BUY / ${report.sellingSignal} SELL", color = muted, style = MaterialTheme.typography.bodySmall)
                }
            }

            Text("KEY PRICE LEVELS", color = accent, style = MaterialTheme.typography.titleSmall)
            Card(colors = CardDefaults.cardColors(containerColor = panel), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Resistance", color = Color(0xFFFFC16B))
                        Text(price(report.resistanceLevel), color = Color.White)
                    }
                    Divider(color = Color(0xFF34445C))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Support", color = accent)
                        Text(price(report.supportLevel), color = Color.White)
                    }
                }
            }

            Text("REVERSAL SETUP", color = accent, style = MaterialTheme.typography.titleSmall)
            Card(colors = CardDefaults.cardColors(containerColor = panel), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(tradeSetup.signal, color = setupColor, style = MaterialTheme.typography.titleMedium)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Pattern", color = muted)
                        Text(tradeSetup.pattern, color = Color.White)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Pattern volume", color = muted)
                        Text(price(tradeSetup.patternVolume), color = Color.White)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Active-trend avg. volume", color = muted)
                        Text(price(tradeSetup.trendAverageVolume), color = Color.White)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Volume confirmed", color = muted)
                        Text(if (tradeSetup.volumeConfirmed) "YES" else "NO", color = if (tradeSetup.volumeConfirmed) accent else Color(0xFFFFC16B))
                    }
                    Text(tradeSetup.reason, color = muted, style = MaterialTheme.typography.bodySmall)
                }
            }

            Text("ACTIVE POSITION", color = accent, style = MaterialTheme.typography.titleSmall)
            Card(colors = CardDefaults.cardColors(containerColor = panel), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(positionState.side.name, color = positionColor, style = MaterialTheme.typography.titleLarge)
                        Text(positionState.lastAction, color = muted, style = MaterialTheme.typography.labelMedium)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Entry", color = muted)
                        Text(price(positionState.entryPrice), color = Color.White)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Position SL", color = muted)
                        Text(price(positionState.stopLoss), color = Color(0xFFFFC16B))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Exit price", color = muted)
                        Text(price(positionState.realizedExitPrice), color = Color.White)
                    }
                    Text(positionState.lastReason, color = muted, style = MaterialTheme.typography.bodySmall)
                }
            }

            Text(
                "Candle count and pressure reset automatically when a new confirmed trend starts.",
                color = muted,
                style = MaterialTheme.typography.labelSmall
            )
            Text(
                "Pressure: 0–69% Weak • 70–89% Medium • 90–100% Strong",
                color = muted,
                style = MaterialTheme.typography.labelSmall
            )
            Text(
                "Analytical signals only — no live exchange orders are placed.",
                color = Color(0xFFFFC16B),
                style = MaterialTheme.typography.labelSmall
            )
        }
    }
}
