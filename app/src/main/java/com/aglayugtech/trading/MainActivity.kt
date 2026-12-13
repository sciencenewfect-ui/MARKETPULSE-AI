package com.aglayugtech.trading

import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
    value >= 80.0 -> PressureStrength.STRONG      // 80–100%
    value >= 60.0 -> PressureStrength.MEDIUM      // 60–79%
    else -> PressureStrength.WEAK                 // 0–59%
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
    val rule3ResistanceIndex: Int? = null,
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
    // Rule 3 confirms only from fully closed candles. Intrabar paths are retained
    // by the feed for diagnostics, but OHLC close state is the confirmation gate.
    if (trend != "UPTREND" && trend != "DOWNTREND") return emptyList()

    data class Group(val green: Boolean, val members: List<Pair<Int, Candle>>) {
        val high: Pair<Int, Candle> get() = members.maxBy { it.second.high }
        val low: Pair<Int, Candle> get() = members.minBy { it.second.low }
        val firstIndex: Int get() = members.first().first
        val lastIndex: Int get() = members.last().first
    }

    val closed = candles.mapIndexedNotNull { index, candle ->
        if (!candle.isClosed || candle.close == candle.open) null else index to candle
    }
    if (closed.size < 3) return emptyList()

    val groups = mutableListOf<Group>()
    closed.forEach { item ->
        val green = item.second.close > item.second.open
        val previous = groups.lastOrNull()
        if (previous != null && previous.green == green &&
            previous.lastIndex + 1 == item.first
        ) {
            groups[groups.lastIndex] = previous.copy(members = previous.members + item)
        } else {
            groups += Group(green, listOf(item))
        }
    }
    if (groups.size < 3) return emptyList()

    val basePivots = MarketPulseStep12Engine.confirmedSwingsForChart(candles)
    val requiredBaseHigh = trend == "DOWNTREND"
    val result = mutableListOf<Rule3ConfirmedSwing>()

    // Scan forward through every eligible group pair after each confirmed base.
    // A failed pair advances the scanner; it does not terminate the whole search.
    for (base in basePivots.sortedBy { it.index }) {
        if (base.high != requiredBaseHigh) continue
        var cursor = groups.indexOfFirst { it.firstIndex > base.index }
        if (cursor < 0) continue

        if (trend == "UPTREND") {
            while (cursor < groups.size - 2) {
                val greenIndex = (cursor until groups.size).firstOrNull { groups[it].green } ?: break
                val redIndex = (greenIndex + 1 until groups.size).firstOrNull { !groups[it].green } ?: break
                val green = groups[greenIndex]
                val red = groups[redIndex]
                val greenHigh = green.high.second.high
                val greenLow = green.low.second.low
                val redHigh = red.high.second.high
                val redLow = red.low.second.low

                // The completed Red group must cover the Green group's range
                // and extend below it or close below its lower boundary.
                val redClosesBelowGreen = red.members.any { it.second.close < greenLow }
                val redEngulfsAndBreaks = redHigh >= greenHigh &&
                    redLow <= greenLow && (redLow < greenLow || redClosesBelowGreen)
                if (!redEngulfsAndBreaks) {
                    cursor = redIndex + 1
                    continue
                }

                result += Rule3ConfirmedSwing(green.high.second.time, greenHigh, true)

                val recoveryIndex = (redIndex + 1 until groups.size).firstOrNull { groups[it].green }
                    ?: break
                val recovery = groups[recoveryIndex]
                // At least one closed Green candle must trade below the Red
                // group's Low and finish Green. The Support is the lowest wick
                // of that complete confirming Green group.
                val recoveryConfirmed = recovery.members.any {
                    it.second.low < redLow && it.second.close > it.second.open
                }
                if (recoveryConfirmed) {
                    result += Rule3ConfirmedSwing(recovery.low.second.time, recovery.low.second.low, false)
                }
                cursor = recoveryIndex + 1
            }
        } else {
            while (cursor < groups.size - 2) {
                val redIndex = (cursor until groups.size).firstOrNull { !groups[it].green } ?: break
                val greenIndex = (redIndex + 1 until groups.size).firstOrNull { groups[it].green } ?: break
                val red = groups[redIndex]
                val green = groups[greenIndex]
                val redHigh = red.high.second.high
                val redLow = red.low.second.low
                val greenHigh = green.high.second.high
                val greenLow = green.low.second.low

                // Exact inverse: completed Green group covers the Red range
                // and extends above it or closes above its upper boundary.
                val greenClosesAboveRed = green.members.any { it.second.close > redHigh }
                val greenEngulfsAndBreaks = greenHigh >= redHigh &&
                    greenLow <= redLow && (greenHigh > redHigh || greenClosesAboveRed)
                if (!greenEngulfsAndBreaks) {
                    cursor = greenIndex + 1
                    continue
                }

                result += Rule3ConfirmedSwing(red.low.second.time, redLow, false)

                val continuationIndex = (greenIndex + 1 until groups.size).firstOrNull { !groups[it].green }
                    ?: break
                val continuation = groups[continuationIndex]
                // At least one closed Red candle must trade above the Green
                // group's High and finish Red. Resistance uses that full Red
                // group's highest wick.
                val continuationConfirmed = continuation.members.any {
                    it.second.high > greenHigh && it.second.close < it.second.open
                }
                if (continuationConfirmed) {
                    result += Rule3ConfirmedSwing(
                        continuation.high.second.time,
                        continuation.high.second.high,
                        true
                    )
                }
                cursor = continuationIndex + 1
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
    private const val RIGHT_BARS = 0

    fun detectDescendingTriangle(candles: List<Candle>): DescendingTriangleResult =
        MarketPulseTriangleEngine.detect(candles, confirmedRawSwings(candles))

    fun analyze(candles: List<Candle>): Step12Analysis {
        if (candles.size < LEFT_BARS + RIGHT_BARS + 5) {
            return empty("Waiting for enough candles to confirm Support/Resistance")
        }

        // Keep confirmedRawSwings() and all Support/Resistance confirmation
        // rules untouched. Evaluate every historical confirmed level against
        // the candles that followed THAT level, so a later S/R shift cannot
        // erase an earlier valid breakout (a common source of missing 15m signals).
        val confirmedPivots = confirmedRawSwings(candles).sortedBy { it.index }
        val highs = confirmedPivots.filter { it.high }
        val lows = confirmedPivots.filter { !it.high }
        val lastResistance = highs.lastOrNull()
        val lastSupport = lows.lastOrNull()
        val support = lastSupport?.price
        val resistance = lastResistance?.price
        val latestClosedIndex = candles.indexOfLast { it.isClosed }.takeIf { it >= 0 }
        val latestClosedCandle = latestClosedIndex?.let { candles[it] }

        data class ConfirmedTrendEvent(
            val direction: String,
            val confirmationIndex: Int,
            val brokenLevel: Double,
            val originPivot: Step12Swing        )

        val confirmedTrendEvents = mutableListOf<ConfirmedTrendEvent>()

        // NEW DOWNTREND RULE:
        // R1 = first confirmed Resistance; R2 = the next lower confirmed Resistance.
        // The Support between them is the prior Support reference. A fully closed
        // candle must close below it AFTER R2. Once confirmed, the new downtrend
        // starts at R2 HIGH (the reversal-confirming lower high).
        for (i in 0 until (highs.size - 1).coerceAtLeast(0)) {
            val r1 = highs[i]
            val r2 = highs[i + 1]
            if (r2.price >= r1.price) continue

            val priorSupport = lows.lastOrNull {
                it.index > r1.index && it.index < r2.index
            } ?: continue

            // Cancel this downtrend candidate if any fully closed candle
            // after R2 makes a higher high above R1 before the Support break.
            // The first qualifying event decides: invalidation or confirmation.
            val firstDownEvent = candles.withIndex().firstOrNull { (index, candle) ->
                index > r2.index && candle.isClosed &&
                    (candle.high > r1.price || candle.close < priorSupport.price)
            } ?: continue
            val confirmation = firstDownEvent.takeIf { (_, candle) ->
                candle.high <= r1.price && candle.close < priorSupport.price
            } ?: continue

            confirmedTrendEvents += ConfirmedTrendEvent(
                direction = "DOWNTREND",
                confirmationIndex = confirmation.index,
                brokenLevel = priorSupport.price,
                originPivot = r2            )
        }

        // NEW UPTREND RULE — exact inverse:
        // S1 = first confirmed Support. S2 = the next confirmed Support
        // and it must be higher than S1. The Resistance between S1 and S2 is
        // the prior Resistance reference. A fully closed candle must close
        // above it AFTER S2. The new uptrend starts at S2 LOW (the confirming higher low).
        for (i in 0 until (lows.size - 1).coerceAtLeast(0)) {
            val s1 = lows[i]
            val s2 = lows[i + 1]
            if (s2.price <= s1.price) continue

            val priorResistance = highs.lastOrNull {
                it.index > s1.index && it.index < s2.index
            } ?: continue

            // Cancel this uptrend candidate if any fully closed candle
            // after S2 makes a lower low below S1 before the Resistance break.
            // The first qualifying event decides: invalidation or confirmation.
            val firstUpEvent = candles.withIndex().firstOrNull { (index, candle) ->
                index > s2.index && candle.isClosed &&
                    (candle.low < s1.price || candle.close > priorResistance.price)
            } ?: continue
            val confirmation = firstUpEvent.takeIf { (_, candle) ->
                candle.low >= s1.price && candle.close > priorResistance.price
            } ?: continue

            confirmedTrendEvents += ConfirmedTrendEvent(
                direction = "UPTREND",
                confirmationIndex = confirmation.index,
                brokenLevel = priorResistance.price,
                originPivot = s2            )
        }

        // The newest fully confirmed structure event owns the current trend.
        // Price retesting an old broken level cannot make the trend flicker.
        val activeBreak = confirmedTrendEvents.maxByOrNull { it.confirmationIndex }

        val trend = activeBreak?.direction ?: "TREND NOT CONFIRMED"
        val origin = activeBreak?.originPivot
        val trendStartIndex = origin?.index
        val trendStartTime = trendStartIndex?.let { candles.getOrNull(it)?.time }
        val trendStartLevel = origin?.price
        val trendState = when (trend) {
            "DOWNTREND" -> "DOWNTREND: R2 lower-high is origin; fully closed candle closed below the Support between R1 and R2"
            "UPTREND" -> "UPTREND: S2 higher-low is origin; fully closed candle closed above the Resistance between S1 and S2"
            else -> "WAITING: lower Resistance + Support break for DOWN, or higher Support + Resistance break for UP"
        }

        // Trend-direction pressure uses only candles matching the confirmed trend:
        // UPTREND = green candles only; DOWNTREND = red candles only.
        // Opposite-colour candles and dojis cannot dilute the active trend pressure.
        val activeTrendPressureCandles =
            activeClosedCandlesFromOrigin(candles, trendStartTime)
                .filter { it.close != it.open }
        val greenCandlesForPressure =
            activeTrendPressureCandles.filter { it.close > it.open }
        val redCandlesForPressure =
            activeTrendPressureCandles.filter { it.close < it.open }

        val greenPressure = calculatePressureAverages(greenCandlesForPressure)
        val redPressure = calculatePressureAverages(redCandlesForPressure)
        val trendPressureCandles = when (trend) {
            "UPTREND" -> greenCandlesForPressure
            "DOWNTREND" -> redCandlesForPressure
            else -> activeTrendPressureCandles
        }
        val pressure = calculatePressureAverages(trendPressureCandles)
        val dominant = when {
            pressure.first > pressure.second -> "BUYERS"
            pressure.second > pressure.first -> "SELLERS"
            else -> "BALANCED"
        }

        return Step12Analysis(
            trend = trend,
            trendState = trendState,
            trendStartIndex = trendStartIndex,
            trendStartTime = trendStartTime,
            trendStartLevel = trendStartLevel,
            historicalOrigins = if (origin != null) listOf(
                TrendOrigin(trend, origin.index, origin.price)
            ) else emptyList(),
            supportLevel = support,
            resistanceLevel = resistance,
            buyingPercent = pressure.first,
            sellingPercent = pressure.second,
            buyingSignal = classifyPressure(pressure.first).displayName(),
            sellingSignal = classifyPressure(pressure.second).displayName(),
            dominantSide = dominant,
            pressure = "CANDLE PRESSURE • $trend",
            bsl = resistance,
            ssl = support,
            analyzedCandles = pressure.third,
            message = "After reversal confirmation, the new trend origin is the confirming R2 lower-high or S2 higher-low; candle count and pressure start from that candle.",
            activeSwingIndices = confirmedPivots.map { it.index },
            latestConfirmedSwingLevel = confirmedPivots.lastOrNull()?.price,
            latestConfirmedSwingIsHigh = confirmedPivots.lastOrNull()?.high,
            latestConfirmedSwingIndex = confirmedPivots.lastOrNull()?.index,
            trendInvalidated = false,
            greenBuyingPercent = greenPressure.first,
            greenSellingPercent = greenPressure.second,
            redBuyingPercent = redPressure.first,
            redSellingPercent = redPressure.second,
            // confirmedRawSwings() emits the alternating, fully confirmed
            // S/R pivots as SEQUENTIAL. Feed those actual latest pivots into
            // the structure slots; filtering only RULE_1/RULE_2 made both levels
            // permanently null on the Multi-Factor page.
            rule1SupportLevel = lastSupport?.price,
            rule1SupportIndex = lastSupport?.index,
            rule1ResistanceLevel = lastResistance?.price,
            rule1ResistanceIndex = lastResistance?.index,
            rule2SupportLevel = confirmedPivots.lastOrNull { !it.high && it.sourceRule == "RULE_2" }?.price,
            rule2SupportIndex = confirmedPivots.lastOrNull { !it.high && it.sourceRule == "RULE_2" }?.index,
            rule2ResistanceLevel = confirmedPivots.lastOrNull { it.high && it.sourceRule == "RULE_2" }?.price,
            rule2ResistanceIndex = confirmedPivots.lastOrNull { it.high && it.sourceRule == "RULE_2" }?.index,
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

    // Chart-only swing markers: show locally confirmed wick highs/lows without
    // waiting for candles to the right. A closed candle is eligible as soon as
    // its left-side comparison is available. Trading S/R rules remain separate.
    internal fun confirmedSwingsForChart(candles: List<Candle>): List<Step12Swing> {
        if (candles.size < LEFT_BARS + RIGHT_BARS + 1) return emptyList()
        val result = mutableListOf<Step12Swing>()
        for (index in LEFT_BARS until candles.size - RIGHT_BARS) {
            val pivot = candles[index]
            if (!pivot.isClosed) continue
            val left = (index - LEFT_BARS until index).map { candles[it] }
            val right = (index + 1..index + RIGHT_BARS).map { candles[it] }
            // Treat equal-price plateaus as one swing instead of rejecting
            // every candle in the plateau. The pivot must be at least as high
            // as the candle(s) to its left and strictly higher than the next
            // two closed candles to its right. Low pivots use the inverse rule.
            val leftClosed = left.all { it.isClosed }
            val confirmedHigh = leftClosed &&
                left.all { pivot.high >= it.high } &&
                right.all { it.isClosed && pivot.high > it.high }
            val confirmedLow = leftClosed &&
                left.all { pivot.low <= it.low } &&
                right.all { it.isClosed && pivot.low < it.low }
            if (confirmedHigh) result += Step12Swing(index, pivot.high, true, "CHART_SWING")
            if (confirmedLow) result += Step12Swing(index, pivot.low, false, "CHART_SWING")
        }
        return result.sortedWith(compareBy<Step12Swing> { it.index }.thenBy { if (it.high) 1 else 0 })
    }

    private fun confirmedSwings(candles: List<Candle>): List<Step12Swing> =
        toAlternatingSwings(confirmedRawSwings(candles))

    /** All confirmed wick pivots, including internal/lower highs and higher lows.
     *  Do not collapse same-side pivots here: S/R must follow the newest confirmed
     *  high/low even when it is less extreme than the previous one.
     */
    private fun confirmedRawSwings(candles: List<Candle>): List<Step12Swing> {
        // User's alternating interaction rule:
        // - Closed candles only; candle size never affects eligibility.
        // - A green group followed by red interaction confirms Resistance.
        // - A red group followed by green interaction confirms Support.
        // - The first valid pair may be either type; after that, types alternate.
        // - The same individual interaction candle must satisfy BOTH the sweep
        //   and close-back/close-through conditions (do not combine conditions
        //   from two different candles in one group).
        val closed = candles.mapIndexedNotNull { index, candle ->
            if (candle.isClosed) index to candle else null
        }
        if (closed.size < 2) return emptyList()

        data class CandleGroup(
            val green: Boolean,
            val members: List<Pair<Int, Candle>>
        ) {
            val highestHigh: Pair<Int, Candle>
                get() = members.maxBy { it.second.high }
            val lowestLow: Pair<Int, Candle>
                get() = members.minBy { it.second.low }
        }

        fun colour(candle: Candle): Boolean? = when {
            candle.close > candle.open -> true
            candle.close < candle.open -> false
            else -> null
        }

        val groups = mutableListOf<CandleGroup>()
        closed.forEach { item ->
            val green = colour(item.second) ?: return@forEach
            val previous = groups.lastOrNull()
            if (previous != null && previous.green == green) {
                groups[groups.lastIndex] = previous.copy(members = previous.members + item)
            } else {
                groups += CandleGroup(green, listOf(item))
            }
        }
        if (groups.size < 2) return emptyList()

        val result = mutableListOf<Step12Swing>()
        var nextMustBeHigh: Boolean? = null
        var groupIndex = 0

        while (groupIndex < groups.lastIndex) {
            val pivot = groups[groupIndex]
            val interaction = groups[groupIndex + 1]

            // Before the first valid pivot, accept either R or S. Once one
            // confirms, enforce strict Resistance/Support alternation.
            val isResistanceSetup = pivot.green && !interaction.green
            val isSupportSetup = !pivot.green && interaction.green
            if (!isResistanceSetup && !isSupportSetup) {
                groupIndex++
                continue
            }
            val isHigh = isResistanceSetup
            if (nextMustBeHigh != null && isHigh != nextMustBeHigh) {
                groupIndex++
                continue
            }

            val pivotHigh = pivot.highestHigh.second.high
            val pivotLow = pivot.lowestLow.second.low

            if (isResistanceSetup) {
                val confirmingCandle = interaction.members.firstOrNull { (_, candle) ->
                    candle.low < pivotLow && candle.close <= pivotHigh
                }
                if (confirmingCandle != null) {
                    val chosen = if (interaction.highestHigh.second.high > pivotHigh) {
                        interaction.highestHigh
                    } else {
                        pivot.highestHigh
                    }
                    result += Step12Swing(chosen.first, chosen.second.high, true, "SEQUENTIAL")
                    nextMustBeHigh = false
                }
            } else {
                val confirmingCandle = interaction.members.firstOrNull { (_, candle) ->
                    candle.high > pivotHigh && candle.close >= pivotLow
                }
                if (confirmingCandle != null) {
                    val chosen = if (interaction.lowestLow.second.low < pivotLow) {
                        interaction.lowestLow
                    } else {
                        pivot.lowestLow
                    }
                    result += Step12Swing(chosen.first, chosen.second.low, false, "SEQUENTIAL")
                    nextMustBeHigh = true
                }
            }

            // Advance one group, not two: the interaction group can itself be
            // the next pivot group, preserving continuous alternating sequences.
            groupIndex++
        }

        return result.distinctBy { "${it.index}:${it.high}" }.sortedBy { it.index }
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
            return waiting("Waiting for a confirmed trend on the selected timeframe and fully closed candles")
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
        if (match.start < trend.trendStartIndex) {
            return waiting("The latest reversal pattern formed before the current trend origin; waiting for a fresh pattern")
        }
        val activeTrendCandles = closed
            .filter { it.first >= trend.trendStartIndex && it.first < match.start }
            .map { it.second }
        val trendCandles = activeTrendCandles.filter { it.volume > 0.0 }
        if (trendCandles.size < 2) {
            return waiting("Not enough active-trend candles for a volume baseline")
        }
        val baseline = trendCandles.map { it.volume }.average()
        val patternCandles = closed
            .filter { it.first in (match.start - 1)..match.end }
            .map { it.second }
        // The latest fully closed pattern candle must exceed the immediately
        // preceding fully closed candle in volume.
        val patternVolume = current.volume
        val previousClosedVolume = previous.volume
        val volumeAboveTrendAverage = baseline.isFinite() && baseline > 0.0 &&
            patternVolume > baseline
        val volumeAbovePrevious = previousClosedVolume != null &&
            previousClosedVolume > 0.0 && patternVolume > previousClosedVolume
        val volumeConfirmed = volumeAboveTrendAverage && volumeAbovePrevious

        // Evaluate only candles matching the active trend colour:
        // UPTREND -> green candles; DOWNTREND -> red candles.
        val pressureCandles = activeTrendCandles.filter { candle ->
            when (trend.trend) {
                "UPTREND" -> candle.close > candle.open
                "DOWNTREND" -> candle.close < candle.open
                else -> false
            }
        }
        val activeTrendPressure = pressureFor(pressureCandles)
        val priorBuyingPressure = activeTrendPressure.first
        val priorSellingPressure = activeTrendPressure.second

        // ATR contraction: latest 14-period ATR must be below the average
        // of the preceding 14 ATR readings. It is a setup filter, not direction.
        val trueRanges = activeTrendCandles.zipWithNext().map { (previous, candle) ->
            max(candle.high - candle.low,
                max(abs(candle.high - previous.close), abs(candle.low - previous.close)))
        }
        val atrReadings = if (trueRanges.size >= 27) {
            (14 until trueRanges.size).map { end ->
                trueRanges.subList(end - 13, end + 1).average()
            }
        } else emptyList()
        val currentAtr = atrReadings.lastOrNull()
        val priorAtrAverage = atrReadings.dropLast(1).takeLast(14)
            .takeIf { it.size == 14 }?.average()
        val atrContractionConfirmed = currentAtr != null && priorAtrAverage != null &&
            priorAtrAverage > 0.0 && currentAtr < priorAtrAverage

        val patternCandlesForExtreme = closed.filter { it.first in match.start..match.end }.map { it.second }
        val priorTrendCandles = closed.filter {
            it.first >= trend.trendStartIndex && it.first < match.start
        }.map { it.second }
        val atRequiredExtreme = when {
            trend.trend == "UPTREND" && match.direction == "BEARISH" &&
                priorTrendCandles.isNotEmpty() && patternCandlesForExtreme.isNotEmpty() ->
                patternCandlesForExtreme.maxOf { it.high } >= priorTrendCandles.maxOf { it.high }
            trend.trend == "DOWNTREND" && match.direction == "BULLISH" &&
                priorTrendCandles.isNotEmpty() && patternCandlesForExtreme.isNotEmpty() ->
                patternCandlesForExtreme.minOf { it.low } <= priorTrendCandles.minOf { it.low }
            else -> false
        }
        if (!atRequiredExtreme) {
            return waiting("Reversal pattern is not at the active trend's confirmed extreme")
        }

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
            // relevant pressure is WEAK or MEDIUM (<80%). STRONG (>=80%)
            // pressure is not a reversal entry: keep the engine in WAIT mode.
            // BUY after DOWNTREND checks that trend's SELLING pressure.
            // SELL after UPTREND checks that trend's BUYING pressure.
            val priorTrendPressureEligible = when {
                bullishBreakout && trend.trend == "DOWNTREND" ->
                    priorSellingPressure < 60.0
                bearishBreakdown && trend.trend == "UPTREND" ->
                    priorBuyingPressure < 60.0
                else -> false
            } && atrContractionConfirmed
            val priorPressure = if (bullishBreakout) priorSellingPressure else priorBuyingPressure
            val pressureClass = classifyPressure(priorPressure)
            val setupRisk = when (pressureClass) {
                PressureStrength.WEAK -> "WEAK pressure (0–59%)"
                PressureStrength.MEDIUM -> "MEDIUM pressure (60–79%); use caution"
                PressureStrength.STRONG -> "STRONG pressure (80–100%); WAIT"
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

        // Reversal direction must oppose the confirmed trend. Pressure is
        // calculated only from the active trend origin to the pattern.
        val pressureConfirmed = when {
            trend.trend == "UPTREND" && match.direction == "BEARISH" -> priorBuyingPressure < 60.0
            trend.trend == "DOWNTREND" && match.direction == "BULLISH" -> priorSellingPressure < 60.0
            else -> false
        } && atrContractionConfirmed
        val signal = when {
            !pressureConfirmed || !volumeConfirmed -> "WAIT"
            match.direction == "BEARISH" -> "SELL SETUP"
            match.direction == "BULLISH" -> "BUY SETUP"
            else -> "WAIT"
        }
        val relevantPriorPressure = if (match.direction == "BEARISH") priorBuyingPressure else priorSellingPressure
        val pressureClass = classifyPressure(relevantPriorPressure)
        val setupRisk = when (pressureClass) {
            PressureStrength.WEAK -> "WEAK pressure (0–59%)"
            PressureStrength.MEDIUM -> "MEDIUM pressure (60–79%); use caution"
            PressureStrength.STRONG -> "STRONG pressure (80–100%); WAIT"
        }
        val reason = when {
            !pressureConfirmed ->
                "Reversal WAIT: direction does not oppose the prior trend or its relevant prior-trend pressure is STRONG (>=80%)"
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
            downShift && newResistanceShifted && baselineSupport != null -> latest.close < baselineSupport
            !downShift && newSupportShifted && baselineResistance != null -> latest.close > baselineResistance
            else -> false
        }
        val bothStructuralShifts = newSupportShifted && newResistanceShifted
        val structureConfirmedNow = bothStructuralShifts || oppositeOldLevelBroken
        val structureTime = if (structureConfirmedNow && state.structureConfirmedTime == null) latest.time else state.structureConfirmedTime

        // Save the actual pattern candle's extreme, not the later S/R-shift candle.
        val expectedPatternDirection = if (downShift) "BEARISH" else "BULLISH"
        // The reversal pattern must occur after the locked trend origin.
        val firstShiftCutoff = state.firstShiftTime ?: if (firstShiftNow) latest.time else null
        val selectedPattern = firstShiftCutoff?.let { cutoff ->
            val originTime = state.originalTrendOriginTime
            detectMostRecentPattern(closed.filter { candle ->
                (originTime == null || candle.time >= originTime) && candle.time <= cutoff
            })?.takeIf { it.direction == expectedPatternDirection }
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

        // Structure-shift reversals obey the same pressure lock as ordinary
        // reversals. Measure only the original trend, ending at structure confirmation.
        val originTimeForPressure = state.originalTrendOriginTime
        val structureTimeForPressure = state.structureConfirmedTime
        val priorTrendCandles = closed.filter { candle ->
            originTimeForPressure != null && structureTimeForPressure != null &&
                candle.time >= originTimeForPressure && candle.time <= structureTimeForPressure
        }
        val priorPressure = calculateTrendPressure(priorTrendCandles, state.originalTrend)
        // A structural reversal needs counter-direction pressure in the original
        // trend's candles: UPTREND -> selling pressure; DOWNTREND -> buying pressure.
        // MEDIUM (60–79%) or STRONG (80–100%) qualifies; WEAK (0–59%) must wait.
        val reversalSidePressure = if (downShift) priorPressure.second else priorPressure.first
        if (reversalSidePressure < 60.0) {
            return result(state, "STRUCTURE_SHIFT_CONFIRMED", "WAIT", false,
                "Structural shift detected, but counter-direction pressure is WEAK (<60%); waiting for MEDIUM or STRONG confirmation")
        }

        // Volume confirmation must occur after the structural confirmation and
        // exceed the immediately preceding fully closed candle's volume.
        val previousClosed = closed.dropLast(1).lastOrNull()
        val highVolume = state.structureConfirmedTime != null &&
            latest.time > state.structureConfirmedTime!! &&
            previousClosed != null && previousClosed.volume > 0.0 &&
            latest.volume > previousClosed.volume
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

    private fun calculateTrendPressure(candles: List<Candle>, trend: String): Pair<Double, Double> {
        var buying = 0.0
        var selling = 0.0
        var count = 0
        candles.filter { candle ->
            candle.isClosed && when (trend) {
                "UPTREND" -> candle.close > candle.open
                "DOWNTREND" -> candle.close < candle.open
                else -> false
            }
        }.forEach { candle ->
            val range = (candle.high - candle.low).coerceAtLeast(0.0)
            if (range <= 0.0) return@forEach
            val body = abs(candle.close - candle.open)
            val upperWick = (candle.high - max(candle.open, candle.close)).coerceAtLeast(0.0)
            val lowerWick = (min(candle.open, candle.close) - candle.low).coerceAtLeast(0.0)
            val green = candle.close >= candle.open
            buying += ((if (green) body + lowerWick else lowerWick) / range) * 100.0
            selling += ((if (green) upperWick else body + upperWick) / range) * 100.0
            count++
        }
        return if (count == 0) 0.0 to 0.0 else buying / count to selling / count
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
    if (showCoinSwitch) CoinSwitchScreen(onBack = { showCoinSwitch = false })
    else TradingDashboard(onOpenCoinSwitch = { showCoinSwitch = true })
}

@Composable
private fun TradingDashboard(
    onOpenCoinSwitch: () -> Unit
) {
    val feed = remember { PublicMarketFeed() }
    val alertContext = LocalContext.current

    var symbol by remember { mutableStateOf("BTCUSDT") }
    var tf by remember { mutableStateOf("1m") }
    var price by remember { mutableStateOf<Double?>(null) }
    var status by remember { mutableStateOf("Connecting…") }
    var candles by remember { mutableStateOf<List<Candle>>(emptyList()) }
    // Supported timeframes: 1m, 5m, 15m and 1h. Each timeframe
    // retains its own candle history and independent analysis/position state.
    val candleCache = remember { mutableStateMapOf<String, List<Candle>>() }
    // Rule 3 intrabar observations are stored separately from Rule 1 / Rule 2.
    val rule3PathTracker = remember { Rule3LivePricePathTracker() }
    val rule3ConfirmedStore = remember { Rule3ConfirmedSwingStore() }
    // Independent stateful position lifecycle for every symbol/timeframe.
    val positionStates = remember { mutableStateMapOf<String, PositionEngineState>() }
    // A separate confirmed Support/Resistance selection is retained per timeframe.
    val manualPivotSelections = remember { mutableStateMapOf<String, ManualPivotSelection>() }
    val activePivotKey = "$symbol|$tf"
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
            // Repeat the existing beep 18 times with a strong vibration pulse.
            // This alert is for the foreground app only; background delivery is separate.
            runCatching {
                val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 100)
                val vibrator = alertContext.getSystemService(android.content.Context.VIBRATOR_SERVICE) as? Vibrator
                try {
                    repeat(18) {
                        tone.startTone(ToneGenerator.TONE_PROP_BEEP, 220)
                        vibrator?.vibrate(VibrationEffect.createOneShot(320, VibrationEffect.DEFAULT_AMPLITUDE))
                        delay(480)
                    }
                } finally {
                    tone.stopTone()
                    tone.release()
                    vibrator?.cancel()
                }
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
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(RoundedCornerShape(15.dp))
                                .background(
                                    Brush.linearGradient(
                                        listOf(Color(0xFF55D6BE), Color(0xFF3B82F6))
                                    )
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                "MP",
                                color = Color(0xFF081321),
                                fontSize = 19.sp,
                                fontWeight = FontWeight.ExtraBold,
                                letterSpacing = (-1).sp
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Text(
                                "MARKETPULSE",
                                color = dark.primary,
                                fontSize = 27.sp,
                                fontWeight = FontWeight.ExtraBold,
                                letterSpacing = 0.4.sp,
                                maxLines = 1
                            )
                            Text(
                                "AI",
                                color = Color(0xFF55D6BE),
                                fontSize = 27.sp,
                                fontWeight = FontWeight.ExtraBold,
                                maxLines = 1
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    // Seamless ticker: duplicate segments have identical measured width and styling.
                    val tickerText =
                        "DISCLAIMER: Ye educational tool hai, investment advice nahi. Trading risky hai; profit guaranteed nahi.     •     " +
                        "STEP 1 - TREND: Selected timeframe ka trend identify karo. Trend ke against jaldbazi mein trade mat lo.     •     " +
                        "STEP 2 - PRESSURE: Green aur red candles ka buying-selling pressure separately check karo.     •     " +
                        "STEP 3 - SUPPORT / RESISTANCE: Important price levels dekho. Confirmed level ko hi consider karo.     •     " +
                        "STEP 4 - TRADE SETUP: Trend, pressure aur levels ko combine karke entry, stop-loss aur target assess karo.     •     "
                    var tickerSegmentWidthPx by remember { mutableIntStateOf(0) }
                    val tickerOffset = remember { androidx.compose.animation.core.Animatable(0f) }
                    LaunchedEffect(tickerSegmentWidthPx) {
                        if (tickerSegmentWidthPx > 0) {
                            tickerOffset.snapTo(-tickerSegmentWidthPx.toFloat())
                            while (true) {
                                tickerOffset.animateTo(
                                    targetValue = 0f,
                                    animationSpec = tween(
                                        durationMillis = (tickerSegmentWidthPx * 9).coerceAtLeast(7000),
                                        easing = LinearEasing
                                    )
                                )
                                tickerOffset.snapTo(-tickerSegmentWidthPx.toFloat())
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0xFF142B3A)),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        Row(
                            modifier = Modifier.offset {
                                androidx.compose.ui.unit.IntOffset(tickerOffset.value.roundToInt(), 0)
                            },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            repeat(2) {
                                Text(
                                    tickerText,
                                    modifier = Modifier
                                        .padding(horizontal = 14.dp, vertical = 0.dp)
                                        .then(
                                            if (it == 0) Modifier.onSizeChanged {
                                                tickerSegmentWidthPx = it.width
                                            } else Modifier
                                        ),
                                    color = Color(0xFF55D6BE),
                                    fontWeight = FontWeight.SemiBold,
                                    style = MaterialTheme.typography.labelLarge,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = onOpenCoinSwitch,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF087F68),
                            contentColor = Color.White
                        ),
                        contentPadding = PaddingValues(vertical = 16.dp)
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("OPEN COINSWITCH ACCOUNT", fontWeight = FontWeight.Bold)
                            Text("FIU-IND registered platform • Learn more", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    // Affiliate disclosure remains visible in its original small font,
                    // scrolling continuously on one line from left to right.
                    val affiliateDisclosure =
                        "Affiliate disclosure: If you register through this link, AGLAYUG TECH may receive a referral benefit."
                    var affiliateTextWidthPx by remember { mutableIntStateOf(0) }
                    var affiliateBoxWidthPx by remember { mutableIntStateOf(0) }
                    val affiliateOffset = remember { androidx.compose.animation.core.Animatable(0f) }
                    LaunchedEffect(affiliateTextWidthPx, affiliateBoxWidthPx) {
                        if (affiliateTextWidthPx > 0 && affiliateBoxWidthPx > 0) {
                            val travel = affiliateTextWidthPx + affiliateBoxWidthPx
                            affiliateOffset.snapTo(-affiliateTextWidthPx.toFloat())
                            while (true) {
                                affiliateOffset.animateTo(
                                    targetValue = affiliateBoxWidthPx.toFloat(),
                                    animationSpec = tween(
                                        durationMillis = (travel * 22).coerceAtLeast(9000),
                                        easing = LinearEasing
                                    )
                                )
                                affiliateOffset.snapTo(-affiliateTextWidthPx.toFloat())
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(24.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .onSizeChanged { affiliateBoxWidthPx = it.width }
                    ) {
                        Text(
                            affiliateDisclosure,
                            modifier = Modifier
                                .offset {
                                    androidx.compose.ui.unit.IntOffset(
                                        affiliateOffset.value.roundToInt(), 0
                                    )
                                }
                                .onSizeChanged { affiliateTextWidthPx = it.width },
                            color = Color(0xFF9AAAC2),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                item {
                    Text("CRYPTO MARKET", style = MaterialTheme.typography.titleMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("BTCUSDT", "ETHUSDT", "SOLUSDT", "BNBUSDT").forEach { selectedSymbol ->
                            val coinColors = when (selectedSymbol) {
                                "BTCUSDT" -> Triple(Color(0xFFF7931A), Color(0xFF4A2D12), Color.White)
                                "ETHUSDT" -> Triple(Color(0xFF627EEA), Color(0xFF202D58), Color.White)
                                "SOLUSDT" -> Triple(Color(0xFF9945FF), Color(0xFF35204F), Color.White)
                                else -> Triple(Color(0xFFF0B90B), Color(0xFF493B12), Color.White)
                            }
                            FilterChip(
                                selected = symbol == selectedSymbol,
                                onClick = {
                                    activeFeedKey = "$selectedSymbol|$tf"
                                    symbol = selectedSymbol
                                    price = null
                                },
                                label = { Text(selectedSymbol.removeSuffix("USDT"), fontWeight = FontWeight.Bold) },
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = coinColors.second,
                                    selectedContainerColor = coinColors.first,
                                    labelColor = coinColors.third,
                                    selectedLabelColor = Color(0xFF101828)
                                )
                            )
                        }
                    }

                    Text(
                        "Live Price: " +
                            (price?.let {
                                String.format(Locale.US, "%,.2f USDT", it)
                            } ?: "—")
                    )
                    error?.let {
                        Text("History error: $it", color = Color(0xFFFF7185))
                    }
                }

                item {
                    Text("Timeframe")
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf("1m", "5m", "15m", "1h").forEach { value ->
                            val tfColors = when (value) {
                                "1m" -> Triple(Color(0xFF087F68), Color(0xFF123D38), Color.White)
                                "5m" -> Triple(Color(0xFF2563EB), Color(0xFF172F58), Color.White)
                                "15m" -> Triple(Color(0xFF9333EA), Color(0xFF38204F), Color.White)
                                else -> Triple(Color(0xFFD97706), Color(0xFF4A3017), Color.White)
                            }
                            FilterChip(
                                selected = tf == value,
                                onClick = {
                                    activeFeedKey = "$symbol|$value"
                                    tf = value
                                },
                                label = { Text(value, fontWeight = FontWeight.Bold) },
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = tfColors.second,
                                    selectedContainerColor = tfColors.first,
                                    labelColor = tfColors.third,
                                    selectedLabelColor = Color.White
                                )
                            )
                        }
                    }
                }

                item {
                    Text(
                        "LIVE STRUCTURE LINE CHART • $tf",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color(0xFF55D6BE)
                    )
                    PriceMovementChart(data = candles)
                }

                item {
                    Text(
                        "SUPPORT–RESISTANCE STRUCTURE • $tf",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color(0xFF7AA7FF)
                    )
                    StructureLineChart(
                        timeframe = tf,
                        data = candles,
                        livePrice = price,
                        analysis = effectiveReport,
                        rule3Swings = rule3Swings,
                        selectedPivot = manualPivotSelections[activePivotKey],
                        onPivotSelected = { selection ->
                            if (selection == null) manualPivotSelections.remove(activePivotKey)
                            else manualPivotSelections[activePivotKey] = selection
                        }
                    )
                }

                item {
                    Text(
                        "Live Candlestick Chart • $tf",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color(0xFF55D6BE)
                    )
                    CandlestickChart(
                        data = candles,
                        livePrice = price,
                        analysis = effectiveReport,
                        timeframe = tf
                    )
                }

                item {
                    TrendPressurePanel(
                        report = effectiveReport,
                        timeframe = tf,
                        candles = candles,
                        positionState = positionStates[positionKey] ?: PositionEngineState(),
                        selectedPivot = manualPivotSelections[activePivotKey]
                    )
                }

                item {
                    HorizontalDivider(color = Color(0xFF334155), thickness = 1.dp)
                    Text("MULTI-FACTOR AI ANALYSIS • $tf", style = MaterialTheme.typography.titleLarge, color = Color(0xFF55D6BE))
                    MultiFactorAnalysisPage(
                        initialSymbol = symbol,
                        initialTimeframe = tf,
                        selectedPivot = manualPivotSelections[activePivotKey]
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
private fun MultiFactorAnalysisPage(
    initialSymbol: String,
    initialTimeframe: String,
    selectedPivot: ManualPivotSelection?
) {
    // This page is intentionally isolated from the locked trend/S-R engines.
    // It reads the same public market feed but does not place or execute orders.
    val feed = remember { PublicMarketFeed() }
    var symbol by remember { mutableStateOf(initialSymbol) }
    var timeframe by remember { mutableStateOf(initialTimeframe) }
    var price by remember { mutableStateOf<Double?>(null) }
    var candles by remember { mutableStateOf<List<Candle>>(emptyList()) }
    val pageCandleCache = remember { mutableStateMapOf<String, List<Candle>>() }
    var feedStatus by remember { mutableStateOf("Connecting…") }
    var higherTimeframeReport by remember { mutableStateOf<Step12Analysis?>(null) }
    var higherTimeframeName by remember { mutableStateOf<String?>(null) }

    DisposableEffect(symbol, timeframe) {
        val feedKey = "$symbol|$timeframe"
        feed.connect(
            symbol = symbol,
            timeframe = timeframe,
            onPrice = { price = it },
            onCandle = { incoming ->
                val updated = mergeCandleLists(pageCandleCache[feedKey].orEmpty(), listOf(incoming))
                pageCandleCache[feedKey] = updated
                candles = updated
            },
            onStatus = { feedStatus = it },
            onLiveCandlePrice = { _, _, _, _, _ -> }
        )
        onDispose { feed.close() }
    }
    LaunchedEffect(symbol, timeframe) {
        val feedKey = "$symbol|$timeframe"
        candles = pageCandleCache[feedKey].orEmpty()
        higherTimeframeReport = null
        higherTimeframeName = when (timeframe) {
            "1m" -> "5m"
            "5m" -> "15m"
            "15m" -> "1h"
            else -> null
        }
        runCatching { feed.candles(symbol, timeframe) }
            .onSuccess { history ->
                val merged = mergeCandleLists(history, pageCandleCache[feedKey].orEmpty())
                pageCandleCache[feedKey] = merged
                candles = merged
            }
            .onFailure { feedStatus = "History unavailable: ${it.message ?: "error"}" }
        val higherTf = higherTimeframeName
        if (higherTf != null) {
            runCatching { feed.candles(symbol, higherTf) }
                .onSuccess { history ->
                    val higherClosed = history.filter { it.isClosed }
                    if (higherClosed.size >= 10) {
                        higherTimeframeReport = MarketPulseStep12Engine.analyze(higherClosed)
                    }
                }
        }
    }

    val allClosed = candles.filter { it.isClosed }
    // Multi-factor analysis is scoped to the exact Support/Resistance pivot
    // selected on the dashboard. Without a pivot, do not silently analyze
    // the whole chart as if it were the selected trade.
    val pivotStartIndex = selectedPivot?.index?.coerceIn(0, allClosed.size)
    val closed = if (pivotStartIndex != null) allClosed.drop(pivotStartIndex) else emptyList()
    val report = remember(closed) { MarketPulseStep12Engine.analyze(closed) }
    fun pivotPressure(group: List<Candle>): Pair<Double, Double> {
        var buy = 0.0
        var sell = 0.0
        var count = 0
        group.forEach { candle ->
            val range = (candle.high - candle.low).coerceAtLeast(0.0)
            if (range <= 0.0 || candle.close == candle.open) return@forEach
            val body = abs(candle.close - candle.open)
            val upperWick = (candle.high - max(candle.open, candle.close)).coerceAtLeast(0.0)
            val lowerWick = (min(candle.open, candle.close) - candle.low).coerceAtLeast(0.0)
            val green = candle.close > candle.open
            buy += (if (green) body + lowerWick else lowerWick) / range * 100.0
            sell += (if (green) upperWick else body + upperWick) / range * 100.0
            count++
        }
        return if (count == 0) 0.0 to 0.0 else buy / count to sell / count
    }
    val pivotOverallPressure = remember(closed) { pivotPressure(closed) }
    val recent = closed.takeLast(20)
    val prior = closed.dropLast(1).takeLast(19)
    val avgVolume = prior.map { it.volume }.average().takeIf { it.isFinite() && it > 0.0 }
    val latest = closed.lastOrNull()
    val volumeRatio = if (latest != null && avgVolume != null) latest.volume / avgVolume else null
    val momentum = if (closed.size >= 6) {
        val first = closed[closed.lastIndex - 5].close
        val last = closed.last().close
        if (first > 0.0) ((last - first) / first) * 100.0 else null
    } else null

    // Eight-factor directional model. Locked trend/S-R engines are read-only here.
    val selectedDirection = when {
        selectedPivot == null -> "WAIT • SELECT PIVOT"
        selectedPivot.isHigh -> "DOWNTREND"
        else -> "UPTREND"
    }
    val trendScore = when (selectedDirection) {
        "UPTREND" -> 1.0
        "DOWNTREND" -> -1.0
        else -> 0.0
    }
    val pressureScore = ((pivotOverallPressure.first - pivotOverallPressure.second) / 100.0)
        .coerceIn(-1.0, 1.0)
    val momentumScore = ((momentum ?: 0.0) / 1.0).coerceIn(-1.0, 1.0)
    val volumeDirection = when {
        volumeRatio == null || volumeRatio < 1.15 || latest == null -> 0.0
        latest.close > latest.open -> 1.0
        latest.close < latest.open -> -1.0
        else -> 0.0
    }
    val support = selectedPivot?.takeIf { !it.isHigh }?.price
    val resistance = selectedPivot?.takeIf { it.isHigh }?.price
    val structureScore = when {
        selectedDirection == "UPTREND" && support != null && latest != null && latest.close > support -> 1.0
        selectedDirection == "DOWNTREND" && resistance != null && latest != null && latest.close < resistance -> -1.0
        else -> 0.0
    }
    val higherTrendScore = when (higherTimeframeReport?.trend) {
        "UPTREND" -> 1.0
        "DOWNTREND" -> -1.0
        else -> 0.0
    }
    val alignmentScore = when {
        higherTimeframeReport == null -> 0.0
        trendScore != 0.0 && higherTrendScore == trendScore -> trendScore
        trendScore != 0.0 && higherTrendScore == -trendScore -> -trendScore
        else -> 0.0
    }
    val sweepWindow = closed.dropLast(1).takeLast(10)
    val priorHigh = sweepWindow.maxOfOrNull { it.high }
    val priorLow = sweepWindow.minOfOrNull { it.low }
    val liquiditySweep = when {
        latest != null && priorLow != null && latest.low < priorLow && latest.close > priorLow -> 1.0
        latest != null && priorHigh != null && latest.high > priorHigh && latest.close < priorHigh -> -1.0
        else -> 0.0
    }
    val atrValues = closed.zipWithNext().takeLast(14).map { (previous, current) ->
        max(current.high - current.low, max(abs(current.high - previous.close), abs(current.low - previous.close)))
    }
    val atr = atrValues.average().takeIf { it.isFinite() && it > 0.0 }
    val atrPercent = if (atr != null && latest != null && latest.close > 0.0) atr / latest.close * 100.0 else null
    // ATR measures tradability/volatility, not BUY or SELL direction.
    val volatilityScore = if (atrPercent != null && atrPercent >= 0.05) 0.0 else 0.0

    val weightedNet = trendScore * 0.20 +
        pressureScore * 0.25 +
        momentumScore * 0.15 +
        volumeDirection * 0.10 +
        structureScore * 0.15 +
        alignmentScore * 0.05 +
        liquiditySweep * 0.05 +
        volatilityScore * 0.05
    val availableCount = listOf(
        closed.size >= 10, closed.size >= 10, momentum != null, volumeRatio != null,
        support != null || resistance != null,
        higherTimeframeName == null || higherTimeframeReport != null,
        sweepWindow.size >= 10, atrPercent != null
    ).count { it }
    // The displayed score is normalized to the weights of factors with real data.
    val availableWeight = (if (closed.size >= 10) 0.20 else 0.0) +
        (if (closed.size >= 10) 0.25 else 0.0) +
        (if (momentum != null) 0.15 else 0.0) +
        (if (volumeRatio != null) 0.10 else 0.0) +
        (if (support != null || resistance != null) 0.15 else 0.0) +
        (if (higherTimeframeReport != null) 0.05 else 0.0) +
        (if (sweepWindow.size >= 10) 0.05 else 0.0) +
        (if (atrPercent != null) 0.05 else 0.0)
    val normalizedNet = if (availableWeight > 0.0) (weightedNet / availableWeight).coerceIn(-1.0, 1.0) else 0.0
    val buyScore = ((50.0 + normalizedNet * 50.0).roundToInt()).coerceIn(0, 100)
    val sellScore = 100 - buyScore
    val directionalEdge = kotlin.math.abs(buyScore - sellScore)
    // Signal strength alone never authorizes an entry. Require directional
    // agreement from trend, pressure, momentum, volume and confirmed structure.
    val rawSignal = when {
        closed.size < 20 || availableCount < 6 -> "WAIT"
        directionalEdge < 30 -> "WAIT"
        buyScore >= 65 -> "BUY"
        sellScore >= 65 -> "SELL"
        else -> "WAIT"
    }
    val higherTimeframeRequired = higherTimeframeName != null
    val higherTimeframeConflict = higherTimeframeReport != null &&
        ((rawSignal == "BUY" && higherTrendScore < 0.0) ||
            (rawSignal == "SELL" && higherTrendScore > 0.0))
    val higherTimeframeUnconfirmed = higherTimeframeRequired && higherTimeframeReport == null
    val entryPrice = latest?.close

    // Reversal confirmation is delegated to the existing, separate trade-setup
    // engine. It requires a closed multi-candle reversal pattern, a confirmed
    // S/R breakout or breakdown, eligible prior-trend pressure, and above-baseline
    // pattern volume. The locked Trend and S/R engines remain read-only here.
    val reversalSetup = MarketPulseTradeSetupEngine.evaluate(closed, report)
    val reversalBuyConfirmed = reversalSetup.signal == "BUY SETUP"
    val reversalSellConfirmed = reversalSetup.signal == "SELL SETUP"

    // Continuation trades use the current trend's matching pressure.
    val continuationChecksPass = when (rawSignal) {
        "BUY" -> trendScore > 0.0 && pressureScore >= 0.10 &&
            momentumScore > 0.0 && volumeDirection > 0.0 && structureScore > 0.0
        "SELL" -> trendScore < 0.0 && pressureScore <= -0.10 &&
            momentumScore < 0.0 && volumeDirection < 0.0 && structureScore < 0.0
        else -> false
    }

    // Reversal trades may oppose the still-active prior trend only when the
    // dedicated engine confirms the opposite closed-candle S/R break. The
    // existing reversal engine independently blocks strong prior pressure.
    // Momentum and relative volume must confirm the reversal direction too.
    val reversalChecksPass = when (rawSignal) {
        "BUY" -> reversalBuyConfirmed && trendScore < 0.0 &&
            momentumScore > 0.0 && volumeDirection > 0.0 &&
            resistance != null && entryPrice != null && entryPrice > resistance
        "SELL" -> reversalSellConfirmed && trendScore > 0.0 &&
            momentumScore < 0.0 && volumeDirection < 0.0 &&
            support != null && entryPrice != null && entryPrice < support
        else -> false
    }
    val directionChecksPass = continuationChecksPass || reversalChecksPass

    // For a breakout reversal, the broken confirmed S/R level becomes the
    // protective stop; continuation entries keep using the trend-side level.
    val stopLoss = when {
        rawSignal == "BUY" && reversalBuyConfirmed ->
            resistance?.takeIf { entryPrice != null && it < entryPrice }
        rawSignal == "SELL" && reversalSellConfirmed ->
            support?.takeIf { entryPrice != null && it > entryPrice }
        rawSignal == "BUY" ->
            support?.takeIf { entryPrice != null && it < entryPrice }
        rawSignal == "SELL" ->
            resistance?.takeIf { entryPrice != null && it > entryPrice }
        else -> null
    }
    val finalSignal = when {
        rawSignal == "WAIT" -> "WAIT"
        higherTimeframeConflict || higherTimeframeUnconfirmed -> "WAIT"
        !directionChecksPass -> "WAIT"
        stopLoss == null -> "WAIT"
        else -> rawSignal
    }
    val riskDistance = if (entryPrice != null && stopLoss != null) abs(entryPrice - stopLoss) else null
    val target1 = if (riskDistance != null && entryPrice != null) {
        if (finalSignal == "BUY") entryPrice + riskDistance else entryPrice - riskDistance
    } else null
    val target2 = if (riskDistance != null && entryPrice != null) {
        if (finalSignal == "BUY") entryPrice + riskDistance * 2 else entryPrice - riskDistance * 2
    } else null
    val target3 = if (riskDistance != null && entryPrice != null) {
        if (finalSignal == "BUY") entryPrice + riskDistance * 3 else entryPrice - riskDistance * 3
    } else null
    val signalColor = when (finalSignal) {
        "BUY" -> Color(0xFF20C997)
        "SELL" -> Color(0xFFFF6677)
        else -> Color(0xFFFFC16B)
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF142238))) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("SELECTED DASHBOARD TRADE", color = Color(0xFF55D6BE), style = MaterialTheme.typography.labelLarge)
                    Text(
                        if (selectedPivot == null) "No Support/Resistance pivot selected. Go back and tap a confirmed pivot on the chart."
                        else "${symbol.removeSuffix("USDT")} • $timeframe • ${if (selectedPivot.isHigh) "RESISTANCE / DOWNTREND" else "SUPPORT / UPTREND"} • ${String.format(Locale.US, "%.2f", selectedPivot.price)}",
                        color = Color.White
                    )
                    Text("All candle-based factors below use closed candles starting at the selected pivot candle.", color = Color(0xFF9AAAC2), style = MaterialTheme.typography.bodySmall)
                }
            }
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF17243A))) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("FINAL CONSOLIDATED SIGNAL", color = Color(0xFF9AAAC2))
                    Text(finalSignal, style = MaterialTheme.typography.headlineLarge, color = signalColor)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("BUY: $buyScore%", color = Color(0xFF20C997), style = MaterialTheme.typography.titleMedium)
                        Text("SELL: $sellScore%", color = Color(0xFFFF6677), style = MaterialTheme.typography.titleMedium)
                    }
                    Row(Modifier.fillMaxWidth().height(10.dp)) {
                        Box(Modifier.weight(buyScore.coerceAtLeast(1).toFloat()).fillMaxHeight().background(Color(0xFF20C997)))
                        Box(Modifier.weight(sellScore.coerceAtLeast(1).toFloat()).fillMaxHeight().background(Color(0xFFFF6677)))
                    }
                    Text("BUY + SELL = 100% • Directional strength score, not win probability.", style = MaterialTheme.typography.bodySmall)
                    Text("Raw: $rawSignal • Final: $finalSignal • Factors available: $availableCount/8", style = MaterialTheme.typography.bodySmall, color = signalColor)
                    if (finalSignal == "WAIT") {
                        Text("No entry: wait for strong score and full factor confirmation.", style = MaterialTheme.typography.bodySmall, color = Color(0xFFFFC16B))
                    }
                    Text("BUY / SELL execution is not automatic. WAIT means confirmation or data is insufficient.")
                    Text("Price: ${price?.let { String.format(Locale.US, "%,.2f USDT", it) } ?: "—"}  •  $feedStatus", style = MaterialTheme.typography.bodySmall)
                }
            }
            Text("AVAILABLE MARKET FACTORS", style = MaterialTheme.typography.titleMedium)
            FactorRow("Market trend", selectedDirection, if (trendScore > 0) "BUY bias • selected Support pivot" else if (trendScore < 0) "SELL bias • selected Resistance pivot" else "Select a confirmed chart pivot")
            FactorRow("Candle buying pressure", String.format(Locale.US, "%.1f%%", pivotOverallPressure.first), String.format(Locale.US, "Selling: %.1f%% • from selected pivot", pivotOverallPressure.second))
            FactorRow("Recent price momentum", momentum?.let { String.format(Locale.US, "%.3f%%", it) } ?: "DATA UNAVAILABLE", "Last 6 closed candles")
            FactorRow("Relative volume", volumeRatio?.let { String.format(Locale.US, "%.2fx average", it) } ?: "DATA UNAVAILABLE", "Latest closed candle vs prior 19")
            FactorRow("Support / Resistance structure", if (selectedPivot == null) "PIVOT NOT SELECTED" else if (selectedPivot.isHigh) "RESISTANCE HIGH" else "SUPPORT LOW", "Selected trade anchor: ${selectedPivot?.price?.let { String.format(Locale.US, "%.2f", it) } ?: "—"}")
            FactorRow("Multi-timeframe alignment", higherTimeframeReport?.trend ?: if (higherTimeframeName == null) "NOT REQUIRED" else "DATA UNAVAILABLE", higherTimeframeName?.let { "Higher timeframe: $it" } ?: "No higher timeframe filter")
            FactorRow("Liquidity sweep", when (liquiditySweep) { 1.0 -> "BUY-SIDE REVERSAL" ; -1.0 -> "SELL-SIDE REVERSAL"; else -> "NO CONFIRMED SWEEP" }, "Last closed candle vs previous 10-candle high/low")
            FactorRow("Volatility / ATR", atrPercent?.let { String.format(Locale.US, "%.3f%% ATR", it) } ?: "DATA UNAVAILABLE", "14-period average true range • tradeability filter")
            HorizontalDivider()
            Text("TRADE PLAN", style = MaterialTheme.typography.titleMedium, color = Color(0xFF55D6BE))
            val tradePlanConfirmed = finalSignal != "WAIT" && entryPrice != null && stopLoss != null &&
                target1 != null && target2 != null && target3 != null
            FactorRow("Entry", if (tradePlanConfirmed) entryPrice!!.let { String.format(Locale.US, "%.2f", it) } else "WAIT", "Only after final BUY / SELL confirmation and a valid stop")
            FactorRow("Stop Loss", if (tradePlanConfirmed) stopLoss!!.let { String.format(Locale.US, "%.2f", it) } else "—", if (tradePlanConfirmed) "Confirmed trade stop" else "Not active • appears after BUY / SELL confirmation")
            FactorRow("Targets", if (tradePlanConfirmed) listOf(target1!!, target2!!, target3!!).joinToString(" / ") { String.format(Locale.US, "%.2f", it) } else "—", if (tradePlanConfirmed) "T1 = 1R • T2 = 2R • T3 = 3R" else "Not active • appears after BUY / SELL confirmation")
            FactorRow("Entry mode", when {
                finalSignal == "WAIT" -> "WAIT"
                reversalChecksPass -> "REVERSAL ENTRY"
                continuationChecksPass -> "TREND CONTINUATION"
                else -> "WAIT"
            }, "Continuation follows trend pressure; reversal requires confirmed S/R break + eligible prior pressure")
            FactorRow("Reversal setup", reversalSetup.signal, reversalSetup.reason)
            FactorRow("Trade confirmation gate", when {
                rawSignal == "WAIT" -> "WEAK / INSUFFICIENT • WAIT"
                higherTimeframeConflict -> "HIGHER TIMEFRAME CONFLICT • WAIT"
                higherTimeframeUnconfirmed -> "HIGHER TIMEFRAME NOT CONFIRMED • WAIT"
                !directionChecksPass -> "FACTORS NOT ALIGNED / REVERSAL NOT CONFIRMED • WAIT"
                stopLoss == null -> "CONFIRMED STOP NOT AVAILABLE • WAIT"
                else -> "ALL CHECKS PASSED"
            }, "65%+ score + trend/pressure mode + momentum + relative volume + confirmed S/R + higher timeframe")
            FactorRow("Higher-timeframe filter", higherTimeframeReport?.trend ?: if (higherTimeframeRequired) "NOT CONFIRMED" else "NOT REQUIRED", "Opposite or unavailable higher timeframe blocks entry when a higher timeframe exists")
            Text(
                "Scoring note: Eight weighted factors are used: Trend 20%, Pressure 25%, Momentum 15%, Relative Volume 10%, S/R Structure 15%, Multi-Timeframe 5%, Liquidity Sweep 5%, ATR 5%. Scores are normalized over available data and are not win probabilities. ATR is a volatility filter, not a directional predictor. Reversal entries additionally require the existing closed-candle reversal setup, confirmed S/R breakout/breakdown, eligible prior-trend pressure, pattern volume confirmation, directional momentum/relative volume, higher-timeframe agreement, and a valid stop at the broken confirmed level. Missing external data is never invented. Existing trend/S-R engines are unchanged.",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF9AAAC2)
            )
    }
}

@Composable
private fun FactorRow(title: String, value: String, detail: String) {
    // Consistent MARKETPULSE navy/teal brand palette with subtle per-card variation.
    // The title-based selection stays stable during recomposition.
    val cardPalette = listOf(
        Color(0xFF142238),
        Color(0xFF17263A),
        Color(0xFF132B35),
        Color(0xFF1A253B),
        Color(0xFF162D3A),
        Color(0xFF19263A)
    )
    val paletteIndex = (title.hashCode().ushr(1) % cardPalette.size)
    val cardBackground = cardPalette[paletteIndex]
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = cardBackground),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = Color(0xFFE8EEF8))
            Text(value, style = MaterialTheme.typography.titleMedium, color = Color(0xFF55D6BE))
            Text(detail, style = MaterialTheme.typography.bodySmall, color = Color(0xFFAAB8CC))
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
                .background(Color(0xFF0B1220))
                .verticalScroll(rememberScrollState())
                .padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            TextButton(onClick = onBack) {
                Text("← MARKETPULSE AI पर वापस जाएँ", color = Color(0xFF55D6BE))
            }
            Text(
                "COINSWITCH",
                style = MaterialTheme.typography.headlineMedium,
                color = Color(0xFF55D6BE),
                fontWeight = FontWeight.Bold
            )
            Text(
                "भारत में Crypto शुरू करना चाहते हैं?",
                style = MaterialTheme.typography.titleLarge,
                color = Color.White,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                "CoinSwitch एक India-focused Crypto platform है। इसकी operator Bitcipher Labs LLP, FIU-IND में PMLA के तहत Reporting Entity के रूप में registered है। यहाँ KYC और लेन-देन की निगरानी से जुड़े नियम लागू होते हैं।",
                color = Color(0xFFD5DFEC)
            )
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF132D35)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("COINSWITCH के फायदे", color = Color(0xFF55D6BE), fontWeight = FontWeight.Bold)
                    Text("• भारतीय ग्राहकों के लिए Crypto platform और INR से जुड़ी सुविधाएँ।", color = Color(0xFFD5DFEC))
                    Text("• FIU-IND Reporting Entity registration और KYC/AML compliance framework।", color = Color(0xFFD5DFEC))
                    Text("• Crypto खरीदने-बेचने के लिए एक ही platform पर शुरुआत करने का विकल्प।", color = Color(0xFFD5DFEC))
                }
            }
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF18263A)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("CFD / FOREX BROKERS से अंतर", color = Color(0xFFFFC16B), fontWeight = FontWeight.Bold)
                    Text("Exness या XM जैसे platforms पर Forex/CFD products हो सकते हैं; CoinSwitch पर Crypto products मिलते हैं। दोनों एक जैसे नहीं हैं। भारत में Forex केवल RBI के नियमों के अनुसार authorised persons/ETPs या recognised exchanges के माध्यम से करें। किसी broker की स्थिति RBI की latest list में जाँचें।", color = Color(0xFFD5DFEC))
                    Text("अगर आपका उद्देश्य भारत में Crypto खरीदना-बेचना है, तो CoinSwitch एक विचार करने योग्य विकल्प है—Forex/CFD का विकल्प नहीं।", color = Color(0xFF55D6BE), fontWeight = FontWeight.SemiBold)
                }
            }
            Text(
                "जोखिम और नुकसान भी समझें: Crypto की कीमत बहुत तेजी से ऊपर-नीचे हो सकती है और आपका पूरा लगाया हुआ पैसा भी डूब सकता है। Trading fees और लागू tax भी देखें। FIU-IND registration का मतलब profit, zero risk या bank account कभी freeze न होने की guarantee नहीं है।",
                color = Color(0xFFFFC16B),
                style = MaterialTheme.typography.bodyMedium
            )
            Text(
                "हमारी सलाह: पहले platform की fees, terms और risks पढ़ें। केवल उतना ही पैसा लगाएँ जिसका नुकसान आप सह सकते हैं।",
                color = Color(0xFFD5DFEC)
            )
            Button(
                onClick = {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(COINSWITCH_URL)))
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF087F68),
                    contentColor = Color.White
                ),
                contentPadding = PaddingValues(vertical = 16.dp)
            ) {
                Text("COINSWITCH पर आगे बढ़ें", fontWeight = FontWeight.Bold)
            }
            Text("रेफरल कोड: ZUBQFCc", color = Color(0xFFAAB8CC), style = MaterialTheme.typography.bodySmall)
            Text(
                "Affiliate जानकारी: इस link से आप register करते हैं, तो AGLAYUG TECH को referral benefit मिल सकता है। Account बनाना, KYC approval, service availability और trading—ये सभी CoinSwitch की terms और आपकी eligibility पर निर्भर हैं।",
                color = Color(0xFFAAB8CC),
                style = MaterialTheme.typography.bodySmall
            )
            TextButton(onClick = onBack) { Text("Dashboard पर वापस जाएँ") }
        }
    }
}

@Composable
fun CandlestickChart(
    data: List<Candle>,
    livePrice: Double?,
    analysis: Step12Analysis,
    timeframe: String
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

        if (selectedIndex in data.indices) {
            val selectedCandle = data[selectedIndex]
            val candleColorName = if (selectedCandle.close >= selectedCandle.open) "GREEN" else "RED"
            val candleTimeText = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .format(java.util.Date(selectedCandle.time))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF172438))
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Text("CANDLE DETAILS • $timeframe", color = Color(0xFF55D6BE), style = MaterialTheme.typography.titleSmall)
                    Text("Time: $candleTimeText", color = Color(0xFFE8EEF8))
                    Text("Open: ${String.format(Locale.US, "%.8f", selectedCandle.open)}", color = Color(0xFFE8EEF8))
                    Text("High: ${String.format(Locale.US, "%.8f", selectedCandle.high)}", color = Color(0xFFE8EEF8))
                    Text("Low: ${String.format(Locale.US, "%.8f", selectedCandle.low)}", color = Color(0xFFE8EEF8))
                    Text("Close: ${String.format(Locale.US, "%.8f", selectedCandle.close)}", color = Color(0xFFE8EEF8))
                    Text(
                        "Color: $candleColorName" + if (selectedCandle.isClosed) " • CLOSED" else " • LIVE (NOT CLOSED)",
                        color = if (candleColorName == "GREEN") Color(0xFF55D6BE) else Color(0xFFF23645)
                    )
                }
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

            val candleMin = visibleCandles.minOf { it.low }
            val candleMax = visibleCandles.maxOf { it.high }
            val rawMin = candleMin
            val rawMax = candleMax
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
                                // Handle input in the Initial pass so the parent page's
                                // vertical scroll never gets first chance to consume a drag.
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                event.changes.forEach { change ->
                                    if (change.pressed && change.position != change.previousPosition) {
                                        change.consume()
                                    }
                                }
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
private fun PriceMovementChart(data: List<Candle>) {
    val background = Color(0xFF0E1726)
    val grid = Color(0xFF344054)
    val line = Color(0xFF55D6BE)
    Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = background)) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("PRICE MOVEMENT", color = Color(0xFFE8EEF8), style = MaterialTheme.typography.labelMedium)
            if (data.size < 2) {
                Box(Modifier.fillMaxWidth().height(220.dp), contentAlignment = Alignment.Center) {
                    Text("Waiting for price data…", color = Color(0xFF9AA9BF))
                }
            } else {
                val visible = data.takeLast(120)
                val low = visible.minOf { it.close }
                val high = visible.maxOf { it.close }
                val range = (high - low).coerceAtLeast(max(abs(high) * 0.000001, 0.0000001))
                Canvas(Modifier.fillMaxWidth().height(250.dp)) {
                    val left = 8.dp.toPx()
                    val right = size.width - 8.dp.toPx()
                    val top = 12.dp.toPx()
                    val bottom = size.height - 12.dp.toPx()
                    val width = right - left
                    val height = bottom - top
                    for (i in 0..4) {
                        val y = top + height * i / 4f
                        drawLine(grid, Offset(left, y), Offset(right, y), 1.dp.toPx())
                    }
                    val points = visible.mapIndexed { index, candle ->
                        Offset(left + index.toFloat() / (visible.size - 1).coerceAtLeast(1) * width,
                            bottom - ((candle.close - low) / range).toFloat() * height)
                    }
                    points.zipWithNext().forEach { (first, second) ->
                        drawLine(line, first, second, 2.dp.toPx())
                    }
                    points.lastOrNull()?.let { drawCircle(line, radius = 4.dp.toPx(), center = it) }
                }
                Text("Last closing prices", color = Color(0xFF9AA9BF), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

private data class ManualStructurePoint(
    val index: Double,
    val price: Double
)

private data class ManualStructureLine(
    val kind: String,
    val firstIndex: Double,
    val firstPrice: Double,
    val secondIndex: Double,
    val secondPrice: Double
)

private data class ManualPivotSelection(
    val index: Int,
    val price: Double,
    val isHigh: Boolean
)

/**
 * Connected structure chart. It uses only confirmed Support/Resistance points
 * already published by the independent Rule 1, Rule 2 and Rule 3 streams,
 * plus confirmed trend origins. No provisional candle pivots are created here.
 */
@Composable
private fun StructureLineChart(
    timeframe: String,
    data: List<Candle>,
    livePrice: Double?,
    analysis: Step12Analysis,
    rule3Swings: List<Rule3ConfirmedSwing>,
    selectedPivot: ManualPivotSelection?,
    onPivotSelected: (ManualPivotSelection?) -> Unit
) {
    val background = Color(0xFF0E1726)
    val grid = Color(0xFF344054)
    val supportColor = Color(0xFF55D6BE)
    val resistanceColor = Color(0xFFFFC16B)
    val structureColor = Color(0xFFB66BFF)
    // Independent pinch zoom and pan state for each timeframe's S/R structure chart.
    var horizontalZoom by remember(timeframe) { mutableStateOf(1f) }
    var verticalZoom by remember(timeframe) { mutableStateOf(1f) }
    var horizontalPanCandles by remember(timeframe) { mutableStateOf(0f) }
    // Pixel translation lets the user physically drag the plotted structure
    // left/right instead of merely selecting and refitting another candle window.
    var horizontalPanPixels by remember(timeframe) { mutableStateOf(0f) }
    var verticalPanFraction by remember(timeframe) { mutableStateOf(0f) }
    // Manual drawings are independent for each timeframe and never feed the trading engine.
    var drawingTool by remember(timeframe) { mutableStateOf("NONE") }
    val manualLevelPrice = selectedPivot?.price
    val manualLevelPivotIndex = selectedPivot?.index ?: -1
    val manualLevelIsHigh = selectedPivot?.isHigh
    var selectedManualLine by remember(timeframe) { mutableIntStateOf(-1) }
    var previewTrendStart by remember(timeframe) { mutableStateOf<ManualStructurePoint?>(null) }
    var previewTrendPoint by remember(timeframe) { mutableStateOf<ManualStructurePoint?>(null) }
    val manualLines = remember(timeframe) { mutableStateListOf<ManualStructureLine>() }
    data class SwingPoint(val index: Int, val price: Double, val high: Boolean)
    // The structure chart uses one canonical source of confirmed candle
    // pivots. Do not mix Rule 3 events or trend-origin markers into this
    // sequence: those are separate signals and can create duplicate or
    // out-of-order Support/Resistance dots.
    val rawPivots = MarketPulseStep12Engine.confirmedSwingsForChart(data)
        .filter { it.index in data.indices }
        .sortedWith(compareBy<Step12Swing> { it.index }.thenBy { if (it.high) 1 else 0 })

    // Keep the most extreme pivot when several consecutive pivots have the
    // same side. The displayed structure must alternate Low -> High -> Low
    // or High -> Low -> High, with each retained point connected in time.
    val alternatingPivots = mutableListOf<Step12Swing>()
    rawPivots.forEach { candidate ->
        val previous = alternatingPivots.lastOrNull()
        if (previous == null || previous.high != candidate.high) {
            alternatingPivots += candidate
        } else {
            val replace = if (candidate.high) {
                candidate.price > previous.price
            } else {
                candidate.price < previous.price
            }
            if (replace) alternatingPivots[alternatingPivots.lastIndex] = candidate
        }
    }
    // Default to 120 candles; pinch horizontally to widen/narrow the
    // visible candle window and drag to pan through loaded history.
    val visibleCount = (120f / horizontalZoom).toInt().coerceIn(12, data.size)
    val maxPan = (data.size - visibleCount).coerceAtLeast(0)
    val panOffset = horizontalPanCandles.toInt().coerceIn(0, maxPan)
    val visibleEndExclusive = (data.size - panOffset).coerceIn(visibleCount, data.size)
    val visibleStart = (visibleEndExclusive - visibleCount).coerceAtLeast(0)
    val visibleData = data.subList(visibleStart, visibleEndExclusive)
    val visiblePoints = alternatingPivots
        .filter { it.index in visibleStart until visibleEndExclusive }
        .map { SwingPoint(it.index, it.price, it.high) }

    Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = background)) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val trendName = when (analysis.trend.uppercase(Locale.US)) {
                "UPTREND" -> "UP TREND"
                "DOWNTREND" -> "DOWN TREND"
                else -> "TREND WAITING"
            }
            val trendColor = if (analysis.trend.equals("UPTREND", true)) supportColor else resistanceColor
            val originDescription = analysis.trendStartLevel?.let {
                "Origin: ${String.format(Locale.US, "%.2f", it)}"
            } ?: "Origin: waiting for confirmation"
            Text(
                "$trendName  •  $originDescription",
                color = trendColor,
                style = MaterialTheme.typography.labelMedium
            )
            Text("CONNECTED SWING STRUCTURE + SEPARATE HIGH/HIGH & LOW/LOW LINES", color = Color(0xFFE8EEF8), style = MaterialTheme.typography.labelMedium)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { drawingTool = if (drawingTool == "TREND") "NONE" else "TREND" },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF263448), contentColor = Color.White)
                    ) { Text("TREND LINE", color = Color.White, fontWeight = FontWeight.Bold) }
                    Button(
                        onClick = { drawingTool = if (drawingTool == "HORIZONTAL") "NONE" else "HORIZONTAL" },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF263448), contentColor = Color.White)
                    ) { Text("HORIZONTAL", color = Color.White, fontWeight = FontWeight.Bold) }
                }
                Button(
                    onClick = { drawingTool = if (drawingTool == "LEVEL") "NONE" else "LEVEL" },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (drawingTool == "LEVEL") Color(0xFF087F5B) else Color(0xFF174B62),
                        contentColor = Color.White
                    )
                ) { Text("SET PRICE LEVEL", color = Color.White, fontWeight = FontWeight.ExtraBold) }
            }
            if (manualLines.isNotEmpty() || manualLevelPrice != null) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                    if (manualLines.isNotEmpty()) {
                        Button(
                            onClick = {
                                manualLines.removeAt(manualLines.lastIndex)
                                selectedManualLine = -1
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF8A5A28),
                                contentColor = Color.White
                            ),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
                        ) { Text("DELETE LAST LINE", color = Color.White, fontWeight = FontWeight.Bold) }
                    }
                    if (manualLevelPrice != null) {
                        Button(
                            onClick = { onPivotSelected(null) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF8A5A28),
                                contentColor = Color.White
                            ),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
                        ) { Text("DELETE MARKER", color = Color.White, fontWeight = FontWeight.Bold) }
                    }
                    Button(
                        onClick = {
                            manualLines.clear()
                            onPivotSelected(null)
                            selectedManualLine = -1
                            previewTrendPoint = null
                            previewTrendStart = null
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFFB3263A),
                            contentColor = Color.White
                        ),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
                    ) { Text("CLEAR ALL", color = Color.White, fontWeight = FontWeight.Bold) }
                    }
                }
            }
            Text(
                if (drawingTool == "TREND") "Ek ungali se line ko drag karke banayein; end handles se angle/length aur beech se poori line adjust karein"
                else if (drawingTool == "HORIZONTAL") "Horizontal Line: jis price par line chahiye, chart par tap karein"
                else if (drawingTool == "LEVEL") "SET LEVEL: chart par tap karein; circle ka center exact price anchor hai. UPSIDE/DOWNSIDE se arrow direction chunein"
                else "Drawing ke liye upar se line tool chunein",
                color = Color(0xFF9AA9BF), style = MaterialTheme.typography.labelSmall
            )
            if (visibleData.size < 2) {
                Box(Modifier.fillMaxWidth().height(220.dp), contentAlignment = Alignment.Center) {
                    Text("Waiting for price data…", color = Color(0xFF9AA9BF))
                }
            } else if (visiblePoints.size < 2) {
                Box(Modifier.fillMaxWidth().height(220.dp), contentAlignment = Alignment.Center) {
                    Text("Waiting for two alternating confirmed High/Low points…", color = Color(0xFF9AA9BF))
                }
            } else {
                val currentMarketPrice = livePrice ?: data.lastOrNull()?.close
                // Scale the structure by its own confirmed pivot levels, not by
                // every candle wick in the entire loaded history. Otherwise one
                // distant historical extreme compresses all recent pivots into
                // a thin horizontal strip. Include live price for the moving tip.
                // Include every visible candle wick in the vertical price scale.
                // Pivot-only scaling distorted the price mapped from a manual tap.
                val structurePrices = visiblePoints.map { it.price } +
                    visibleData.flatMap { listOf(it.high, it.low) } +
                    listOfNotNull(currentMarketPrice) +
                    listOfNotNull(analysis.trendStartLevel)
                val low = structurePrices.minOrNull() ?: visibleData.minOf { it.low }
                val high = structurePrices.maxOrNull() ?: visibleData.maxOf { it.high }
                val baseRange = (high - low).coerceAtLeast(max(abs(high) * 0.000001, 0.0000001))
                val paddedBaseRange = baseRange * 1.24
                val zoomedRange = paddedBaseRange / verticalZoom.coerceIn(1f, 8f)
                val verticalCenter = (high + low) / 2.0 + verticalPanFraction * paddedBaseRange
                val chartLow = verticalCenter - zoomedRange / 2.0
                val chartHigh = verticalCenter + zoomedRange / 2.0
                val range = (chartHigh - chartLow).coerceAtLeast(max(abs(chartHigh) * 0.000001, 0.0000001))

                // Two-finger pinch: horizontal spread changes candle count;
                // vertical spread changes price scale. Translating fingers pans.
                Canvas(
                    Modifier.fillMaxWidth().height(250.dp).pointerInput(data.size, drawingTool, manualLines.size, horizontalPanPixels, verticalPanFraction, horizontalZoom, verticalZoom) {
                        awaitEachGesture {
                            val firstDown = awaitFirstDown(
                                requireUnconsumed = false,
                                pass = PointerEventPass.Initial
                            )
                            // Claim the gesture at the chart before LazyColumn's
                            // scroll handler receives it. This keeps the app page still.
                            firstDown.consume()
                            val drawStart = firstDown.position
                            var drawEnd = drawStart
                            if (drawingTool == "TREND") {
                                val l0 = 8.dp.toPx()
                                val b0 = size.height - 12.dp.toPx()
                                val w0 = (size.width - 16.dp.toPx()).coerceAtLeast(1f)
                                val h0 = (size.height - 24.dp.toPx()).coerceAtLeast(1f)
                                previewTrendStart = ManualStructurePoint(
                                    visibleStart.toDouble() +
                                        ((drawStart.x - l0 - horizontalPanPixels) / w0).coerceIn(0f,1f).toDouble() *
                                        (visibleData.size - 1).coerceAtLeast(1).toDouble(),
                                    chartLow + ((b0-drawStart.y)/h0).coerceIn(0f,1f).toDouble()*range
                                )
                            }
                            var editingLineIndex = -1
                            var editingFirstEndpoint = false
                            var editingWholeLine = false
                            if (drawingTool == "TREND") {
                                val l = 8.dp.toPx()
                                val r = size.width - 8.dp.toPx()
                                val t = 12.dp.toPx()
                                val b = size.height - 12.dp.toPx()
                                val w = (r - l).coerceAtLeast(1f)
                                val h = (b - t).coerceAtLeast(1f)
                                fun screenPoint(index: Double, price: Double) = Offset(
                                    l + ((index - visibleStart) / (visibleData.size - 1).coerceAtLeast(1)).toFloat() * w + horizontalPanPixels,
                                    b - ((price - chartLow) / range).toFloat() * h
                                )
                                var nearest = Float.MAX_VALUE
                                manualLines.forEachIndexed { i, line ->
                                    if (line.kind == "TREND") {
                                        val p1 = screenPoint(line.firstIndex, line.firstPrice)
                                        val p2 = screenPoint(line.secondIndex, line.secondPrice)
                                        val d1 = (p1 - drawStart).getDistance()
                                        val d2 = (p2 - drawStart).getDistance()
                                        val segment = p2 - p1
                                        val len2 = segment.x * segment.x + segment.y * segment.y
                                        val projection = if (len2 < 0.001f) 0f else
                                            (((drawStart.x-p1.x)*segment.x+(drawStart.y-p1.y)*segment.y)/len2).coerceIn(0f,1f)
                                        val nearestOnLine = Offset(p1.x+projection*segment.x,p1.y+projection*segment.y)
                                        val bodyDistance = (nearestOnLine-drawStart).getDistance()
                                        if (d1 < nearest && d1 <= 30.dp.toPx()) {
                                            nearest=d1; editingLineIndex=i; editingFirstEndpoint=true
                                        }
                                        if (d2 < nearest && d2 <= 30.dp.toPx()) {
                                            nearest=d2; editingLineIndex=i; editingFirstEndpoint=false
                                        }
                                        if (bodyDistance < nearest && bodyDistance <= 20.dp.toPx()) {
                                            nearest=bodyDistance; editingLineIndex=i; editingWholeLine=true
                                        }
                                    }
                                }
                            }
                            var previousXDistance = 0f
                            var previousYDistance = 0f
                            var previousCentroid = Offset.Zero
                            var previousSingleX: Float? = null
                            var previousSingleY: Float? = null
                            var hasPreviousPair = false
                            do {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                // Consume every pointer movement in Initial pass so
                                // the parent LazyColumn cannot scroll with this drag.
                                event.changes.forEach { change ->
                                    if (change.pressed) change.consume()
                                }
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.size >= 2) {
                                    val p1 = pressed[0].position
                                    val p2 = pressed[1].position
                                    val xDistance = kotlin.math.abs(p1.x - p2.x).coerceAtLeast(1f)
                                    val yDistance = kotlin.math.abs(p1.y - p2.y).coerceAtLeast(1f)
                                    val centroid = Offset((p1.x + p2.x) / 2f, (p1.y + p2.y) / 2f)
                                    if (hasPreviousPair) {
                                        val xFactor = (xDistance / previousXDistance).coerceIn(0.80f, 1.25f)
                                        horizontalZoom = (horizontalZoom * xFactor).coerceIn(0.5f, 8f)
                                        val yFactor = (yDistance / previousYDistance).coerceIn(0.80f, 1.25f)
                                        verticalZoom = (verticalZoom * yFactor).coerceIn(0.5f, 8f)
                                        horizontalPanPixels = (horizontalPanPixels +
                                            (centroid.x - previousCentroid.x))
                                            .coerceIn(-size.width * 2f, size.width * 2f)
                                        verticalPanFraction = (verticalPanFraction +
                                            (centroid.y - previousCentroid.y) / size.height * 1.5f)
                                            .coerceIn(-2f, 2f)
                                    }
                                    previousXDistance = xDistance
                                    previousYDistance = yDistance
                                    previousCentroid = centroid
                                    previousSingleX = null
                                    previousSingleY = null
                                    hasPreviousPair = true
                                } else if (pressed.size == 1) {
                                    val currentPosition = pressed.first().position
                                    // In drawing mode, a one-finger gesture is reserved
                                    // for placing an anchor; it must not pan the chart.
                                    if (drawingTool != "NONE") {
                                        drawEnd = currentPosition
                                        if (editingLineIndex < 0 && drawingTool == "TREND") {
                                            val l = 8.dp.toPx()
                                            val b = size.height - 12.dp.toPx()
                                            val w = (size.width - 16.dp.toPx()).coerceAtLeast(1f)
                                            val h = (size.height - 24.dp.toPx()).coerceAtLeast(1f)
                                            val idx = visibleStart.toDouble() +
                                                ((currentPosition.x - l - horizontalPanPixels) / w).coerceIn(0f, 1f).toDouble() *
                                                (visibleData.size - 1).coerceAtLeast(1).toDouble()
                                            val price = chartLow +
                                                ((b - currentPosition.y) / h).coerceIn(0f, 1f).toDouble() * range
                                            previewTrendPoint = ManualStructurePoint(idx, price)
                                        }
                                        if (editingLineIndex >= 0) {
                                            val l = 8.dp.toPx()
                                            val r = size.width - 8.dp.toPx()
                                            val t = 12.dp.toPx()
                                            val b = size.height - 12.dp.toPx()
                                            val w = (r - l).coerceAtLeast(1f)
                                            val h = (b - t).coerceAtLeast(1f)
                                            val index = visibleStart.toDouble() +
                                                ((currentPosition.x - l - horizontalPanPixels) / w)
                                                    .coerceIn(0f, 1f).toDouble() *
                                                (visibleData.size - 1).coerceAtLeast(1).toDouble()
                                            val price = chartLow +
                                                ((b - currentPosition.y) / h).coerceIn(0f, 1f).toDouble() * range
                                            val line = manualLines[editingLineIndex]
                                            if (editingWholeLine) {
                                                val startIndex = visibleStart.toDouble() +
                                                    ((drawStart.x-l-horizontalPanPixels)/w).coerceIn(0f,1f).toDouble() *
                                                    (visibleData.size-1).coerceAtLeast(1).toDouble()
                                                val startPrice = chartLow + ((b-drawStart.y)/h).coerceIn(0f,1f).toDouble()*range
                                                val dx=index-startIndex
                                                val dy=price-startPrice
                                                manualLines[editingLineIndex]=line.copy(
                                                    firstIndex=line.firstIndex+dx, secondIndex=line.secondIndex+dx,
                                                    firstPrice=line.firstPrice+dy, secondPrice=line.secondPrice+dy
                                                )
                                            } else if (editingFirstEndpoint) {
                                                manualLines[editingLineIndex]=line.copy(firstIndex=index,firstPrice=price)
                                            } else {
                                                manualLines[editingLineIndex]=line.copy(secondIndex=index,secondPrice=price)
                                            }
                                        }
                                        previousSingleX = currentPosition.x
                                        previousSingleY = currentPosition.y
                                        continue
                                    }
                                    val previousX = previousSingleX
                                    val previousY = previousSingleY
                                    if (previousX != null) {
                                        // Horizontal one-finger drag pans the timeline.
                                        horizontalPanPixels = (horizontalPanPixels +
                                            (currentPosition.x - previousX))
                                            .coerceIn(-size.width * 2f, size.width * 2f)
                                    }
                                    if (previousY != null) {
                                        // Vertical one-finger drag moves all plotted prices
                                        // up/down with the finger without changing scale.
                                        verticalPanFraction = (verticalPanFraction +
                                            (currentPosition.y - previousY) / size.height)
                                            .coerceIn(-1.5f, 1.5f)
                                    }
                                    previousSingleX = currentPosition.x
                                    previousSingleY = currentPosition.y
                                    hasPreviousPair = false
                                } else {
                                    previousSingleX = null
                                    previousSingleY = null
                                    hasPreviousPair = false
                                }
                            } while (event.changes.any { it.pressed })
                            if (drawingTool != "NONE") {
                                val leftPx = 8.dp.toPx()
                                val rightPx = size.width - 8.dp.toPx()
                                val topPx = 12.dp.toPx()
                                val bottomPx = size.height - 12.dp.toPx()
                                val plotWidth = (rightPx - leftPx).coerceAtLeast(1f)
                                val plotHeight = (bottomPx - topPx).coerceAtLeast(1f)
                                fun indexAt(position: Offset): Double =
                                    visibleStart.toDouble() +
                                        ((position.x - leftPx - horizontalPanPixels) / plotWidth)
                                            .coerceIn(0f, 1f).toDouble() *
                                        (visibleData.size - 1).coerceAtLeast(1).toDouble()
                                fun priceAt(position: Offset): Double =
                                    chartLow + ((bottomPx - position.y) / plotHeight)
                                        .coerceIn(0f, 1f).toDouble() * range
                                if (editingLineIndex >= 0) {
                                    // A tap on an existing trend line selects it; a drag
                                    // edits the same line. Keep the selection after release
                                    // so its handles remain available for the next adjustment.
                                    selectedManualLine = editingLineIndex
                                } else {
                                    val firstIndex = indexAt(drawStart)
                                    val firstPrice = priceAt(drawStart)
                                    val secondIndex = indexAt(drawEnd)
                                    val secondPrice = priceAt(drawEnd)
                                    if (drawingTool == "LEVEL") {
                                        // Set Level snaps ONLY to an actual confirmed support/resistance pivot.
                                        // A free tap between pivots must not create a false anchor.
                                        val tappedPivot = visiblePoints.map { pivot ->
                                            val x = leftPx + ((pivot.index - visibleStart).toFloat() /
                                                (visibleData.size - 1).coerceAtLeast(1)) * plotWidth + horizontalPanPixels
                                            val y = bottomPx - ((pivot.price - chartLow) / range).toFloat() * plotHeight
                                            val dx = x - drawStart.x
                                            val dy = y - drawStart.y
                                            pivot to kotlin.math.sqrt(dx * dx + dy * dy)
                                        }.minByOrNull { it.second }
                                            ?.takeIf { it.second <= 30.dp.toPx() }?.first
                                        if (tappedPivot != null) {
                                            onPivotSelected(ManualPivotSelection(tappedPivot.index, tappedPivot.price, tappedPivot.high))
                                            selectedManualLine = -1
                                        }
                                    } else if (drawingTool == "HORIZONTAL") {
                                        manualLines += ManualStructureLine("HORIZONTAL", firstIndex, firstPrice, firstIndex, firstPrice)
                                    } else if (kotlin.math.abs(secondIndex-firstIndex)>=0.25 ||
                                        kotlin.math.abs(secondPrice-firstPrice)>0.000001) {
                                        manualLines += ManualStructureLine("TREND", firstIndex, firstPrice, secondIndex, secondPrice)
                                        selectedManualLine = manualLines.lastIndex
                                    }
                                }
                                previewTrendPoint = null
                                previewTrendStart = null
                            }
                        }
                    }
                ) {
                    val left = 8.dp.toPx()
                    val right = size.width - 8.dp.toPx()
                    val top = 12.dp.toPx()
                    val bottom = size.height - 12.dp.toPx()
                    val width = right - left
                    val height = bottom - top
                    for (i in 0..4) {
                        val y = top + height * i / 4f
                        drawLine(grid, Offset(left, y), Offset(right, y), 1.dp.toPx())
                    }
                    fun point(swing: SwingPoint): Offset {
                        val xFraction = (swing.index - visibleStart).toFloat() /
                            (visibleData.size - 1).coerceAtLeast(1)
                        val yFraction = ((swing.price - chartLow) / range).toFloat()
                        // Do not clamp off-screen prices to the chart border.
                        // Clamping makes every pivot outside the viewport pile up
                        // along the top/bottom edge during vertical panning.
                        return Offset(
                            left + xFraction * width + horizontalPanPixels,
                            bottom - yFraction * height
                        )
                    }
                    // User-drawn lines are rendered in price/time coordinates, so they
                    // stay attached to their chart points while zooming and panning.
                    fun manualPoint(index: Double, price: Double): Offset {
                        val xFraction = (index - visibleStart) / (visibleData.size - 1).coerceAtLeast(1)
                        val yFraction = (price - chartLow) / range
                        return Offset(
                            left + xFraction.toFloat() * width + horizontalPanPixels,
                            bottom - yFraction.toFloat() * height
                        )
                    }
                    if (drawingTool == "TREND" && previewTrendStart != null && previewTrendPoint != null) {
                        val p1 = manualPoint(previewTrendStart!!.index, previewTrendStart!!.price)
                        val p2 = manualPoint(previewTrendPoint!!.index, previewTrendPoint!!.price)
                        drawLine(Color(0xFFB66BFF), p1, p2, 2.dp.toPx())
                        drawCircle(Color.White, 7.dp.toPx(), p1)
                        drawCircle(Color(0xFFB66BFF), 4.dp.toPx(), p1)
                        drawCircle(Color.White, 7.dp.toPx(), p2)
                        drawCircle(Color(0xFFB66BFF), 4.dp.toPx(), p2)
                    }
                    manualLevelPrice?.let { level ->
                        val pivotIndex = manualLevelPivotIndex
                        val markerPoint = if (pivotIndex >= 0) manualPoint(pivotIndex.toDouble(), level) else null
                        markerPoint?.let { center ->
                            // Support Low = green upward marker; Resistance High = red downward marker.
                            val isSupportPivot = manualLevelIsHigh == false
                            val arrowColor = if (isSupportPivot) Color(0xFF18C98B) else Color(0xFFFF5364)
                            // Only one directional arrow is drawn at the selected confirmed pivot.
                            val direction = if (isSupportPivot) -1f else 1f
                            val shaft = 13.dp.toPx()
                            val wing = 7.dp.toPx()
                            val stroke = 3.5.dp.toPx()
                            val tip = Offset(center.x, center.y + direction * shaft)
                            val tail = Offset(center.x, center.y - direction * shaft)
                            drawLine(arrowColor, tail, tip, stroke)
                            drawLine(arrowColor, tip, Offset(tip.x - wing, tip.y - direction * wing), stroke)
                            drawLine(arrowColor, tip, Offset(tip.x + wing, tip.y - direction * wing), stroke)
                        }
                    }
                    manualLines.forEachIndexed { lineIndex, line ->
                        val first = manualPoint(line.firstIndex, line.firstPrice)
                        val anchorSecond = manualPoint(line.secondIndex, line.secondPrice)
                        val rayEnd = if (line.kind == "HORIZONTAL") {
                            Offset(right + horizontalPanPixels, first.y)
                        } else {
                            val dx=line.secondIndex-line.firstIndex
                            val dy=line.secondPrice-line.firstPrice
                            val endIndex=visibleEndExclusive-1.0
                            val extendedPrice=if(kotlin.math.abs(dx)<0.000001) line.secondPrice
                                else line.firstPrice+dy/dx*(endIndex-line.firstIndex)
                            manualPoint(endIndex,extendedPrice)
                        }
                        val color=if(line.kind=="HORIZONTAL") Color(0xFFFFC16B) else Color(0xFFB66BFF)
                        drawLine(color,first,rayEnd,2.dp.toPx())
                        if(line.kind=="TREND" && (drawingTool=="TREND" || selectedManualLine==lineIndex)){
                            drawCircle(Color.White,8.dp.toPx(),first)
                            drawCircle(color,5.dp.toPx(),first)
                            drawCircle(Color.White,8.dp.toPx(),anchorSecond)
                            drawCircle(color,5.dp.toPx(),anchorSecond)
                        }
                    }
                    // Keep the original purple zigzag connecting alternating confirmed highs and lows.
                    visiblePoints.zipWithNext().forEach { (first, second) ->
                        drawLine(structureColor, point(first), point(second), 3.dp.toPx())
                    }
                    // Also draw independent, thin guides: resistance high-to-high and support low-to-low.
                    // These additional guides do not replace the original connected swing structure.
                    visiblePoints.filter { it.high }.zipWithNext().forEach { (first, second) ->
                        drawLine(resistanceColor, point(first), point(second), 1.5.dp.toPx())
                    }
                    visiblePoints.filter { !it.high }.zipWithNext().forEach { (first, second) ->
                        drawLine(supportColor, point(first), point(second), 1.5.dp.toPx())
                    }
                    visiblePoints.forEach { swing ->
                        drawCircle(
                            if (swing.high) resistanceColor else supportColor,
                            radius = 3.dp.toPx(),
                            center = point(swing)
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text("● RESISTANCE (High)", color = resistanceColor, style = MaterialTheme.typography.labelSmall)
                    Text("● SUPPORT (Low)", color = supportColor, style = MaterialTheme.typography.labelSmall)
                }
                Text(
                    "Recent 120 candles • Confirmed High/Low pivots + live price extension",
                    color = Color(0xFF9AA9BF),
                    style = MaterialTheme.typography.labelSmall
                )
                if (selectedPivot == null) {
                    Text("SET LEVEL चुनें और किसी CONFIRMED SUPPORT (LOW) या RESISTANCE (HIGH) बिंदु को टैप करें। नीचे Dashboard उसी Pivot से सभी Pressure की गणना करेगा.",
                        color = Color(0xFF9AA9BF), style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
private fun TrendPressurePanel(
    report: Step12Analysis,
    timeframe: String,
    candles: List<Candle>,
    positionState: PositionEngineState,
    selectedPivot: ManualPivotSelection?
) {
    val accent = Color(0xFF55D6BE)
    val muted = Color(0xFF9FB0C8)
    val panel = Color(0xFF111827)

    // Closed-candle counts remain confirmed historical counts.
    val activeTrendCandles = remember(selectedPivot, candles) {
        val start = selectedPivot?.index?.coerceIn(0, candles.size) ?: candles.size
        candles.drop(start).filter { it.isClosed }
    }
    val totalTrendCandles = activeTrendCandles.size
    val greenCandles = activeTrendCandles.count { it.close > it.open }
    val redCandles = activeTrendCandles.count { it.close < it.open }
    val dojiCandles = activeTrendCandles.count { it.close == it.open }

    // Pressure display includes the currently forming candle as well as all
    // closed candles from the active trend origin. Binance kline updates refresh
    // its OHLC values while the candle is live, so these cards update intrabar.
    val liveTrendCandles = remember(selectedPivot, candles) {
        val start = selectedPivot?.index?.coerceIn(0, candles.size) ?: candles.size
        candles.drop(start).distinctBy { it.time }.sortedBy { it.time }
    }
    fun pressureFor(group: List<Candle>): Pair<Double, Double> {
        var buy = 0.0
        var sell = 0.0
        var count = 0
        group.forEach { candle ->
            val range = (candle.high - candle.low).coerceAtLeast(0.0)
            if (range <= 0.0 || candle.close == candle.open) return@forEach
            val body = abs(candle.close - candle.open)
            val upperWick = (candle.high - max(candle.open, candle.close)).coerceAtLeast(0.0)
            val lowerWick = (min(candle.open, candle.close) - candle.low).coerceAtLeast(0.0)
            val green = candle.close > candle.open
            val buyers = if (green) body + lowerWick else lowerWick
            val sellers = if (green) upperWick else body + upperWick
            buy += buyers / range * 100.0
            sell += sellers / range * 100.0
            count++
        }
        return if (count == 0) 0.0 to 0.0 else (buy / count) to (sell / count)
    }
    val liveGreenCandles = liveTrendCandles.filter { it.close > it.open }
    val liveRedCandles = liveTrendCandles.filter { it.close < it.open }
    val liveGreenPressure = pressureFor(liveGreenCandles)
    val liveRedPressure = pressureFor(liveRedCandles)
    val liveOverallPressure = pressureFor(liveTrendCandles.filter { it.close != it.open })
    val liveCandleInProgress = liveTrendCandles.lastOrNull()?.takeIf { !it.isClosed }

    val tradeSetup = remember(report, candles) {
        MarketPulseTradeSetupEngine.evaluate(candles, report)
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
                    Text("PIVOT-BASED ANALYSIS • $timeframe", color = accent, style = MaterialTheme.typography.labelSmall)
                    if (selectedPivot == null) {
                        Text("Select a confirmed Support (Low) or Resistance (High) marker on the chart.", color = muted)
                    } else {
                        Text(
                            "Connected: ${if (selectedPivot.isHigh) "RESISTANCE HIGH" else "SUPPORT LOW"} • Price: ${price(selectedPivot.price)}",
                            color = Color.White
                        )
                        Text(
                            if (selectedPivot.isHigh) "DOWNTREND • RED CANDLES are counted separately from GREEN"
                            else "UPTREND • GREEN CANDLES are counted separately from RED",
                            color = muted
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column {
                            Text("PIVOT PRICE", color = muted, style = MaterialTheme.typography.labelSmall)
                            Text(price(selectedPivot?.price), color = Color.White, style = MaterialTheme.typography.titleMedium)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("CLOSED CANDLES FROM PIVOT", color = muted, style = MaterialTheme.typography.labelSmall)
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
                    border = androidx.compose.foundation.BorderStroke(1.dp, titleColor.copy(alpha = 0.55f)),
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

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("LIVE CANDLE PRESSURE", color = accent, style = MaterialTheme.typography.titleSmall)
                Text(
                    if (liveCandleInProgress != null) "● LIVE" else "● CLOSED",
                    color = if (liveCandleInProgress != null) accent else muted,
                    style = MaterialTheme.typography.labelSmall
                )
            }
            PressurePair("GREEN CANDLES • BUY / SELL", liveGreenPressure.first, liveGreenPressure.second, accent)
            PressurePair("RED CANDLES • BUY / SELL", liveRedPressure.first, liveRedPressure.second, Color(0xFFFF7185))

            Text("OVERALL PRESSURE • GREEN + RED", color = accent, style = MaterialTheme.typography.titleSmall)
            Card(
                colors = CardDefaults.cardColors(containerColor = panel),
                border = androidx.compose.foundation.BorderStroke(1.dp, accent.copy(alpha = 0.65f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Total Buying Pressure", color = accent)
                        Text(pct(liveOverallPressure.first), color = Color.White)
                    }
                    LinearProgressIndicator(
                        progress = { (liveOverallPressure.first / 100.0).toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = accent,
                        trackColor = Color(0xFF263548)
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Total Selling Pressure", color = Color(0xFFFF7185))
                        Text(pct(liveOverallPressure.second), color = Color.White)
                    }
                    LinearProgressIndicator(
                        progress = { (liveOverallPressure.second / 100.0).toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = Color(0xFFFF7185),
                        trackColor = Color(0xFF263548)
                    )
                    Text(
                        "BUY + SELL = ${(liveOverallPressure.first + liveOverallPressure.second).roundToInt()}% • " +
                            (if (liveOverallPressure.first > liveOverallPressure.second) "BUYERS"
                            else if (liveOverallPressure.second > liveOverallPressure.first) "SELLERS" else "BALANCED"),
                        color = Color.White,
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "Live strength: ${classifyPressure(liveOverallPressure.first).displayName()} BUY / " +
                            "${classifyPressure(liveOverallPressure.second).displayName()} SELL",
                        color = muted,
                        style = MaterialTheme.typography.bodySmall
                    )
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
                "Pressure: 0–59% Weak • 60–79% Medium • 80–100% Strong",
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
}// Affiliate disclosure uses the same seamless single-line scrolling pattern.
                    val affiliateDisclosure =
                        "Affiliate disclosure: If you register through this link, AGLAYUG TECH may receive a referral benefit."
                    var affiliateTextWidthPx by remember { mutableIntStateOf(0) }
                    var affiliateBoxWidthPx by remember { mutableIntStateOf(0) }
                    val affiliateOffset = remember { androidx.compose.animation.core.Animatable(0f) }
                    LaunchedEffect(affiliateTextWidthPx, affiliateBoxWidthPx) {
                        if (affiliateTextWidthPx > 0 && affiliateBoxWidthPx > 0) {
                            affiliateOffset.snapTo(-affiliateTextWidthPx.toFloat())
                            while (true) {
                                affiliateOffset.animateTo(
                                    targetValue = 0f,
                                    animationSpec = tween(
                                        durationMillis = (affiliateTextWidthPx * 18).coerceAtLeast(12000),
                                        easing = LinearEasing
                                    )
                                )
                                affiliateOffset.snapTo(-affiliateTextWidthPx.toFloat())
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(24.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .onSizeChanged { affiliateBoxWidthPx = it.width },
                        contentAlignment = Alignment.CenterStart
                    ) {
                        Row(
                            modifier = Modifier.offset {
                                androidx.compose.ui.unit.IntOffset(affiliateOffset.value.roundToInt(), 0)
                            },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            repeat(2) { copy ->
                                Text(
                                    affiliateDisclosure,
                                    modifier = Modifier.then(
                                        if (copy == 0) Modifier.onSizeChanged {
                                            affiliateTextWidthPx = it.width
                                        } else Modifier
                                    ),
                                    color = Color(0xFF9AAAC2),
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }

                item {
                    Text("CRYPTO MARKET", style = MaterialTheme.typography.titleMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("BTCUSDT", "ETHUSDT", "SOLUSDT", "BNBUSDT").forEach { selectedSymbol ->
                            val coinColors = when (selectedSymbol) {
                                "BTCUSDT" -> Triple(Color(0xFFF7931A), Color(0xFF4A2D12), Color.White)
                                "ETHUSDT" -> Triple(Color(0xFF627EEA), Color(0xFF202D58), Color.White)
                                "SOLUSDT" -> Triple(Color(0xFF9945FF), Color(0xFF35204F), Color.White)
                                else -> Triple(Color(0xFFF0B90B), Color(0xFF493B12), Color.White)
                            }
                            FilterChip(
                                selected = symbol == selectedSymbol,
                                onClick = {
                                    activeFeedKey = "$selectedSymbol|$tf"
                                    symbol = selectedSymbol
                                    price = null
                                },
                                label = { Text(selectedSymbol.removeSuffix("USDT"), fontWeight = FontWeight.Bold) },
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = coinColors.second,
                                    selectedContainerColor = coinColors.first,
                                    labelColor = coinColors.third,
                                    selectedLabelColor = Color(0xFF101828)
                                )
                            )
                        }
                    }

                    Text(
                        "Live Price: " +
                            (price?.let {
                                String.format(Locale.US, "%,.2f USDT", it)
                            } ?: "—")
                    )
                    error?.let {
                        Text("History error: $it", color = Color(0xFFFF7185))
                    }
                }

                item {
                    Text("Timeframe")
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf("1m", "5m", "15m", "1h").forEach { value ->
                            val tfColors = when (value) {
                                "1m" -> Triple(Color(0xFF087F68), Color(0xFF123D38), Color.White)
                                "5m" -> Triple(Color(0xFF2563EB), Color(0xFF172F58), Color.White)
                                "15m" -> Triple(Color(0xFF9333EA), Color(0xFF38204F), Color.White)
                                else -> Triple(Color(0xFFD97706), Color(0xFF4A3017), Color.White)
                            }
                            FilterChip(
                                selected = tf == value,
                                onClick = {
                                    activeFeedKey = "$symbol|$value"
                                    tf = value
                                },
                                label = { Text(value, fontWeight = FontWeight.Bold) },
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = tfColors.second,
                                    selectedContainerColor = tfColors.first,
                                    labelColor = tfColors.third,
                                    selectedLabelColor = Color.White
                                )
                            )
                        }
                    }
                }

                item {
                    Text(
                        "LIVE STRUCTURE LINE CHART • $tf",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color(0xFF55D6BE)
                    )
                    PriceMovementChart(data = candles)
                }

                item {
                    Text(
                        "SUPPORT–RESISTANCE STRUCTURE • $tf",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color(0xFF7AA7FF)
                    )
                    StructureLineChart(
                        timeframe = tf,
                        data = candles,
                        livePrice = price,
                        analysis = effectiveReport,
                        rule3Swings = rule3Swings,
                        selectedPivot = manualPivotSelections[activePivotKey],
                        onPivotSelected = { selection ->
                            if (selection == null) manualPivotSelections.remove(activePivotKey)
                            else manualPivotSelections[activePivotKey] = selection
                        }
                    )
                }

                item {
                    Text(
                        "Live Candlestick Chart • $tf",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color(0xFF55D6BE)
                    )
                    CandlestickChart(
                        data = candles,
                        livePrice = price,
                        analysis = effectiveReport,
                        timeframe = tf
                    )
                }

                item {
                    TrendPressurePanel(
                        report = effectiveReport,
                        timeframe = tf,
                        candles = candles,
                        positionState = positionStates[positionKey] ?: PositionEngineState(),
                        selectedPivot = manualPivotSelections[activePivotKey]
                    )
                }

                item {
                    HorizontalDivider(color = Color(0xFF334155), thickness = 1.dp)
                    Text("MULTI-FACTOR AI ANALYSIS • $tf", style = MaterialTheme.typography.titleLarge, color = Color(0xFF55D6BE))
                    MultiFactorAnalysisPage(
                        initialSymbol = symbol,
                        initialTimeframe = tf,
                        selectedPivot = manualPivotSelections[activePivotKey]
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
private fun MultiFactorAnalysisPage(
    initialSymbol: String,
    initialTimeframe: String,
    selectedPivot: ManualPivotSelection?
) {
    // This page is intentionally isolated from the locked trend/S-R engines.
    // It reads the same public market feed but does not place or execute orders.
    val feed = remember { PublicMarketFeed() }
    var symbol by remember { mutableStateOf(initialSymbol) }
    var timeframe by remember { mutableStateOf(initialTimeframe) }
    var price by remember { mutableStateOf<Double?>(null) }
    var candles by remember { mutableStateOf<List<Candle>>(emptyList()) }
    val pageCandleCache = remember { mutableStateMapOf<String, List<Candle>>() }
    var feedStatus by remember { mutableStateOf("Connecting…") }
    var higherTimeframeReport by remember { mutableStateOf<Step12Analysis?>(null) }
    var higherTimeframeName by remember { mutableStateOf<String?>(null) }

    DisposableEffect(symbol, timeframe) {
        val feedKey = "$symbol|$timeframe"
        feed.connect(
            symbol = symbol,
            timeframe = timeframe,
            onPrice = { price = it },
            onCandle = { incoming ->
                val updated = mergeCandleLists(pageCandleCache[feedKey].orEmpty(), listOf(incoming))
                pageCandleCache[feedKey] = updated
                candles = updated
            },
            onStatus = { feedStatus = it },
            onLiveCandlePrice = { _, _, _, _, _ -> }
        )
        onDispose { feed.close() }
    }
    LaunchedEffect(symbol, timeframe) {
        val feedKey = "$symbol|$timeframe"
        candles = pageCandleCache[feedKey].orEmpty()
        higherTimeframeReport = null
        higherTimeframeName = when (timeframe) {
            "1m" -> "5m"
            "5m" -> "15m"
            "15m" -> "1h"
            else -> null
        }
        runCatching { feed.candles(symbol, timeframe) }
            .onSuccess { history ->
                val merged = mergeCandleLists(history, pageCandleCache[feedKey].orEmpty())
                pageCandleCache[feedKey] = merged
                candles = merged
            }
            .onFailure { feedStatus = "History unavailable: ${it.message ?: "error"}" }
        val higherTf = higherTimeframeName
        if (higherTf != null) {
            runCatching { feed.candles(symbol, higherTf) }
                .onSuccess { history ->
                    val higherClosed = history.filter { it.isClosed }
                    if (higherClosed.size >= 10) {
                        higherTimeframeReport = MarketPulseStep12Engine.analyze(higherClosed)
                    }
                }
        }
    }

    val allClosed = candles.filter { it.isClosed }
    // Multi-factor analysis is scoped to the exact Support/Resistance pivot
    // selected on the dashboard. Without a pivot, do not silently analyze
    // the whole chart as if it were the selected trade.
    val pivotStartIndex = selectedPivot?.index?.coerceIn(0, allClosed.size)
    val closed = if (pivotStartIndex != null) allClosed.drop(pivotStartIndex) else emptyList()
    val report = remember(closed) { MarketPulseStep12Engine.analyze(closed) }
    fun pivotPressure(group: List<Candle>): Pair<Double, Double> {
        var buy = 0.0
        var sell = 0.0
        var count = 0
        group.forEach { candle ->
            val range = (candle.high - candle.low).coerceAtLeast(0.0)
            if (range <= 0.0 || candle.close == candle.open) return@forEach
            val body = abs(candle.close - candle.open)
            val upperWick = (candle.high - max(candle.open, candle.close)).coerceAtLeast(0.0)
            val lowerWick = (min(candle.open, candle.close) - candle.low).coerceAtLeast(0.0)
            val green = candle.close > candle.open
            buy += (if (green) body + lowerWick else lowerWick) / range * 100.0
            sell += (if (green) upperWick else body + upperWick) / range * 100.0
            count++
        }
        return if (count == 0) 0.0 to 0.0 else buy / count to sell / count
    }
    val pivotOverallPressure = remember(closed) { pivotPressure(closed) }
    val recent = closed.takeLast(20)
    val prior = closed.dropLast(1).takeLast(19)
    val avgVolume = prior.map { it.volume }.average().takeIf { it.isFinite() && it > 0.0 }
    val latest = closed.lastOrNull()
    val volumeRatio = if (latest != null && avgVolume != null) latest.volume / avgVolume else null
    val momentum = if (closed.size >= 6) {
        val first = closed[closed.lastIndex - 5].close
        val last = closed.last().close
        if (first > 0.0) ((last - first) / first) * 100.0 else null
    } else null

    // Eight-factor directional model. Locked trend/S-R engines are read-only here.
    val selectedDirection = when {
        selectedPivot == null -> "WAIT • SELECT PIVOT"
        selectedPivot.isHigh -> "DOWNTREND"
        else -> "UPTREND"
    }
    val trendScore = when (selectedDirection) {
        "UPTREND" -> 1.0
        "DOWNTREND" -> -1.0
        else -> 0.0
    }
    val pressureScore = ((pivotOverallPressure.first - pivotOverallPressure.second) / 100.0)
        .coerceIn(-1.0, 1.0)
    val momentumScore = ((momentum ?: 0.0) / 1.0).coerceIn(-1.0, 1.0)
    val volumeDirection = when {
        volumeRatio == null || volumeRatio < 1.15 || latest == null -> 0.0
        latest.close > latest.open -> 1.0
        latest.close < latest.open -> -1.0
        else -> 0.0
    }
    val support = selectedPivot?.takeIf { !it.isHigh }?.price
    val resistance = selectedPivot?.takeIf { it.isHigh }?.price
    val structureScore = when {
        selectedDirection == "UPTREND" && support != null && latest != null && latest.close > support -> 1.0
        selectedDirection == "DOWNTREND" && resistance != null && latest != null && latest.close < resistance -> -1.0
        else -> 0.0
    }
    val higherTrendScore = when (higherTimeframeReport?.trend) {
        "UPTREND" -> 1.0
        "DOWNTREND" -> -1.0
        else -> 0.0
    }
    val alignmentScore = when {
        higherTimeframeReport == null -> 0.0
        trendScore != 0.0 && higherTrendScore == trendScore -> trendScore
        trendScore != 0.0 && higherTrendScore == -trendScore -> -trendScore
        else -> 0.0
    }
    val sweepWindow = closed.dropLast(1).takeLast(10)
    val priorHigh = sweepWindow.maxOfOrNull { it.high }
    val priorLow = sweepWindow.minOfOrNull { it.low }
    val liquiditySweep = when {
        latest != null && priorLow != null && latest.low < priorLow && latest.close > priorLow -> 1.0
        latest != null && priorHigh != null && latest.high > priorHigh && latest.close < priorHigh -> -1.0
        else -> 0.0
    }
    val atrValues = closed.zipWithNext().takeLast(14).map { (previous, current) ->
        max(current.high - current.low, max(abs(current.high - previous.close), abs(current.low - previous.close)))
    }
    val atr = atrValues.average().takeIf { it.isFinite() && it > 0.0 }
    val atrPercent = if (atr != null && latest != null && latest.close > 0.0) atr / latest.close * 100.0 else null
    // ATR measures tradability/volatility, not BUY or SELL direction.
    val volatilityScore = if (atrPercent != null && atrPercent >= 0.05) 0.0 else 0.0

    val weightedNet = trendScore * 0.20 +
        pressureScore * 0.25 +
        momentumScore * 0.15 +
        volumeDirection * 0.10 +
        structureScore * 0.15 +
        alignmentScore * 0.05 +
        liquiditySweep * 0.05 +
        volatilityScore * 0.05
    val availableCount = listOf(
        closed.size >= 10, closed.size >= 10, momentum != null, volumeRatio != null,
        support != null || resistance != null,
        higherTimeframeName == null || higherTimeframeReport != null,
        sweepWindow.size >= 10, atrPercent != null
    ).count { it }
    // The displayed score is normalized to the weights of factors with real data.
    val availableWeight = (if (closed.size >= 10) 0.20 else 0.0) +
        (if (closed.size >= 10) 0.25 else 0.0) +
        (if (momentum != null) 0.15 else 0.0) +
        (if (volumeRatio != null) 0.10 else 0.0) +
        (if (support != null || resistance != null) 0.15 else 0.0) +
        (if (higherTimeframeReport != null) 0.05 else 0.0) +
        (if (sweepWindow.size >= 10) 0.05 else 0.0) +
        (if (atrPercent != null) 0.05 else 0.0)
    val normalizedNet = if (availableWeight > 0.0) (weightedNet / availableWeight).coerceIn(-1.0, 1.0) else 0.0
    val buyScore = ((50.0 + normalizedNet * 50.0).roundToInt()).coerceIn(0, 100)
    val sellScore = 100 - buyScore
    val directionalEdge = kotlin.math.abs(buyScore - sellScore)
    // Signal strength alone never authorizes an entry. Require directional
    // agreement from trend, pressure, momentum, volume and confirmed structure.
    val rawSignal = when {
        closed.size < 20 || availableCount < 6 -> "WAIT"
        directionalEdge < 30 -> "WAIT"
        buyScore >= 65 -> "BUY"
        sellScore >= 65 -> "SELL"
        else -> "WAIT"
    }
    val higherTimeframeRequired = higherTimeframeName != null
    val higherTimeframeConflict = higherTimeframeReport != null &&
        ((rawSignal == "BUY" && higherTrendScore < 0.0) ||
            (rawSignal == "SELL" && higherTrendScore > 0.0))
    val higherTimeframeUnconfirmed = higherTimeframeRequired && higherTimeframeReport == null
    val entryPrice = latest?.close

    // Reversal confirmation is delegated to the existing, separate trade-setup
    // engine. It requires a closed multi-candle reversal pattern, a confirmed
    // S/R breakout or breakdown, eligible prior-trend pressure, and above-baseline
    // pattern volume. The locked Trend and S/R engines remain read-only here.
    val reversalSetup = MarketPulseTradeSetupEngine.evaluate(closed, report)
    val reversalBuyConfirmed = reversalSetup.signal == "BUY SETUP"
    val reversalSellConfirmed = reversalSetup.signal == "SELL SETUP"

    // Continuation trades use the current trend's matching pressure.
    val continuationChecksPass = when (rawSignal) {
        "BUY" -> trendScore > 0.0 && pressureScore >= 0.10 &&
            momentumScore > 0.0 && volumeDirection > 0.0 && structureScore > 0.0
        "SELL" -> trendScore < 0.0 && pressureScore <= -0.10 &&
            momentumScore < 0.0 && volumeDirection < 0.0 && structureScore < 0.0
        else -> false
    }

    // Reversal trades may oppose the still-active prior trend only when the
    // dedicated engine confirms the opposite closed-candle S/R break. The
    // existing reversal engine independently blocks strong prior pressure.
    // Momentum and relative volume must confirm the reversal direction too.
    val reversalChecksPass = when (rawSignal) {
        "BUY" -> reversalBuyConfirmed && trendScore < 0.0 &&
            momentumScore > 0.0 && volumeDirection > 0.0 &&
            resistance != null && entryPrice != null && entryPrice > resistance
        "SELL" -> reversalSellConfirmed && trendScore > 0.0 &&
            momentumScore < 0.0 && volumeDirection < 0.0 &&
            support != null && entryPrice != null && entryPrice < support
        else -> false
    }
    val directionChecksPass = continuationChecksPass || reversalChecksPass

    // For a breakout reversal, the broken confirmed S/R level becomes the
    // protective stop; continuation entries keep using the trend-side level.
    val stopLoss = when {
        rawSignal == "BUY" && reversalBuyConfirmed ->
            resistance?.takeIf { entryPrice != null && it < entryPrice }
        rawSignal == "SELL" && reversalSellConfirmed ->
            support?.takeIf { entryPrice != null && it > entryPrice }
        rawSignal == "BUY" ->
            support?.takeIf { entryPrice != null && it < entryPrice }
        rawSignal == "SELL" ->
            resistance?.takeIf { entryPrice != null && it > entryPrice }
        else -> null
    }
    val finalSignal = when {
        rawSignal == "WAIT" -> "WAIT"
        higherTimeframeConflict || higherTimeframeUnconfirmed -> "WAIT"
        !directionChecksPass -> "WAIT"
        stopLoss == null -> "WAIT"
        else -> rawSignal
    }
    val riskDistance = if (entryPrice != null && stopLoss != null) abs(entryPrice - stopLoss) else null
    val target1 = if (riskDistance != null && entryPrice != null) {
        if (finalSignal == "BUY") entryPrice + riskDistance else entryPrice - riskDistance
    } else null
    val target2 = if (riskDistance != null && entryPrice != null) {
        if (finalSignal == "BUY") entryPrice + riskDistance * 2 else entryPrice - riskDistance * 2
    } else null
    val target3 = if (riskDistance != null && entryPrice != null) {
        if (finalSignal == "BUY") entryPrice + riskDistance * 3 else entryPrice - riskDistance * 3
    } else null
    val signalColor = when (finalSignal) {
        "BUY" -> Color(0xFF20C997)
        "SELL" -> Color(0xFFFF6677)
        else -> Color(0xFFFFC16B)
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF142238))) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("SELECTED DASHBOARD TRADE", color = Color(0xFF55D6BE), style = MaterialTheme.typography.labelLarge)
                    Text(
                        if (selectedPivot == null) "No Support/Resistance pivot selected. Go back and tap a confirmed pivot on the chart."
                        else "${symbol.removeSuffix("USDT")} • $timeframe • ${if (selectedPivot.isHigh) "RESISTANCE / DOWNTREND" else "SUPPORT / UPTREND"} • ${String.format(Locale.US, "%.2f", selectedPivot.price)}",
                        color = Color.White
                    )
                    Text("All candle-based factors below use closed candles starting at the selected pivot candle.", color = Color(0xFF9AAAC2), style = MaterialTheme.typography.bodySmall)
                }
            }
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF17243A))) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("FINAL CONSOLIDATED SIGNAL", color = Color(0xFF9AAAC2))
                    Text(finalSignal, style = MaterialTheme.typography.headlineLarge, color = signalColor)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("BUY: $buyScore%", color = Color(0xFF20C997), style = MaterialTheme.typography.titleMedium)
                        Text("SELL: $sellScore%", color = Color(0xFFFF6677), style = MaterialTheme.typography.titleMedium)
                    }
                    Row(Modifier.fillMaxWidth().height(10.dp)) {
                        Box(Modifier.weight(buyScore.coerceAtLeast(1).toFloat()).fillMaxHeight().background(Color(0xFF20C997)))
                        Box(Modifier.weight(sellScore.coerceAtLeast(1).toFloat()).fillMaxHeight().background(Color(0xFFFF6677)))
                    }
                    Text("BUY + SELL = 100% • Directional strength score, not win probability.", style = MaterialTheme.typography.bodySmall)
                    Text("Raw: $rawSignal • Final: $finalSignal • Factors available: $availableCount/8", style = MaterialTheme.typography.bodySmall, color = signalColor)
                    if (finalSignal == "WAIT") {
                        Text("No entry: wait for strong score and full factor confirmation.", style = MaterialTheme.typography.bodySmall, color = Color(0xFFFFC16B))
                    }
                    Text("BUY / SELL execution is not automatic. WAIT means confirmation or data is insufficient.")
                    Text("Price: ${price?.let { String.format(Locale.US, "%,.2f USDT", it) } ?: "—"}  •  $feedStatus", style = MaterialTheme.typography.bodySmall)
                }
            }
            Text("AVAILABLE MARKET FACTORS", style = MaterialTheme.typography.titleMedium)
            FactorRow("Market trend", selectedDirection, if (trendScore > 0) "BUY bias • selected Support pivot" else if (trendScore < 0) "SELL bias • selected Resistance pivot" else "Select a confirmed chart pivot")
            FactorRow("Candle buying pressure", String.format(Locale.US, "%.1f%%", pivotOverallPressure.first), String.format(Locale.US, "Selling: %.1f%% • from selected pivot", pivotOverallPressure.second))
            FactorRow("Recent price momentum", momentum?.let { String.format(Locale.US, "%.3f%%", it) } ?: "DATA UNAVAILABLE", "Last 6 closed candles")
            FactorRow("Relative volume", volumeRatio?.let { String.format(Locale.US, "%.2fx average", it) } ?: "DATA UNAVAILABLE", "Latest closed candle vs prior 19")
            FactorRow("Support / Resistance structure", if (selectedPivot == null) "PIVOT NOT SELECTED" else if (selectedPivot.isHigh) "RESISTANCE HIGH" else "SUPPORT LOW", "Selected trade anchor: ${selectedPivot?.price?.let { String.format(Locale.US, "%.2f", it) } ?: "—"}")
            FactorRow("Multi-timeframe alignment", higherTimeframeReport?.trend ?: if (higherTimeframeName == null) "NOT REQUIRED" else "DATA UNAVAILABLE", higherTimeframeName?.let { "Higher timeframe: $it" } ?: "No higher timeframe filter")
            FactorRow("Liquidity sweep", when (liquiditySweep) { 1.0 -> "BUY-SIDE REVERSAL" ; -1.0 -> "SELL-SIDE REVERSAL"; else -> "NO CONFIRMED SWEEP" }, "Last closed candle vs previous 10-candle high/low")
            FactorRow("Volatility / ATR", atrPercent?.let { String.format(Locale.US, "%.3f%% ATR", it) } ?: "DATA UNAVAILABLE", "14-period average true range • tradeability filter")
            HorizontalDivider()
            Text("TRADE PLAN", style = MaterialTheme.typography.titleMedium, color = Color(0xFF55D6BE))
            val tradePlanConfirmed = finalSignal != "WAIT" && entryPrice != null && stopLoss != null &&
                target1 != null && target2 != null && target3 != null
            FactorRow("Entry", if (tradePlanConfirmed) entryPrice!!.let { String.format(Locale.US, "%.2f", it) } else "WAIT", "Only after final BUY / SELL confirmation and a valid stop")
            FactorRow("Stop Loss", if (tradePlanConfirmed) stopLoss!!.let { String.format(Locale.US, "%.2f", it) } else "—", if (tradePlanConfirmed) "Confirmed trade stop" else "Not active • appears after BUY / SELL confirmation")
            FactorRow("Targets", if (tradePlanConfirmed) listOf(target1!!, target2!!, target3!!).joinToString(" / ") { String.format(Locale.US, "%.2f", it) } else "—", if (tradePlanConfirmed) "T1 = 1R • T2 = 2R • T3 = 3R" else "Not active • appears after BUY / SELL confirmation")
            FactorRow("Entry mode", when {
                finalSignal == "WAIT" -> "WAIT"
                reversalChecksPass -> "REVERSAL ENTRY"
                continuationChecksPass -> "TREND CONTINUATION"
                else -> "WAIT"
            }, "Continuation follows trend pressure; reversal requires confirmed S/R break + eligible prior pressure")
            FactorRow("Reversal setup", reversalSetup.signal, reversalSetup.reason)
            FactorRow("Trade confirmation gate", when {
                rawSignal == "WAIT" -> "WEAK / INSUFFICIENT • WAIT"
                higherTimeframeConflict -> "HIGHER TIMEFRAME CONFLICT • WAIT"
                higherTimeframeUnconfirmed -> "HIGHER TIMEFRAME NOT CONFIRMED • WAIT"
                !directionChecksPass -> "FACTORS NOT ALIGNED / REVERSAL NOT CONFIRMED • WAIT"
                stopLoss == null -> "CONFIRMED STOP NOT AVAILABLE • WAIT"
                else -> "ALL CHECKS PASSED"
            }, "65%+ score + trend/pressure mode + momentum + relative volume + confirmed S/R + higher timeframe")
            FactorRow("Higher-timeframe filter", higherTimeframeReport?.trend ?: if (higherTimeframeRequired) "NOT CONFIRMED" else "NOT REQUIRED", "Opposite or unavailable higher timeframe blocks entry when a higher timeframe exists")
            Text(
                "Scoring note: Eight weighted factors are used: Trend 20%, Pressure 25%, Momentum 15%, Relative Volume 10%, S/R Structure 15%, Multi-Timeframe 5%, Liquidity Sweep 5%, ATR 5%. Scores are normalized over available data and are not win probabilities. ATR is a volatility filter, not a directional predictor. Reversal entries additionally require the existing closed-candle reversal setup, confirmed S/R breakout/breakdown, eligible prior-trend pressure, pattern volume confirmation, directional momentum/relative volume, higher-timeframe agreement, and a valid stop at the broken confirmed level. Missing external data is never invented. Existing trend/S-R engines are unchanged.",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF9AAAC2)
            )
    }
}

@Composable
private fun FactorRow(title: String, value: String, detail: String) {
    // Consistent MARKETPULSE navy/teal brand palette with subtle per-card variation.
    // The title-based selection stays stable during recomposition.
    val cardPalette = listOf(
        Color(0xFF142238),
        Color(0xFF17263A),
        Color(0xFF132B35),
        Color(0xFF1A253B),
        Color(0xFF162D3A),
        Color(0xFF19263A)
    )
    val paletteIndex = (title.hashCode().ushr(1) % cardPalette.size)
    val cardBackground = cardPalette[paletteIndex]
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = cardBackground),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = Color(0xFFE8EEF8))
            Text(value, style = MaterialTheme.typography.titleMedium, color = Color(0xFF55D6BE))
            Text(detail, style = MaterialTheme.typography.bodySmall, color = Color(0xFFAAB8CC))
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
                .background(Color(0xFF0B1220))
                .verticalScroll(rememberScrollState())
                .padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            TextButton(onClick = onBack) {
                Text("← MARKETPULSE AI पर वापस जाएँ", color = Color(0xFF55D6BE))
            }
            Text(
                "COINSWITCH",
                style = MaterialTheme.typography.headlineMedium,
                color = Color(0xFF55D6BE),
                fontWeight = FontWeight.Bold
            )
            Text(
                "भारत में Crypto शुरू करना चाहते हैं?",
                style = MaterialTheme.typography.titleLarge,
                color = Color.White,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                "CoinSwitch एक India-focused Crypto platform है। इसकी operator Bitcipher Labs LLP, FIU-IND में PMLA के तहत Reporting Entity के रूप में registered है। यहाँ KYC और लेन-देन की निगरानी से जुड़े नियम लागू होते हैं।",
                color = Color(0xFFD5DFEC)
            )
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF132D35)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("COINSWITCH के फायदे", color = Color(0xFF55D6BE), fontWeight = FontWeight.Bold)
                    Text("• भारतीय ग्राहकों के लिए Crypto platform और INR से जुड़ी सुविधाएँ।", color = Color(0xFFD5DFEC))
                    Text("• FIU-IND Reporting Entity registration और KYC/AML compliance framework।", color = Color(0xFFD5DFEC))
                    Text("• Crypto खरीदने-बेचने के लिए एक ही platform पर शुरुआत करने का विकल्प।", color = Color(0xFFD5DFEC))
                }
            }
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF18263A)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("CFD / FOREX BROKERS से अंतर", color = Color(0xFFFFC16B), fontWeight = FontWeight.Bold)
                    Text("Exness या XM जैसे platforms पर Forex/CFD products हो सकते हैं; CoinSwitch पर Crypto products मिलते हैं। दोनों एक जैसे नहीं हैं। भारत में Forex केवल RBI के नियमों के अनुसार authorised persons/ETPs या recognised exchanges के माध्यम से करें। किसी broker की स्थिति RBI की latest list में जाँचें।", color = Color(0xFFD5DFEC))
                    Text("अगर आपका उद्देश्य भारत में Crypto खरीदना-बेचना है, तो CoinSwitch एक विचार करने योग्य विकल्प है—Forex/CFD का विकल्प नहीं।", color = Color(0xFF55D6BE), fontWeight = FontWeight.SemiBold)
                }
            }
            Text(
                "जोखिम और नुकसान भी समझें: Crypto की कीमत बहुत तेजी से ऊपर-नीचे हो सकती है और आपका पूरा लगाया हुआ पैसा भी डूब सकता है। Trading fees और लागू tax भी देखें। FIU-IND registration का मतलब profit, zero risk या bank account कभी freeze न होने की guarantee नहीं है।",
                color = Color(0xFFFFC16B),
                style = MaterialTheme.typography.bodyMedium
            )
            Text(
                "हमारी सलाह: पहले platform की fees, terms और risks पढ़ें। केवल उतना ही पैसा लगाएँ जिसका नुकसान आप सह सकते हैं।",
                color = Color(0xFFD5DFEC)
            )
            Button(
                onClick = {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(COINSWITCH_URL)))
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF087F68),
                    contentColor = Color.White
                ),
                contentPadding = PaddingValues(vertical = 16.dp)
            ) {
                Text("COINSWITCH पर आगे बढ़ें", fontWeight = FontWeight.Bold)
            }
            Text("रेफरल कोड: ZUBQFCc", color = Color(0xFFAAB8CC), style = MaterialTheme.typography.bodySmall)
            Text(
                "Affiliate जानकारी: इस link से आप register करते हैं, तो AGLAYUG TECH को referral benefit मिल सकता है। Account बनाना, KYC approval, service availability और trading—ये सभी CoinSwitch की terms और आपकी eligibility पर निर्भर हैं।",
                color = Color(0xFFAAB8CC),
                style = MaterialTheme.typography.bodySmall
            )
            TextButton(onClick = onBack) { Text("Dashboard पर वापस जाएँ") }
        }
    }
}

@Composable
fun CandlestickChart(
    data: List<Candle>,
    livePrice: Double?,
    analysis: Step12Analysis,
    timeframe: String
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

        if (selectedIndex in data.indices) {
            val selectedCandle = data[selectedIndex]
            val candleColorName = if (selectedCandle.close >= selectedCandle.open) "GREEN" else "RED"
            val candleTimeText = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .format(java.util.Date(selectedCandle.time))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF172438))
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Text("CANDLE DETAILS • $timeframe", color = Color(0xFF55D6BE), style = MaterialTheme.typography.titleSmall)
                    Text("Time: $candleTimeText", color = Color(0xFFE8EEF8))
                    Text("Open: ${String.format(Locale.US, "%.8f", selectedCandle.open)}", color = Color(0xFFE8EEF8))
                    Text("High: ${String.format(Locale.US, "%.8f", selectedCandle.high)}", color = Color(0xFFE8EEF8))
                    Text("Low: ${String.format(Locale.US, "%.8f", selectedCandle.low)}", color = Color(0xFFE8EEF8))
                    Text("Close: ${String.format(Locale.US, "%.8f", selectedCandle.close)}", color = Color(0xFFE8EEF8))
                    Text(
                        "Color: $candleColorName" + if (selectedCandle.isClosed) " • CLOSED" else " • LIVE (NOT CLOSED)",
                        color = if (candleColorName == "GREEN") Color(0xFF55D6BE) else Color(0xFFF23645)
                    )
                }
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

            val candleMin = visibleCandles.minOf { it.low }
            val candleMax = visibleCandles.maxOf { it.high }
            val rawMin = candleMin
            val rawMax = candleMax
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
                                // Handle input in the Initial pass so the parent page's
                                // vertical scroll never gets first chance to consume a drag.
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                event.changes.forEach { change ->
                                    if (change.pressed && change.position != change.previousPosition) {
                                        change.consume()
                                    }
                                }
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
private fun PriceMovementChart(data: List<Candle>) {
    val background = Color(0xFF0E1726)
    val grid = Color(0xFF344054)
    val line = Color(0xFF55D6BE)
    Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = background)) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("PRICE MOVEMENT", color = Color(0xFFE8EEF8), style = MaterialTheme.typography.labelMedium)
            if (data.size < 2) {
                Box(Modifier.fillMaxWidth().height(220.dp), contentAlignment = Alignment.Center) {
                    Text("Waiting for price data…", color = Color(0xFF9AA9BF))
                }
            } else {
                val visible = data.takeLast(120)
                val low = visible.minOf { it.close }
                val high = visible.maxOf { it.close }
                val range = (high - low).coerceAtLeast(max(abs(high) * 0.000001, 0.0000001))
                Canvas(Modifier.fillMaxWidth().height(250.dp)) {
                    val left = 8.dp.toPx()
                    val right = size.width - 8.dp.toPx()
                    val top = 12.dp.toPx()
                    val bottom = size.height - 12.dp.toPx()
                    val width = right - left
                    val height = bottom - top
                    for (i in 0..4) {
                        val y = top + height * i / 4f
                        drawLine(grid, Offset(left, y), Offset(right, y), 1.dp.toPx())
                    }
                    val points = visible.mapIndexed { index, candle ->
                        Offset(left + index.toFloat() / (visible.size - 1).coerceAtLeast(1) * width,
                            bottom - ((candle.close - low) / range).toFloat() * height)
                    }
                    points.zipWithNext().forEach { (first, second) ->
                        drawLine(line, first, second, 2.dp.toPx())
                    }
                    points.lastOrNull()?.let { drawCircle(line, radius = 4.dp.toPx(), center = it) }
                }
                Text("Last closing prices", color = Color(0xFF9AA9BF), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

private data class ManualStructurePoint(
    val index: Double,
    val price: Double
)

private data class ManualStructureLine(
    val kind: String,
    val firstIndex: Double,
    val firstPrice: Double,
    val secondIndex: Double,
    val secondPrice: Double
)

private data class ManualPivotSelection(
    val index: Int,
    val price: Double,
    val isHigh: Boolean
)

/**
 * Connected structure chart. It uses only confirmed Support/Resistance points
 * already published by the independent Rule 1, Rule 2 and Rule 3 streams,
 * plus confirmed trend origins. No provisional candle pivots are created here.
 */
@Composable
private fun StructureLineChart(
    timeframe: String,
    data: List<Candle>,
    livePrice: Double?,
    analysis: Step12Analysis,
    rule3Swings: List<Rule3ConfirmedSwing>,
    selectedPivot: ManualPivotSelection?,
    onPivotSelected: (ManualPivotSelection?) -> Unit
) {
    val background = Color(0xFF0E1726)
    val grid = Color(0xFF344054)
    val supportColor = Color(0xFF55D6BE)
    val resistanceColor = Color(0xFFFFC16B)
    val structureColor = Color(0xFFB66BFF)
    // Independent pinch zoom and pan state for each timeframe's S/R structure chart.
    var horizontalZoom by remember(timeframe) { mutableStateOf(1f) }
    var verticalZoom by remember(timeframe) { mutableStateOf(1f) }
    var horizontalPanCandles by remember(timeframe) { mutableStateOf(0f) }
    // Pixel translation lets the user physically drag the plotted structure
    // left/right instead of merely selecting and refitting another candle window.
    var horizontalPanPixels by remember(timeframe) { mutableStateOf(0f) }
    var verticalPanFraction by remember(timeframe) { mutableStateOf(0f) }
    // Manual drawings are independent for each timeframe and never feed the trading engine.
    var drawingTool by remember(timeframe) { mutableStateOf("NONE") }
    val manualLevelPrice = selectedPivot?.price
    val manualLevelPivotIndex = selectedPivot?.index ?: -1
    val manualLevelIsHigh = selectedPivot?.isHigh
    var selectedManualLine by remember(timeframe) { mutableIntStateOf(-1) }
    var previewTrendStart by remember(timeframe) { mutableStateOf<ManualStructurePoint?>(null) }
    var previewTrendPoint by remember(timeframe) { mutableStateOf<ManualStructurePoint?>(null) }
    val manualLines = remember(timeframe) { mutableStateListOf<ManualStructureLine>() }
    data class SwingPoint(val index: Int, val price: Double, val high: Boolean)
    // The structure chart uses one canonical source of confirmed candle
    // pivots. Do not mix Rule 3 events or trend-origin markers into this
    // sequence: those are separate signals and can create duplicate or
    // out-of-order Support/Resistance dots.
    val rawPivots = MarketPulseStep12Engine.confirmedSwingsForChart(data)
        .filter { it.index in data.indices }
        .sortedWith(compareBy<Step12Swing> { it.index }.thenBy { if (it.high) 1 else 0 })

    // Keep the most extreme pivot when several consecutive pivots have the
    // same side. The displayed structure must alternate Low -> High -> Low
    // or High -> Low -> High, with each retained point connected in time.
    val alternatingPivots = mutableListOf<Step12Swing>()
    rawPivots.forEach { candidate ->
        val previous = alternatingPivots.lastOrNull()
        if (previous == null || previous.high != candidate.high) {
            alternatingPivots += candidate
        } else {
            val replace = if (candidate.high) {
                candidate.price > previous.price
            } else {
                candidate.price < previous.price
            }
            if (replace) alternatingPivots[alternatingPivots.lastIndex] = candidate
        }
    }
    // Default to 120 candles; pinch horizontally to widen/narrow the
    // visible candle window and drag to pan through loaded history.
    val visibleCount = (120f / horizontalZoom).toInt().coerceIn(12, data.size)
    val maxPan = (data.size - visibleCount).coerceAtLeast(0)
    val panOffset = horizontalPanCandles.toInt().coerceIn(0, maxPan)
    val visibleEndExclusive = (data.size - panOffset).coerceIn(visibleCount, data.size)
    val visibleStart = (visibleEndExclusive - visibleCount).coerceAtLeast(0)
    val visibleData = data.subList(visibleStart, visibleEndExclusive)
    val visiblePoints = alternatingPivots
        .filter { it.index in visibleStart until visibleEndExclusive }
        .map { SwingPoint(it.index, it.price, it.high) }

    Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = background)) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val trendName = when (analysis.trend.uppercase(Locale.US)) {
                "UPTREND" -> "UP TREND"
                "DOWNTREND" -> "DOWN TREND"
                else -> "TREND WAITING"
            }
            val trendColor = if (analysis.trend.equals("UPTREND", true)) supportColor else resistanceColor
            val originDescription = analysis.trendStartLevel?.let {
                "Origin: ${String.format(Locale.US, "%.2f", it)}"
            } ?: "Origin: waiting for confirmation"
            Text(
                "$trendName  •  $originDescription",
                color = trendColor,
                style = MaterialTheme.typography.labelMedium
            )
            Text("CONNECTED SWING STRUCTURE + SEPARATE HIGH/HIGH & LOW/LOW LINES", color = Color(0xFFE8EEF8), style = MaterialTheme.typography.labelMedium)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { drawingTool = if (drawingTool == "TREND") "NONE" else "TREND" },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF263448), contentColor = Color.White)
                    ) { Text("TREND LINE", color = Color.White, fontWeight = FontWeight.Bold) }
                    Button(
                        onClick = { drawingTool = if (drawingTool == "HORIZONTAL") "NONE" else "HORIZONTAL" },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF263448), contentColor = Color.White)
                    ) { Text("HORIZONTAL", color = Color.White, fontWeight = FontWeight.Bold) }
                }
                Button(
                    onClick = { drawingTool = if (drawingTool == "LEVEL") "NONE" else "LEVEL" },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (drawingTool == "LEVEL") Color(0xFF087F5B) else Color(0xFF174B62),
                        contentColor = Color.White
                    )
                ) { Text("SET PRICE LEVEL", color = Color.White, fontWeight = FontWeight.ExtraBold) }
            }
            if (manualLines.isNotEmpty() || manualLevelPrice != null) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                    if (manualLines.isNotEmpty()) {
                        Button(
                            onClick = {
                                manualLines.removeAt(manualLines.lastIndex)
                                selectedManualLine = -1
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF8A5A28),
                                contentColor = Color.White
                            ),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
                        ) { Text("DELETE LAST LINE", color = Color.White, fontWeight = FontWeight.Bold) }
                    }
                    if (manualLevelPrice != null) {
                        Button(
                            onClick = { onPivotSelected(null) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF8A5A28),
                                contentColor = Color.White
                            ),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
                        ) { Text("DELETE MARKER", color = Color.White, fontWeight = FontWeight.Bold) }
                    }
                    Button(
                        onClick = {
                            manualLines.clear()
                            onPivotSelected(null)
                            selectedManualLine = -1
                            previewTrendPoint = null
                            previewTrendStart = null
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFFB3263A),
                            contentColor = Color.White
                        ),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
                    ) { Text("CLEAR ALL", color = Color.White, fontWeight = FontWeight.Bold) }
                    }
                }
            }
            Text(
                if (drawingTool == "TREND") "Ek ungali se line ko drag karke banayein; end handles se angle/length aur beech se poori line adjust karein"
                else if (drawingTool == "HORIZONTAL") "Horizontal Line: jis price par line chahiye, chart par tap karein"
                else if (drawingTool == "LEVEL") "SET LEVEL: chart par tap karein; circle ka center exact price anchor hai. UPSIDE/DOWNSIDE se arrow direction chunein"
                else "Drawing ke liye upar se line tool chunein",
                color = Color(0xFF9AA9BF), style = MaterialTheme.typography.labelSmall
            )
            if (visibleData.size < 2) {
                Box(Modifier.fillMaxWidth().height(220.dp), contentAlignment = Alignment.Center) {
                    Text("Waiting for price data…", color = Color(0xFF9AA9BF))
                }
            } else if (visiblePoints.size < 2) {
                Box(Modifier.fillMaxWidth().height(220.dp), contentAlignment = Alignment.Center) {
                    Text("Waiting for two alternating confirmed High/Low points…", color = Color(0xFF9AA9BF))
                }
            } else {
                val currentMarketPrice = livePrice ?: data.lastOrNull()?.close
                // Scale the structure by its own confirmed pivot levels, not by
                // every candle wick in the entire loaded history. Otherwise one
                // distant historical extreme compresses all recent pivots into
                // a thin horizontal strip. Include live price for the moving tip.
                // Include every visible candle wick in the vertical price scale.
                // Pivot-only scaling distorted the price mapped from a manual tap.
                val structurePrices = visiblePoints.map { it.price } +
                    visibleData.flatMap { listOf(it.high, it.low) } +
                    listOfNotNull(currentMarketPrice) +
                    listOfNotNull(analysis.trendStartLevel)
                val low = structurePrices.minOrNull() ?: visibleData.minOf { it.low }
                val high = structurePrices.maxOrNull() ?: visibleData.maxOf { it.high }
                val baseRange = (high - low).coerceAtLeast(max(abs(high) * 0.000001, 0.0000001))
                val paddedBaseRange = baseRange * 1.24
                val zoomedRange = paddedBaseRange / verticalZoom.coerceIn(1f, 8f)
                val verticalCenter = (high + low) / 2.0 + verticalPanFraction * paddedBaseRange
                val chartLow = verticalCenter - zoomedRange / 2.0
                val chartHigh = verticalCenter + zoomedRange / 2.0
                val range = (chartHigh - chartLow).coerceAtLeast(max(abs(chartHigh) * 0.000001, 0.0000001))

                // Two-finger pinch: horizontal spread changes candle count;
                // vertical spread changes price scale. Translating fingers pans.
                Canvas(
                    Modifier.fillMaxWidth().height(250.dp).pointerInput(data.size, drawingTool, manualLines.size, horizontalPanPixels, verticalPanFraction, horizontalZoom, verticalZoom) {
                        awaitEachGesture {
                            val firstDown = awaitFirstDown(
                                requireUnconsumed = false,
                                pass = PointerEventPass.Initial
                            )
                            // Claim the gesture at the chart before LazyColumn's
                            // scroll handler receives it. This keeps the app page still.
                            firstDown.consume()
                            val drawStart = firstDown.position
                            var drawEnd = drawStart
                            if (drawingTool == "TREND") {
                                val l0 = 8.dp.toPx()
                                val b0 = size.height - 12.dp.toPx()
                                val w0 = (size.width - 16.dp.toPx()).coerceAtLeast(1f)
                                val h0 = (size.height - 24.dp.toPx()).coerceAtLeast(1f)
                                previewTrendStart = ManualStructurePoint(
                                    visibleStart.toDouble() +
                                        ((drawStart.x - l0 - horizontalPanPixels) / w0).coerceIn(0f,1f).toDouble() *
                                        (visibleData.size - 1).coerceAtLeast(1).toDouble(),
                                    chartLow + ((b0-drawStart.y)/h0).coerceIn(0f,1f).toDouble()*range
                                )
                            }
                            var editingLineIndex = -1
                            var editingFirstEndpoint = false
                            var editingWholeLine = false
                            if (drawingTool == "TREND") {
                                val l = 8.dp.toPx()
                                val r = size.width - 8.dp.toPx()
                                val t = 12.dp.toPx()
                                val b = size.height - 12.dp.toPx()
                                val w = (r - l).coerceAtLeast(1f)
                                val h = (b - t).coerceAtLeast(1f)
                                fun screenPoint(index: Double, price: Double) = Offset(
                                    l + ((index - visibleStart) / (visibleData.size - 1).coerceAtLeast(1)).toFloat() * w + horizontalPanPixels,
                                    b - ((price - chartLow) / range).toFloat() * h
                                )
                                var nearest = Float.MAX_VALUE
                                manualLines.forEachIndexed { i, line ->
                                    if (line.kind == "TREND") {
                                        val p1 = screenPoint(line.firstIndex, line.firstPrice)
                                        val p2 = screenPoint(line.secondIndex, line.secondPrice)
                                        val d1 = (p1 - drawStart).getDistance()
                                        val d2 = (p2 - drawStart).getDistance()
                                        val segment = p2 - p1
                                        val len2 = segment.x * segment.x + segment.y * segment.y
                                        val projection = if (len2 < 0.001f) 0f else
                                            (((drawStart.x-p1.x)*segment.x+(drawStart.y-p1.y)*segment.y)/len2).coerceIn(0f,1f)
                                        val nearestOnLine = Offset(p1.x+projection*segment.x,p1.y+projection*segment.y)
                                        val bodyDistance = (nearestOnLine-drawStart).getDistance()
                                        if (d1 < nearest && d1 <= 30.dp.toPx()) {
                                            nearest=d1; editingLineIndex=i; editingFirstEndpoint=true
                                        }
                                        if (d2 < nearest && d2 <= 30.dp.toPx()) {
                                            nearest=d2; editingLineIndex=i; editingFirstEndpoint=false
                                        }
                                        if (bodyDistance < nearest && bodyDistance <= 20.dp.toPx()) {
                                            nearest=bodyDistance; editingLineIndex=i; editingWholeLine=true
                                        }
                                    }
                                }
                            }
                            var previousXDistance = 0f
                            var previousYDistance = 0f
                            var previousCentroid = Offset.Zero
                            var previousSingleX: Float? = null
                            var previousSingleY: Float? = null
                            var hasPreviousPair = false
                            do {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                // Consume every pointer movement in Initial pass so
                                // the parent LazyColumn cannot scroll with this drag.
                                event.changes.forEach { change ->
                                    if (change.pressed) change.consume()
                                }
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.size >= 2) {
                                    val p1 = pressed[0].position
                                    val p2 = pressed[1].position
                                    val xDistance = kotlin.math.abs(p1.x - p2.x).coerceAtLeast(1f)
                                    val yDistance = kotlin.math.abs(p1.y - p2.y).coerceAtLeast(1f)
                                    val centroid = Offset((p1.x + p2.x) / 2f, (p1.y + p2.y) / 2f)
                                    if (hasPreviousPair) {
                                        val xFactor = (xDistance / previousXDistance).coerceIn(0.80f, 1.25f)
                                        horizontalZoom = (horizontalZoom * xFactor).coerceIn(0.5f, 8f)
                                        val yFactor = (yDistance / previousYDistance).coerceIn(0.80f, 1.25f)
                                        verticalZoom = (verticalZoom * yFactor).coerceIn(0.5f, 8f)
                                        horizontalPanPixels = (horizontalPanPixels +
                                            (centroid.x - previousCentroid.x))
                                            .coerceIn(-size.width * 2f, size.width * 2f)
                                        verticalPanFraction = (verticalPanFraction +
                                            (centroid.y - previousCentroid.y) / size.height * 1.5f)
                                            .coerceIn(-2f, 2f)
                                    }
                                    previousXDistance = xDistance
                                    previousYDistance = yDistance
                                    previousCentroid = centroid
                                    previousSingleX = null
                                    previousSingleY = null
                                    hasPreviousPair = true
                                } else if (pressed.size == 1) {
                                    val currentPosition = pressed.first().position
                                    // In drawing mode, a one-finger gesture is reserved
                                    // for placing an anchor; it must not pan the chart.
                                    if (drawingTool != "NONE") {
                                        drawEnd = currentPosition
                                        if (editingLineIndex < 0 && drawingTool == "TREND") {
                                            val l = 8.dp.toPx()
                                            val b = size.height - 12.dp.toPx()
                                            val w = (size.width - 16.dp.toPx()).coerceAtLeast(1f)
                                            val h = (size.height - 24.dp.toPx()).coerceAtLeast(1f)
                                            val idx = visibleStart.toDouble() +
                                                ((currentPosition.x - l - horizontalPanPixels) / w).coerceIn(0f, 1f).toDouble() *
                                                (visibleData.size - 1).coerceAtLeast(1).toDouble()
                                            val price = chartLow +
                                                ((b - currentPosition.y) / h).coerceIn(0f, 1f).toDouble() * range
                                            previewTrendPoint = ManualStructurePoint(idx, price)
                                        }
                                        if (editingLineIndex >= 0) {
                                            val l = 8.dp.toPx()
                                            val r = size.width - 8.dp.toPx()
                                            val t = 12.dp.toPx()
                                            val b = size.height - 12.dp.toPx()
                                            val w = (r - l).coerceAtLeast(1f)
                                            val h = (b - t).coerceAtLeast(1f)
                                            val index = visibleStart.toDouble() +
                                                ((currentPosition.x - l - horizontalPanPixels) / w)
                                                    .coerceIn(0f, 1f).toDouble() *
                                                (visibleData.size - 1).coerceAtLeast(1).toDouble()
                                            val price = chartLow +
                                                ((b - currentPosition.y) / h).coerceIn(0f, 1f).toDouble() * range
                                            val line = manualLines[editingLineIndex]
                                            if (editingWholeLine) {
                                                val startIndex = visibleStart.toDouble() +
                                                    ((drawStart.x-l-horizontalPanPixels)/w).coerceIn(0f,1f).toDouble() *
                                                    (visibleData.size-1).coerceAtLeast(1).toDouble()
                                                val startPrice = chartLow + ((b-drawStart.y)/h).coerceIn(0f,1f).toDouble()*range
                                                val dx=index-startIndex
                                                val dy=price-startPrice
                                                manualLines[editingLineIndex]=line.copy(
                                                    firstIndex=line.firstIndex+dx, secondIndex=line.secondIndex+dx,
                                                    firstPrice=line.firstPrice+dy, secondPrice=line.secondPrice+dy
                                                )
                                            } else if (editingFirstEndpoint) {
                                                manualLines[editingLineIndex]=line.copy(firstIndex=index,firstPrice=price)
                                            } else {
                                                manualLines[editingLineIndex]=line.copy(secondIndex=index,secondPrice=price)
                                            }
                                        }
                                        previousSingleX = currentPosition.x
                                        previousSingleY = currentPosition.y
                                        continue
                                    }
                                    val previousX = previousSingleX
                                    val previousY = previousSingleY
                                    if (previousX != null) {
                                        // Horizontal one-finger drag pans the timeline.
                                        horizontalPanPixels = (horizontalPanPixels +
                                            (currentPosition.x - previousX))
                                            .coerceIn(-size.width * 2f, size.width * 2f)
                                    }
                                    if (previousY != null) {
                                        // Vertical one-finger drag moves all plotted prices
                                        // up/down with the finger without changing scale.
                                        verticalPanFraction = (verticalPanFraction +
                                            (currentPosition.y - previousY) / size.height)
                                            .coerceIn(-1.5f, 1.5f)
                                    }
                                    previousSingleX = currentPosition.x
                                    previousSingleY = currentPosition.y
                                    hasPreviousPair = false
                                } else {
                                    previousSingleX = null
                                    previousSingleY = null
                                    hasPreviousPair = false
                                }
                            } while (event.changes.any { it.pressed })
                            if (drawingTool != "NONE") {
                                val leftPx = 8.dp.toPx()
                                val rightPx = size.width - 8.dp.toPx()
                                val topPx = 12.dp.toPx()
                                val bottomPx = size.height - 12.dp.toPx()
                                val plotWidth = (rightPx - leftPx).coerceAtLeast(1f)
                                val plotHeight = (bottomPx - topPx).coerceAtLeast(1f)
                                fun indexAt(position: Offset): Double =
                                    visibleStart.toDouble() +
                                        ((position.x - leftPx - horizontalPanPixels) / plotWidth)
                                            .coerceIn(0f, 1f).toDouble() *
                                        (visibleData.size - 1).coerceAtLeast(1).toDouble()
                                fun priceAt(position: Offset): Double =
                                    chartLow + ((bottomPx - position.y) / plotHeight)
                                        .coerceIn(0f, 1f).toDouble() * range
                                if (editingLineIndex >= 0) {
                                    // A tap on an existing trend line selects it; a drag
                                    // edits the same line. Keep the selection after release
                                    // so its handles remain available for the next adjustment.
                                    selectedManualLine = editingLineIndex
                                } else {
                                    val firstIndex = indexAt(drawStart)
                                    val firstPrice = priceAt(drawStart)
                                    val secondIndex = indexAt(drawEnd)
                                    val secondPrice = priceAt(drawEnd)
                                    if (drawingTool == "LEVEL") {
                                        // Set Level snaps ONLY to an actual confirmed support/resistance pivot.
                                        // A free tap between pivots must not create a false anchor.
                                        val tappedPivot = visiblePoints.map { pivot ->
                                            val x = leftPx + ((pivot.index - visibleStart).toFloat() /
                                                (visibleData.size - 1).coerceAtLeast(1)) * plotWidth + horizontalPanPixels
                                            val y = bottomPx - ((pivot.price - chartLow) / range).toFloat() * plotHeight
                                            val dx = x - drawStart.x
                                            val dy = y - drawStart.y
                                            pivot to kotlin.math.sqrt(dx * dx + dy * dy)
                                        }.minByOrNull { it.second }
                                            ?.takeIf { it.second <= 30.dp.toPx() }?.first
                                        if (tappedPivot != null) {
                                            onPivotSelected(ManualPivotSelection(tappedPivot.index, tappedPivot.price, tappedPivot.high))
                                            selectedManualLine = -1
                                        }
                                    } else if (drawingTool == "HORIZONTAL") {
                                        manualLines += ManualStructureLine("HORIZONTAL", firstIndex, firstPrice, firstIndex, firstPrice)
                                    } else if (kotlin.math.abs(secondIndex-firstIndex)>=0.25 ||
                                        kotlin.math.abs(secondPrice-firstPrice)>0.000001) {
                                        manualLines += ManualStructureLine("TREND", firstIndex, firstPrice, secondIndex, secondPrice)
                                        selectedManualLine = manualLines.lastIndex
                                    }
                                }
                                previewTrendPoint = null
                                previewTrendStart = null
                            }
                        }
                    }
                ) {
                    val left = 8.dp.toPx()
                    val right = size.width - 8.dp.toPx()
                    val top = 12.dp.toPx()
                    val bottom = size.height - 12.dp.toPx()
                    val width = right - left
                    val height = bottom - top
                    for (i in 0..4) {
                        val y = top + height * i / 4f
                        drawLine(grid, Offset(left, y), Offset(right, y), 1.dp.toPx())
                    }
                    fun point(swing: SwingPoint): Offset {
                        val xFraction = (swing.index - visibleStart).toFloat() /
                            (visibleData.size - 1).coerceAtLeast(1)
                        val yFraction = ((swing.price - chartLow) / range).toFloat()
                        // Do not clamp off-screen prices to the chart border.
                        // Clamping makes every pivot outside the viewport pile up
                        // along the top/bottom edge during vertical panning.
                        return Offset(
                            left + xFraction * width + horizontalPanPixels,
                            bottom - yFraction * height
                        )
                    }
                    // User-drawn lines are rendered in price/time coordinates, so they
                    // stay attached to their chart points while zooming and panning.
                    fun manualPoint(index: Double, price: Double): Offset {
                        val xFraction = (index - visibleStart) / (visibleData.size - 1).coerceAtLeast(1)
                        val yFraction = (price - chartLow) / range
                        return Offset(
                            left + xFraction.toFloat() * width + horizontalPanPixels,
                            bottom - yFraction.toFloat() * height
                        )
                    }
                    if (drawingTool == "TREND" && previewTrendStart != null && previewTrendPoint != null) {
                        val p1 = manualPoint(previewTrendStart!!.index, previewTrendStart!!.price)
                        val p2 = manualPoint(previewTrendPoint!!.index, previewTrendPoint!!.price)
                        drawLine(Color(0xFFB66BFF), p1, p2, 2.dp.toPx())
                        drawCircle(Color.White, 7.dp.toPx(), p1)
                        drawCircle(Color(0xFFB66BFF), 4.dp.toPx(), p1)
                        drawCircle(Color.White, 7.dp.toPx(), p2)
                        drawCircle(Color(0xFFB66BFF), 4.dp.toPx(), p2)
                    }
                    manualLevelPrice?.let { level ->
                        val pivotIndex = manualLevelPivotIndex
                        val markerPoint = if (pivotIndex >= 0) manualPoint(pivotIndex.toDouble(), level) else null
                        markerPoint?.let { center ->
                            // Support Low = green upward marker; Resistance High = red downward marker.
                            val isSupportPivot = manualLevelIsHigh == false
                            val arrowColor = if (isSupportPivot) Color(0xFF18C98B) else Color(0xFFFF5364)
                            // Only one directional arrow is drawn at the selected confirmed pivot.
                            val direction = if (isSupportPivot) -1f else 1f
                            val shaft = 13.dp.toPx()
                            val wing = 7.dp.toPx()
                            val stroke = 3.5.dp.toPx()
                            val tip = Offset(center.x, center.y + direction * shaft)
                            val tail = Offset(center.x, center.y - direction * shaft)
                            drawLine(arrowColor, tail, tip, stroke)
                            drawLine(arrowColor, tip, Offset(tip.x - wing, tip.y - direction * wing), stroke)
                            drawLine(arrowColor, tip, Offset(tip.x + wing, tip.y - direction * wing), stroke)
                        }
                    }
                    manualLines.forEachIndexed { lineIndex, line ->
                        val first = manualPoint(line.firstIndex, line.firstPrice)
                        val anchorSecond = manualPoint(line.secondIndex, line.secondPrice)
                        val rayEnd = if (line.kind == "HORIZONTAL") {
                            Offset(right + horizontalPanPixels, first.y)
                        } else {
                            val dx=line.secondIndex-line.firstIndex
                            val dy=line.secondPrice-line.firstPrice
                            val endIndex=visibleEndExclusive-1.0
                            val extendedPrice=if(kotlin.math.abs(dx)<0.000001) line.secondPrice
                                else line.firstPrice+dy/dx*(endIndex-line.firstIndex)
                            manualPoint(endIndex,extendedPrice)
                        }
                        val color=if(line.kind=="HORIZONTAL") Color(0xFFFFC16B) else Color(0xFFB66BFF)
                        drawLine(color,first,rayEnd,2.dp.toPx())
                        if(line.kind=="TREND" && (drawingTool=="TREND" || selectedManualLine==lineIndex)){
                            drawCircle(Color.White,8.dp.toPx(),first)
                            drawCircle(color,5.dp.toPx(),first)
                            drawCircle(Color.White,8.dp.toPx(),anchorSecond)
                            drawCircle(color,5.dp.toPx(),anchorSecond)
                        }
                    }
                    // Keep the original purple zigzag connecting alternating confirmed highs and lows.
                    visiblePoints.zipWithNext().forEach { (first, second) ->
                        drawLine(structureColor, point(first), point(second), 3.dp.toPx())
                    }
                    // Also draw independent, thin guides: resistance high-to-high and support low-to-low.
                    // These additional guides do not replace the original connected swing structure.
                    visiblePoints.filter { it.high }.zipWithNext().forEach { (first, second) ->
                        drawLine(resistanceColor, point(first), point(second), 1.5.dp.toPx())
                    }
                    visiblePoints.filter { !it.high }.zipWithNext().forEach { (first, second) ->
                        drawLine(supportColor, point(first), point(second), 1.5.dp.toPx())
                    }
                    visiblePoints.forEach { swing ->
                        drawCircle(
                            if (swing.high) resistanceColor else supportColor,
                            radius = 3.dp.toPx(),
                            center = point(swing)
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text("● RESISTANCE (High)", color = resistanceColor, style = MaterialTheme.typography.labelSmall)
                    Text("● SUPPORT (Low)", color = supportColor, style = MaterialTheme.typography.labelSmall)
                }
                Text(
                    "Recent 120 candles • Confirmed High/Low pivots + live price extension",
                    color = Color(0xFF9AA9BF),
                    style = MaterialTheme.typography.labelSmall
                )
                if (selectedPivot == null) {
                    Text("SET LEVEL चुनें और किसी CONFIRMED SUPPORT (LOW) या RESISTANCE (HIGH) बिंदु को टैप करें। नीचे Dashboard उसी Pivot से सभी Pressure की गणना करेगा.",
                        color = Color(0xFF9AA9BF), style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
private fun TrendPressurePanel(
    report: Step12Analysis,
    timeframe: String,
    candles: List<Candle>,
    positionState: PositionEngineState,
    selectedPivot: ManualPivotSelection?
) {
    val accent = Color(0xFF55D6BE)
    val muted = Color(0xFF9FB0C8)
    val panel = Color(0xFF111827)

    // Closed-candle counts remain confirmed historical counts.
    val activeTrendCandles = remember(selectedPivot, candles) {
        val start = selectedPivot?.index?.coerceIn(0, candles.size) ?: candles.size
        candles.drop(start).filter { it.isClosed }
    }
    val totalTrendCandles = activeTrendCandles.size
    val greenCandles = activeTrendCandles.count { it.close > it.open }
    val redCandles = activeTrendCandles.count { it.close < it.open }
    val dojiCandles = activeTrendCandles.count { it.close == it.open }

    // Pressure display includes the currently forming candle as well as all
    // closed candles from the active trend origin. Binance kline updates refresh
    // its OHLC values while the candle is live, so these cards update intrabar.
    val liveTrendCandles = remember(selectedPivot, candles) {
        val start = selectedPivot?.index?.coerceIn(0, candles.size) ?: candles.size
        candles.drop(start).distinctBy { it.time }.sortedBy { it.time }
    }
    fun pressureFor(group: List<Candle>): Pair<Double, Double> {
        var buy = 0.0
        var sell = 0.0
        var count = 0
        group.forEach { candle ->
            val range = (candle.high - candle.low).coerceAtLeast(0.0)
            if (range <= 0.0 || candle.close == candle.open) return@forEach
            val body = abs(candle.close - candle.open)
            val upperWick = (candle.high - max(candle.open, candle.close)).coerceAtLeast(0.0)
            val lowerWick = (min(candle.open, candle.close) - candle.low).coerceAtLeast(0.0)
            val green = candle.close > candle.open
            val buyers = if (green) body + lowerWick else lowerWick
            val sellers = if (green) upperWick else body + upperWick
            buy += buyers / range * 100.0
            sell += sellers / range * 100.0
            count++
        }
        return if (count == 0) 0.0 to 0.0 else (buy / count) to (sell / count)
    }
    val liveGreenCandles = liveTrendCandles.filter { it.close > it.open }
    val liveRedCandles = liveTrendCandles.filter { it.close < it.open }
    val liveGreenPressure = pressureFor(liveGreenCandles)
    val liveRedPressure = pressureFor(liveRedCandles)
    val liveOverallPressure = pressureFor(liveTrendCandles.filter { it.close != it.open })
    val liveCandleInProgress = liveTrendCandles.lastOrNull()?.takeIf { !it.isClosed }

    val tradeSetup = remember(report, candles) {
        MarketPulseTradeSetupEngine.evaluate(candles, report)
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
                    Text("PIVOT-BASED ANALYSIS • $timeframe", color = accent, style = MaterialTheme.typography.labelSmall)
                    if (selectedPivot == null) {
                        Text("Select a confirmed Support (Low) or Resistance (High) marker on the chart.", color = muted)
                    } else {
                        Text(
                            "Connected: ${if (selectedPivot.isHigh) "RESISTANCE HIGH" else "SUPPORT LOW"} • Price: ${price(selectedPivot.price)}",
                            color = Color.White
                        )
                        Text(
                            if (selectedPivot.isHigh) "DOWNTREND • RED CANDLES are counted separately from GREEN"
                            else "UPTREND • GREEN CANDLES are counted separately from RED",
                            color = muted
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column {
                            Text("PIVOT PRICE", color = muted, style = MaterialTheme.typography.labelSmall)
                            Text(price(selectedPivot?.price), color = Color.White, style = MaterialTheme.typography.titleMedium)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("CLOSED CANDLES FROM PIVOT", color = muted, style = MaterialTheme.typography.labelSmall)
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
                    border = androidx.compose.foundation.BorderStroke(1.dp, titleColor.copy(alpha = 0.55f)),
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

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("LIVE CANDLE PRESSURE", color = accent, style = MaterialTheme.typography.titleSmall)
                Text(
                    if (liveCandleInProgress != null) "● LIVE" else "● CLOSED",
                    color = if (liveCandleInProgress != null) accent else muted,
                    style = MaterialTheme.typography.labelSmall
                )
            }
            PressurePair("GREEN CANDLES • BUY / SELL", liveGreenPressure.first, liveGreenPressure.second, accent)
            PressurePair("RED CANDLES • BUY / SELL", liveRedPressure.first, liveRedPressure.second, Color(0xFFFF7185))

            Text("OVERALL PRESSURE • GREEN + RED", color = accent, style = MaterialTheme.typography.titleSmall)
            Card(
                colors = CardDefaults.cardColors(containerColor = panel),
                border = androidx.compose.foundation.BorderStroke(1.dp, accent.copy(alpha = 0.65f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Total Buying Pressure", color = accent)
                        Text(pct(liveOverallPressure.first), color = Color.White)
                    }
                    LinearProgressIndicator(
                        progress = { (liveOverallPressure.first / 100.0).toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = accent,
                        trackColor = Color(0xFF263548)
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Total Selling Pressure", color = Color(0xFFFF7185))
                        Text(pct(liveOverallPressure.second), color = Color.White)
                    }
                    LinearProgressIndicator(
                        progress = { (liveOverallPressure.second / 100.0).toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = Color(0xFFFF7185),
                        trackColor = Color(0xFF263548)
                    )
                    Text(
                        "BUY + SELL = ${(liveOverallPressure.first + liveOverallPressure.second).roundToInt()}% • " +
                            (if (liveOverallPressure.first > liveOverallPressure.second) "BUYERS"
                            else if (liveOverallPressure.second > liveOverallPressure.first) "SELLERS" else "BALANCED"),
                        color = Color.White,
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "Live strength: ${classifyPressure(liveOverallPressure.first).displayName()} BUY / " +
                            "${classifyPressure(liveOverallPressure.second).displayName()} SELL",
                        color = muted,
                        style = MaterialTheme.typography.bodySmall
                    )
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
                "Pressure: 0–59% Weak • 60–79% Medium • 80–100% Strong",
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
}// Affiliate disclosure: same-width duplicated segments for smooth continuous motion.
                    val affiliateDisclosure =
                        "Affiliate disclosure: If you register through this link, AGLAYUG TECH may receive a referral benefit.     •     "
                    var affiliateSegmentWidthPx by remember { mutableIntStateOf(0) }
                    val affiliateOffset = remember { androidx.compose.animation.core.Animatable(0f) }
                    LaunchedEffect(affiliateSegmentWidthPx) {
                        if (affiliateSegmentWidthPx > 0) {
                            affiliateOffset.snapTo(-affiliateSegmentWidthPx.toFloat())
                            while (true) {
                                affiliateOffset.animateTo(
                                    targetValue = 0f,
                                    animationSpec = tween(
                                        durationMillis = (affiliateSegmentWidthPx * 9).coerceAtLeast(7000),
                                        easing = LinearEasing
                                    )
                                )
                                affiliateOffset.snapTo(-affiliateSegmentWidthPx.toFloat())
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(20.dp)
                            .clip(RoundedCornerShape(4.dp)),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        Row(
                            modifier = Modifier.offset {
                                androidx.compose.ui.unit.IntOffset(affiliateOffset.value.roundToInt(), 0)
                            },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            repeat(2) {
                                Text(
                                    affiliateDisclosure,
                                    modifier = Modifier.then(
                                        if (it == 0) Modifier.onSizeChanged {
                                            affiliateSegmentWidthPx = it.width
                                        } else Modifier
                                    ),
                                    color = Color(0xFF9AAAC2),
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }

                item {
                    Text("CRYPTO MARKET", style = MaterialTheme.typography.titleMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("BTCUSDT", "ETHUSDT", "SOLUSDT", "BNBUSDT").forEach { selectedSymbol ->
                            val coinColors = when (selectedSymbol) {
                                "BTCUSDT" -> Triple(Color(0xFFF7931A), Color(0xFF4A2D12), Color.White)
                                "ETHUSDT" -> Triple(Color(0xFF627EEA), Color(0xFF202D58), Color.White)
                                "SOLUSDT" -> Triple(Color(0xFF9945FF), Color(0xFF35204F), Color.White)
                                else -> Triple(Color(0xFFF0B90B), Color(0xFF493B12), Color.White)
                            }
                            FilterChip(
                                selected = symbol == selectedSymbol,
                                onClick = {
                                    activeFeedKey = "$selectedSymbol|$tf"
                                    symbol = selectedSymbol
                                    price = null
                                },
                                label = { Text(selectedSymbol.removeSuffix("USDT"), fontWeight = FontWeight.Bold) },
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = coinColors.second,
                                    selectedContainerColor = coinColors.first,
                                    labelColor = coinColors.third,
                                    selectedLabelColor = Color(0xFF101828)
                                )
                            )
                        }
                    }

                    Text(
                        "Live Price: " +
                            (price?.let {
                                String.format(Locale.US, "%,.2f USDT", it)
                            } ?: "—")
                    )
                    error?.let {
                        Text("History error: $it", color = Color(0xFFFF7185))
                    }
                }

                item {
                    Text("Timeframe")
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf("1m", "5m", "15m", "1h").forEach { value ->
                            val tfColors = when (value) {
                                "1m" -> Triple(Color(0xFF087F68), Color(0xFF123D38), Color.White)
                                "5m" -> Triple(Color(0xFF2563EB), Color(0xFF172F58), Color.White)
                                "15m" -> Triple(Color(0xFF9333EA), Color(0xFF38204F), Color.White)
                                else -> Triple(Color(0xFFD97706), Color(0xFF4A3017), Color.White)
                            }
                            FilterChip(
                                selected = tf == value,
                                onClick = {
                                    activeFeedKey = "$symbol|$value"
                                    tf = value
                                },
                                label = { Text(value, fontWeight = FontWeight.Bold) },
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = tfColors.second,
                                    selectedContainerColor = tfColors.first,
                                    labelColor = tfColors.third,
                                    selectedLabelColor = Color.White
                                )
                            )
                        }
                    }
                }

                item {
                    Text(
                        "LIVE STRUCTURE LINE CHART • $tf",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color(0xFF55D6BE)
                    )
                    PriceMovementChart(data = candles)
                }

                item {
                    Text(
                        "SUPPORT–RESISTANCE STRUCTURE • $tf",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color(0xFF7AA7FF)
                    )
                    StructureLineChart(
                        timeframe = tf,
                        data = candles,
                        livePrice = price,
                        analysis = effectiveReport,
                        rule3Swings = rule3Swings,
                        selectedPivot = manualPivotSelections[activePivotKey],
                        onPivotSelected = { selection ->
                            if (selection == null) manualPivotSelections.remove(activePivotKey)
                            else manualPivotSelections[activePivotKey] = selection
                        }
                    )
                }

                item {
                    Text(
                        "Live Candlestick Chart • $tf",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color(0xFF55D6BE)
                    )
                    CandlestickChart(
                        data = candles,
                        livePrice = price,
                        analysis = effectiveReport,
                        timeframe = tf
                    )
                }

                item {
                    TrendPressurePanel(
                        report = effectiveReport,
                        timeframe = tf,
                        candles = candles,
                        positionState = positionStates[positionKey] ?: PositionEngineState(),
                        selectedPivot = manualPivotSelections[activePivotKey]
                    )
                }

                item {
                    HorizontalDivider(color = Color(0xFF334155), thickness = 1.dp)
                    Text("MULTI-FACTOR AI ANALYSIS • $tf", style = MaterialTheme.typography.titleLarge, color = Color(0xFF55D6BE))
                    MultiFactorAnalysisPage(
                        initialSymbol = symbol,
                        initialTimeframe = tf,
                        selectedPivot = manualPivotSelections[activePivotKey]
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
private fun MultiFactorAnalysisPage(
    initialSymbol: String,
    initialTimeframe: String,
    selectedPivot: ManualPivotSelection?
) {
    // This page is intentionally isolated from the locked trend/S-R engines.
    // It reads the same public market feed but does not place or execute orders.
    val feed = remember { PublicMarketFeed() }
    var symbol by remember { mutableStateOf(initialSymbol) }
    var timeframe by remember { mutableStateOf(initialTimeframe) }
    var price by remember { mutableStateOf<Double?>(null) }
    var candles by remember { mutableStateOf<List<Candle>>(emptyList()) }
    val pageCandleCache = remember { mutableStateMapOf<String, List<Candle>>() }
    var feedStatus by remember { mutableStateOf("Connecting…") }
    var higherTimeframeReport by remember { mutableStateOf<Step12Analysis?>(null) }
    var higherTimeframeName by remember { mutableStateOf<String?>(null) }

    DisposableEffect(symbol, timeframe) {
        val feedKey = "$symbol|$timeframe"
        feed.connect(
            symbol = symbol,
            timeframe = timeframe,
            onPrice = { price = it },
            onCandle = { incoming ->
                val updated = mergeCandleLists(pageCandleCache[feedKey].orEmpty(), listOf(incoming))
                pageCandleCache[feedKey] = updated
                candles = updated
            },
            onStatus = { feedStatus = it },
            onLiveCandlePrice = { _, _, _, _, _ -> }
        )
        onDispose { feed.close() }
    }
    LaunchedEffect(symbol, timeframe) {
        val feedKey = "$symbol|$timeframe"
        candles = pageCandleCache[feedKey].orEmpty()
        higherTimeframeReport = null
        higherTimeframeName = when (timeframe) {
            "1m" -> "5m"
            "5m" -> "15m"
            "15m" -> "1h"
            else -> null
        }
        runCatching { feed.candles(symbol, timeframe) }
            .onSuccess { history ->
                val merged = mergeCandleLists(history, pageCandleCache[feedKey].orEmpty())
                pageCandleCache[feedKey] = merged
                candles = merged
            }
            .onFailure { feedStatus = "History unavailable: ${it.message ?: "error"}" }
        val higherTf = higherTimeframeName
        if (higherTf != null) {
            runCatching { feed.candles(symbol, higherTf) }
                .onSuccess { history ->
                    val higherClosed = history.filter { it.isClosed }
                    if (higherClosed.size >= 10) {
                        higherTimeframeReport = MarketPulseStep12Engine.analyze(higherClosed)
                    }
                }
        }
    }

    val allClosed = candles.filter { it.isClosed }
    // Multi-factor analysis is scoped to the exact Support/Resistance pivot
    // selected on the dashboard. Without a pivot, do not silently analyze
    // the whole chart as if it were the selected trade.
    val pivotStartIndex = selectedPivot?.index?.coerceIn(0, allClosed.size)
    val closed = if (pivotStartIndex != null) allClosed.drop(pivotStartIndex) else emptyList()
    val report = remember(closed) { MarketPulseStep12Engine.analyze(closed) }
    fun pivotPressure(group: List<Candle>): Pair<Double, Double> {
        var buy = 0.0
        var sell = 0.0
        var count = 0
        group.forEach { candle ->
            val range = (candle.high - candle.low).coerceAtLeast(0.0)
            if (range <= 0.0 || candle.close == candle.open) return@forEach
            val body = abs(candle.close - candle.open)
            val upperWick = (candle.high - max(candle.open, candle.close)).coerceAtLeast(0.0)
            val lowerWick = (min(candle.open, candle.close) - candle.low).coerceAtLeast(0.0)
            val green = candle.close > candle.open
            buy += (if (green) body + lowerWick else lowerWick) / range * 100.0
            sell += (if (green) upperWick else body + upperWick) / range * 100.0
            count++
        }
        return if (count == 0) 0.0 to 0.0 else buy / count to sell / count
    }
    val pivotOverallPressure = remember(closed) { pivotPressure(closed) }
    val recent = closed.takeLast(20)
    val prior = closed.dropLast(1).takeLast(19)
    val avgVolume = prior.map { it.volume }.average().takeIf { it.isFinite() && it > 0.0 }
    val latest = closed.lastOrNull()
    val volumeRatio = if (latest != null && avgVolume != null) latest.volume / avgVolume else null
    val momentum = if (closed.size >= 6) {
        val first = closed[closed.lastIndex - 5].close
        val last = closed.last().close
        if (first > 0.0) ((last - first) / first) * 100.0 else null
    } else null

    // Eight-factor directional model. Locked trend/S-R engines are read-only here.
    val selectedDirection = when {
        selectedPivot == null -> "WAIT • SELECT PIVOT"
        selectedPivot.isHigh -> "DOWNTREND"
        else -> "UPTREND"
    }
    val trendScore = when (selectedDirection) {
        "UPTREND" -> 1.0
        "DOWNTREND" -> -1.0
        else -> 0.0
    }
    val pressureScore = ((pivotOverallPressure.first - pivotOverallPressure.second) / 100.0)
        .coerceIn(-1.0, 1.0)
    val momentumScore = ((momentum ?: 0.0) / 1.0).coerceIn(-1.0, 1.0)
    val volumeDirection = when {
        volumeRatio == null || volumeRatio < 1.15 || latest == null -> 0.0
        latest.close > latest.open -> 1.0
        latest.close < latest.open -> -1.0
        else -> 0.0
    }
    val support = selectedPivot?.takeIf { !it.isHigh }?.price
    val resistance = selectedPivot?.takeIf { it.isHigh }?.price
    val structureScore = when {
        selectedDirection == "UPTREND" && support != null && latest != null && latest.close > support -> 1.0
        selectedDirection == "DOWNTREND" && resistance != null && latest != null && latest.close < resistance -> -1.0
        else -> 0.0
    }
    val higherTrendScore = when (higherTimeframeReport?.trend) {
        "UPTREND" -> 1.0
        "DOWNTREND" -> -1.0
        else -> 0.0
    }
    val alignmentScore = when {
        higherTimeframeReport == null -> 0.0
        trendScore != 0.0 && higherTrendScore == trendScore -> trendScore
        trendScore != 0.0 && higherTrendScore == -trendScore -> -trendScore
        else -> 0.0
    }
    val sweepWindow = closed.dropLast(1).takeLast(10)
    val priorHigh = sweepWindow.maxOfOrNull { it.high }
    val priorLow = sweepWindow.minOfOrNull { it.low }
    val liquiditySweep = when {
        latest != null && priorLow != null && latest.low < priorLow && latest.close > priorLow -> 1.0
        latest != null && priorHigh != null && latest.high > priorHigh && latest.close < priorHigh -> -1.0
        else -> 0.0
    }
    val atrValues = closed.zipWithNext().takeLast(14).map { (previous, current) ->
        max(current.high - current.low, max(abs(current.high - previous.close), abs(current.low - previous.close)))
    }
    val atr = atrValues.average().takeIf { it.isFinite() && it > 0.0 }
    val atrPercent = if (atr != null && latest != null && latest.close > 0.0) atr / latest.close * 100.0 else null
    // ATR measures tradability/volatility, not BUY or SELL direction.
    val volatilityScore = if (atrPercent != null && atrPercent >= 0.05) 0.0 else 0.0

    val weightedNet = trendScore * 0.20 +
        pressureScore * 0.25 +
        momentumScore * 0.15 +
        volumeDirection * 0.10 +
        structureScore * 0.15 +
        alignmentScore * 0.05 +
        liquiditySweep * 0.05 +
        volatilityScore * 0.05
    val availableCount = listOf(
        closed.size >= 10, closed.size >= 10, momentum != null, volumeRatio != null,
        support != null || resistance != null,
        higherTimeframeName == null || higherTimeframeReport != null,
        sweepWindow.size >= 10, atrPercent != null
    ).count { it }
    // The displayed score is normalized to the weights of factors with real data.
    val availableWeight = (if (closed.size >= 10) 0.20 else 0.0) +
        (if (closed.size >= 10) 0.25 else 0.0) +
        (if (momentum != null) 0.15 else 0.0) +
        (if (volumeRatio != null) 0.10 else 0.0) +
        (if (support != null || resistance != null) 0.15 else 0.0) +
        (if (higherTimeframeReport != null) 0.05 else 0.0) +
        (if (sweepWindow.size >= 10) 0.05 else 0.0) +
        (if (atrPercent != null) 0.05 else 0.0)
    val normalizedNet = if (availableWeight > 0.0) (weightedNet / availableWeight).coerceIn(-1.0, 1.0) else 0.0
    val buyScore = ((50.0 + normalizedNet * 50.0).roundToInt()).coerceIn(0, 100)
    val sellScore = 100 - buyScore
    val directionalEdge = kotlin.math.abs(buyScore - sellScore)
    // Signal strength alone never authorizes an entry. Require directional
    // agreement from trend, pressure, momentum, volume and confirmed structure.
    val rawSignal = when {
        closed.size < 20 || availableCount < 6 -> "WAIT"
        directionalEdge < 30 -> "WAIT"
        buyScore >= 65 -> "BUY"
        sellScore >= 65 -> "SELL"
        else -> "WAIT"
    }
    val higherTimeframeRequired = higherTimeframeName != null
    val higherTimeframeConflict = higherTimeframeReport != null &&
        ((rawSignal == "BUY" && higherTrendScore < 0.0) ||
            (rawSignal == "SELL" && higherTrendScore > 0.0))
    val higherTimeframeUnconfirmed = higherTimeframeRequired && higherTimeframeReport == null
    val entryPrice = latest?.close

    // Reversal confirmation is delegated to the existing, separate trade-setup
    // engine. It requires a closed multi-candle reversal pattern, a confirmed
    // S/R breakout or breakdown, eligible prior-trend pressure, and above-baseline
    // pattern volume. The locked Trend and S/R engines remain read-only here.
    val reversalSetup = MarketPulseTradeSetupEngine.evaluate(closed, report)
    val reversalBuyConfirmed = reversalSetup.signal == "BUY SETUP"
    val reversalSellConfirmed = reversalSetup.signal == "SELL SETUP"

    // Continuation trades use the current trend's matching pressure.
    val continuationChecksPass = when (rawSignal) {
        "BUY" -> trendScore > 0.0 && pressureScore >= 0.10 &&
            momentumScore > 0.0 && volumeDirection > 0.0 && structureScore > 0.0
        "SELL" -> trendScore < 0.0 && pressureScore <= -0.10 &&
            momentumScore < 0.0 && volumeDirection < 0.0 && structureScore < 0.0
        else -> false
    }

    // Reversal trades may oppose the still-active prior trend only when the
    // dedicated engine confirms the opposite closed-candle S/R break. The
    // existing reversal engine independently blocks strong prior pressure.
    // Momentum and relative volume must confirm the reversal direction too.
    val reversalChecksPass = when (rawSignal) {
        "BUY" -> reversalBuyConfirmed && trendScore < 0.0 &&
            momentumScore > 0.0 && volumeDirection > 0.0 &&
            resistance != null && entryPrice != null && entryPrice > resistance
        "SELL" -> reversalSellConfirmed && trendScore > 0.0 &&
            momentumScore < 0.0 && volumeDirection < 0.0 &&
            support != null && entryPrice != null && entryPrice < support
        else -> false
    }
    val directionChecksPass = continuationChecksPass || reversalChecksPass

    // For a breakout reversal, the broken confirmed S/R level becomes the
    // protective stop; continuation entries keep using the trend-side level.
    val stopLoss = when {
        rawSignal == "BUY" && reversalBuyConfirmed ->
            resistance?.takeIf { entryPrice != null && it < entryPrice }
        rawSignal == "SELL" && reversalSellConfirmed ->
            support?.takeIf { entryPrice != null && it > entryPrice }
        rawSignal == "BUY" ->
            support?.takeIf { entryPrice != null && it < entryPrice }
        rawSignal == "SELL" ->
            resistance?.takeIf { entryPrice != null && it > entryPrice }
        else -> null
    }
    val finalSignal = when {
        rawSignal == "WAIT" -> "WAIT"
        higherTimeframeConflict || higherTimeframeUnconfirmed -> "WAIT"
        !directionChecksPass -> "WAIT"
        stopLoss == null -> "WAIT"
        else -> rawSignal
    }
    val riskDistance = if (entryPrice != null && stopLoss != null) abs(entryPrice - stopLoss) else null
    val target1 = if (riskDistance != null && entryPrice != null) {
        if (finalSignal == "BUY") entryPrice + riskDistance else entryPrice - riskDistance
    } else null
    val target2 = if (riskDistance != null && entryPrice != null) {
        if (finalSignal == "BUY") entryPrice + riskDistance * 2 else entryPrice - riskDistance * 2
    } else null
    val target3 = if (riskDistance != null && entryPrice != null) {
        if (finalSignal == "BUY") entryPrice + riskDistance * 3 else entryPrice - riskDistance * 3
    } else null
    val signalColor = when (finalSignal) {
        "BUY" -> Color(0xFF20C997)
        "SELL" -> Color(0xFFFF6677)
        else -> Color(0xFFFFC16B)
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF142238))) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("SELECTED DASHBOARD TRADE", color = Color(0xFF55D6BE), style = MaterialTheme.typography.labelLarge)
                    Text(
                        if (selectedPivot == null) "No Support/Resistance pivot selected. Go back and tap a confirmed pivot on the chart."
                        else "${symbol.removeSuffix("USDT")} • $timeframe • ${if (selectedPivot.isHigh) "RESISTANCE / DOWNTREND" else "SUPPORT / UPTREND"} • ${String.format(Locale.US, "%.2f", selectedPivot.price)}",
                        color = Color.White
                    )
                    Text("All candle-based factors below use closed candles starting at the selected pivot candle.", color = Color(0xFF9AAAC2), style = MaterialTheme.typography.bodySmall)
                }
            }
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF17243A))) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("FINAL CONSOLIDATED SIGNAL", color = Color(0xFF9AAAC2))
                    Text(finalSignal, style = MaterialTheme.typography.headlineLarge, color = signalColor)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("BUY: $buyScore%", color = Color(0xFF20C997), style = MaterialTheme.typography.titleMedium)
                        Text("SELL: $sellScore%", color = Color(0xFFFF6677), style = MaterialTheme.typography.titleMedium)
                    }
                    Row(Modifier.fillMaxWidth().height(10.dp)) {
                        Box(Modifier.weight(buyScore.coerceAtLeast(1).toFloat()).fillMaxHeight().background(Color(0xFF20C997)))
                        Box(Modifier.weight(sellScore.coerceAtLeast(1).toFloat()).fillMaxHeight().background(Color(0xFFFF6677)))
                    }
                    Text("BUY + SELL = 100% • Directional strength score, not win probability.", style = MaterialTheme.typography.bodySmall)
                    Text("Raw: $rawSignal • Final: $finalSignal • Factors available: $availableCount/8", style = MaterialTheme.typography.bodySmall, color = signalColor)
                    if (finalSignal == "WAIT") {
                        Text("No entry: wait for strong score and full factor confirmation.", style = MaterialTheme.typography.bodySmall, color = Color(0xFFFFC16B))
                    }
                    Text("BUY / SELL execution is not automatic. WAIT means confirmation or data is insufficient.")
                    Text("Price: ${price?.let { String.format(Locale.US, "%,.2f USDT", it) } ?: "—"}  •  $feedStatus", style = MaterialTheme.typography.bodySmall)
                }
            }
            Text("AVAILABLE MARKET FACTORS", style = MaterialTheme.typography.titleMedium)
            FactorRow("Market trend", selectedDirection, if (trendScore > 0) "BUY bias • selected Support pivot" else if (trendScore < 0) "SELL bias • selected Resistance pivot" else "Select a confirmed chart pivot")
            FactorRow("Candle buying pressure", String.format(Locale.US, "%.1f%%", pivotOverallPressure.first), String.format(Locale.US, "Selling: %.1f%% • from selected pivot", pivotOverallPressure.second))
            FactorRow("Recent price momentum", momentum?.let { String.format(Locale.US, "%.3f%%", it) } ?: "DATA UNAVAILABLE", "Last 6 closed candles")
            FactorRow("Relative volume", volumeRatio?.let { String.format(Locale.US, "%.2fx average", it) } ?: "DATA UNAVAILABLE", "Latest closed candle vs prior 19")
            FactorRow("Support / Resistance structure", if (selectedPivot == null) "PIVOT NOT SELECTED" else if (selectedPivot.isHigh) "RESISTANCE HIGH" else "SUPPORT LOW", "Selected trade anchor: ${selectedPivot?.price?.let { String.format(Locale.US, "%.2f", it) } ?: "—"}")
            FactorRow("Multi-timeframe alignment", higherTimeframeReport?.trend ?: if (higherTimeframeName == null) "NOT REQUIRED" else "DATA UNAVAILABLE", higherTimeframeName?.let { "Higher timeframe: $it" } ?: "No higher timeframe filter")
            FactorRow("Liquidity sweep", when (liquiditySweep) { 1.0 -> "BUY-SIDE REVERSAL" ; -1.0 -> "SELL-SIDE REVERSAL"; else -> "NO CONFIRMED SWEEP" }, "Last closed candle vs previous 10-candle high/low")
            FactorRow("Volatility / ATR", atrPercent?.let { String.format(Locale.US, "%.3f%% ATR", it) } ?: "DATA UNAVAILABLE", "14-period average true range • tradeability filter")
            HorizontalDivider()
            Text("TRADE PLAN", style = MaterialTheme.typography.titleMedium, color = Color(0xFF55D6BE))
            val tradePlanConfirmed = finalSignal != "WAIT" && entryPrice != null && stopLoss != null &&
                target1 != null && target2 != null && target3 != null
            FactorRow("Entry", if (tradePlanConfirmed) entryPrice!!.let { String.format(Locale.US, "%.2f", it) } else "WAIT", "Only after final BUY / SELL confirmation and a valid stop")
            FactorRow("Stop Loss", if (tradePlanConfirmed) stopLoss!!.let { String.format(Locale.US, "%.2f", it) } else "—", if (tradePlanConfirmed) "Confirmed trade stop" else "Not active • appears after BUY / SELL confirmation")
            FactorRow("Targets", if (tradePlanConfirmed) listOf(target1!!, target2!!, target3!!).joinToString(" / ") { String.format(Locale.US, "%.2f", it) } else "—", if (tradePlanConfirmed) "T1 = 1R • T2 = 2R • T3 = 3R" else "Not active • appears after BUY / SELL confirmation")
            FactorRow("Entry mode", when {
                finalSignal == "WAIT" -> "WAIT"
                reversalChecksPass -> "REVERSAL ENTRY"
                continuationChecksPass -> "TREND CONTINUATION"
                else -> "WAIT"
            }, "Continuation follows trend pressure; reversal requires confirmed S/R break + eligible prior pressure")
            FactorRow("Reversal setup", reversalSetup.signal, reversalSetup.reason)
            FactorRow("Trade confirmation gate", when {
                rawSignal == "WAIT" -> "WEAK / INSUFFICIENT • WAIT"
                higherTimeframeConflict -> "HIGHER TIMEFRAME CONFLICT • WAIT"
                higherTimeframeUnconfirmed -> "HIGHER TIMEFRAME NOT CONFIRMED • WAIT"
                !directionChecksPass -> "FACTORS NOT ALIGNED / REVERSAL NOT CONFIRMED • WAIT"
                stopLoss == null -> "CONFIRMED STOP NOT AVAILABLE • WAIT"
                else -> "ALL CHECKS PASSED"
            }, "65%+ score + trend/pressure mode + momentum + relative volume + confirmed S/R + higher timeframe")
            FactorRow("Higher-timeframe filter", higherTimeframeReport?.trend ?: if (higherTimeframeRequired) "NOT CONFIRMED" else "NOT REQUIRED", "Opposite or unavailable higher timeframe blocks entry when a higher timeframe exists")
            Text(
                "Scoring note: Eight weighted factors are used: Trend 20%, Pressure 25%, Momentum 15%, Relative Volume 10%, S/R Structure 15%, Multi-Timeframe 5%, Liquidity Sweep 5%, ATR 5%. Scores are normalized over available data and are not win probabilities. ATR is a volatility filter, not a directional predictor. Reversal entries additionally require the existing closed-candle reversal setup, confirmed S/R breakout/breakdown, eligible prior-trend pressure, pattern volume confirmation, directional momentum/relative volume, higher-timeframe agreement, and a valid stop at the broken confirmed level. Missing external data is never invented. Existing trend/S-R engines are unchanged.",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF9AAAC2)
            )
    }
}

@Composable
private fun FactorRow(title: String, value: String, detail: String) {
    // Consistent MARKETPULSE navy/teal brand palette with subtle per-card variation.
    // The title-based selection stays stable during recomposition.
    val cardPalette = listOf(
        Color(0xFF142238),
        Color(0xFF17263A),
        Color(0xFF132B35),
        Color(0xFF1A253B),
        Color(0xFF162D3A),
        Color(0xFF19263A)
    )
    val paletteIndex = (title.hashCode().ushr(1) % cardPalette.size)
    val cardBackground = cardPalette[paletteIndex]
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = cardBackground),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = Color(0xFFE8EEF8))
            Text(value, style = MaterialTheme.typography.titleMedium, color = Color(0xFF55D6BE))
            Text(detail, style = MaterialTheme.typography.bodySmall, color = Color(0xFFAAB8CC))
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
                .background(Color(0xFF0B1220))
                .verticalScroll(rememberScrollState())
                .padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            TextButton(onClick = onBack) {
                Text("← MARKETPULSE AI पर वापस जाएँ", color = Color(0xFF55D6BE))
            }
            Text(
                "COINSWITCH",
                style = MaterialTheme.typography.headlineMedium,
                color = Color(0xFF55D6BE),
                fontWeight = FontWeight.Bold
            )
            Text(
                "भारत में Crypto शुरू करना चाहते हैं?",
                style = MaterialTheme.typography.titleLarge,
                color = Color.White,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                "CoinSwitch एक India-focused Crypto platform है। इसकी operator Bitcipher Labs LLP, FIU-IND में PMLA के तहत Reporting Entity के रूप में registered है। यहाँ KYC और लेन-देन की निगरानी से जुड़े नियम लागू होते हैं।",
                color = Color(0xFFD5DFEC)
            )
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF132D35)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("COINSWITCH के फायदे", color = Color(0xFF55D6BE), fontWeight = FontWeight.Bold)
                    Text("• भारतीय ग्राहकों के लिए Crypto platform और INR से जुड़ी सुविधाएँ।", color = Color(0xFFD5DFEC))
                    Text("• FIU-IND Reporting Entity registration और KYC/AML compliance framework।", color = Color(0xFFD5DFEC))
                    Text("• Crypto खरीदने-बेचने के लिए एक ही platform पर शुरुआत करने का विकल्प।", color = Color(0xFFD5DFEC))
                }
            }
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF18263A)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("CFD / FOREX BROKERS से अंतर", color = Color(0xFFFFC16B), fontWeight = FontWeight.Bold)
                    Text("Exness या XM जैसे platforms पर Forex/CFD products हो सकते हैं; CoinSwitch पर Crypto products मिलते हैं। दोनों एक जैसे नहीं हैं। भारत में Forex केवल RBI के नियमों के अनुसार authorised persons/ETPs या recognised exchanges के माध्यम से करें। किसी broker की स्थिति RBI की latest list में जाँचें।", color = Color(0xFFD5DFEC))
                    Text("अगर आपका उद्देश्य भारत में Crypto खरीदना-बेचना है, तो CoinSwitch एक विचार करने योग्य विकल्प है—Forex/CFD का विकल्प नहीं।", color = Color(0xFF55D6BE), fontWeight = FontWeight.SemiBold)
                }
            }
            Text(
                "जोखिम और नुकसान भी समझें: Crypto की कीमत बहुत तेजी से ऊपर-नीचे हो सकती है और आपका पूरा लगाया हुआ पैसा भी डूब सकता है। Trading fees और लागू tax भी देखें। FIU-IND registration का मतलब profit, zero risk या bank account कभी freeze न होने की guarantee नहीं है।",
                color = Color(0xFFFFC16B),
                style = MaterialTheme.typography.bodyMedium
            )
            Text(
                "हमारी सलाह: पहले platform की fees, terms और risks पढ़ें। केवल उतना ही पैसा लगाएँ जिसका नुकसान आप सह सकते हैं।",
                color = Color(0xFFD5DFEC)
            )
            Button(
                onClick = {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(COINSWITCH_URL)))
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF087F68),
                    contentColor = Color.White
                ),
                contentPadding = PaddingValues(vertical = 16.dp)
            ) {
                Text("COINSWITCH पर आगे बढ़ें", fontWeight = FontWeight.Bold)
            }
            Text("रेफरल कोड: ZUBQFCc", color = Color(0xFFAAB8CC), style = MaterialTheme.typography.bodySmall)
            Text(
                "Affiliate जानकारी: इस link से आप register करते हैं, तो AGLAYUG TECH को referral benefit मिल सकता है। Account बनाना, KYC approval, service availability और trading—ये सभी CoinSwitch की terms और आपकी eligibility पर निर्भर हैं।",
                color = Color(0xFFAAB8CC),
                style = MaterialTheme.typography.bodySmall
            )
            TextButton(onClick = onBack) { Text("Dashboard पर वापस जाएँ") }
        }
    }
}

@Composable
fun CandlestickChart(
    data: List<Candle>,
    livePrice: Double?,
    analysis: Step12Analysis,
    timeframe: String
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

        if (selectedIndex in data.indices) {
            val selectedCandle = data[selectedIndex]
            val candleColorName = if (selectedCandle.close >= selectedCandle.open) "GREEN" else "RED"
            val candleTimeText = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .format(java.util.Date(selectedCandle.time))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF172438))
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Text("CANDLE DETAILS • $timeframe", color = Color(0xFF55D6BE), style = MaterialTheme.typography.titleSmall)
                    Text("Time: $candleTimeText", color = Color(0xFFE8EEF8))
                    Text("Open: ${String.format(Locale.US, "%.8f", selectedCandle.open)}", color = Color(0xFFE8EEF8))
                    Text("High: ${String.format(Locale.US, "%.8f", selectedCandle.high)}", color = Color(0xFFE8EEF8))
                    Text("Low: ${String.format(Locale.US, "%.8f", selectedCandle.low)}", color = Color(0xFFE8EEF8))
                    Text("Close: ${String.format(Locale.US, "%.8f", selectedCandle.close)}", color = Color(0xFFE8EEF8))
                    Text(
                        "Color: $candleColorName" + if (selectedCandle.isClosed) " • CLOSED" else " • LIVE (NOT CLOSED)",
                        color = if (candleColorName == "GREEN") Color(0xFF55D6BE) else Color(0xFFF23645)
                    )
                }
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

            val candleMin = visibleCandles.minOf { it.low }
            val candleMax = visibleCandles.maxOf { it.high }
            val rawMin = candleMin
            val rawMax = candleMax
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
                                // Handle input in the Initial pass so the parent page's
                                // vertical scroll never gets first chance to consume a drag.
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                event.changes.forEach { change ->
                                    if (change.pressed && change.position != change.previousPosition) {
                                        change.consume()
                                    }
                                }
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
private fun PriceMovementChart(data: List<Candle>) {
    val background = Color(0xFF0E1726)
    val grid = Color(0xFF344054)
    val line = Color(0xFF55D6BE)
    Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = background)) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("PRICE MOVEMENT", color = Color(0xFFE8EEF8), style = MaterialTheme.typography.labelMedium)
            if (data.size < 2) {
                Box(Modifier.fillMaxWidth().height(220.dp), contentAlignment = Alignment.Center) {
                    Text("Waiting for price data…", color = Color(0xFF9AA9BF))
                }
            } else {
                val visible = data.takeLast(120)
                val low = visible.minOf { it.close }
                val high = visible.maxOf { it.close }
                val range = (high - low).coerceAtLeast(max(abs(high) * 0.000001, 0.0000001))
                Canvas(Modifier.fillMaxWidth().height(250.dp)) {
                    val left = 8.dp.toPx()
                    val right = size.width - 8.dp.toPx()
                    val top = 12.dp.toPx()
                    val bottom = size.height - 12.dp.toPx()
                    val width = right - left
                    val height = bottom - top
                    for (i in 0..4) {
                        val y = top + height * i / 4f
                        drawLine(grid, Offset(left, y), Offset(right, y), 1.dp.toPx())
                    }
                    val points = visible.mapIndexed { index, candle ->
                        Offset(left + index.toFloat() / (visible.size - 1).coerceAtLeast(1) * width,
                            bottom - ((candle.close - low) / range).toFloat() * height)
                    }
                    points.zipWithNext().forEach { (first, second) ->
                        drawLine(line, first, second, 2.dp.toPx())
                    }
                    points.lastOrNull()?.let { drawCircle(line, radius = 4.dp.toPx(), center = it) }
                }
                Text("Last closing prices", color = Color(0xFF9AA9BF), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

private data class ManualStructurePoint(
    val index: Double,
    val price: Double
)

private data class ManualStructureLine(
    val kind: String,
    val firstIndex: Double,
    val firstPrice: Double,
    val secondIndex: Double,
    val secondPrice: Double
)

private data class ManualPivotSelection(
    val index: Int,
    val price: Double,
    val isHigh: Boolean
)

/**
 * Connected structure chart. It uses only confirmed Support/Resistance points
 * already published by the independent Rule 1, Rule 2 and Rule 3 streams,
 * plus confirmed trend origins. No provisional candle pivots are created here.
 */
@Composable
private fun StructureLineChart(
    timeframe: String,
    data: List<Candle>,
    livePrice: Double?,
    analysis: Step12Analysis,
    rule3Swings: List<Rule3ConfirmedSwing>,
    selectedPivot: ManualPivotSelection?,
    onPivotSelected: (ManualPivotSelection?) -> Unit
) {
    val background = Color(0xFF0E1726)
    val grid = Color(0xFF344054)
    val supportColor = Color(0xFF55D6BE)
    val resistanceColor = Color(0xFFFFC16B)
    val structureColor = Color(0xFFB66BFF)
    // Independent pinch zoom and pan state for each timeframe's S/R structure chart.
    var horizontalZoom by remember(timeframe) { mutableStateOf(1f) }
    var verticalZoom by remember(timeframe) { mutableStateOf(1f) }
    var horizontalPanCandles by remember(timeframe) { mutableStateOf(0f) }
    // Pixel translation lets the user physically drag the plotted structure
    // left/right instead of merely selecting and refitting another candle window.
    var horizontalPanPixels by remember(timeframe) { mutableStateOf(0f) }
    var verticalPanFraction by remember(timeframe) { mutableStateOf(0f) }
    // Manual drawings are independent for each timeframe and never feed the trading engine.
    var drawingTool by remember(timeframe) { mutableStateOf("NONE") }
    val manualLevelPrice = selectedPivot?.price
    val manualLevelPivotIndex = selectedPivot?.index ?: -1
    val manualLevelIsHigh = selectedPivot?.isHigh
    var selectedManualLine by remember(timeframe) { mutableIntStateOf(-1) }
    var previewTrendStart by remember(timeframe) { mutableStateOf<ManualStructurePoint?>(null) }
    var previewTrendPoint by remember(timeframe) { mutableStateOf<ManualStructurePoint?>(null) }
    val manualLines = remember(timeframe) { mutableStateListOf<ManualStructureLine>() }
    data class SwingPoint(val index: Int, val price: Double, val high: Boolean)
    // The structure chart uses one canonical source of confirmed candle
    // pivots. Do not mix Rule 3 events or trend-origin markers into this
    // sequence: those are separate signals and can create duplicate or
    // out-of-order Support/Resistance dots.
    val rawPivots = MarketPulseStep12Engine.confirmedSwingsForChart(data)
        .filter { it.index in data.indices }
        .sortedWith(compareBy<Step12Swing> { it.index }.thenBy { if (it.high) 1 else 0 })

    // Keep the most extreme pivot when several consecutive pivots have the
    // same side. The displayed structure must alternate Low -> High -> Low
    // or High -> Low -> High, with each retained point connected in time.
    val alternatingPivots = mutableListOf<Step12Swing>()
    rawPivots.forEach { candidate ->
        val previous = alternatingPivots.lastOrNull()
        if (previous == null || previous.high != candidate.high) {
            alternatingPivots += candidate
        } else {
            val replace = if (candidate.high) {
                candidate.price > previous.price
            } else {
                candidate.price < previous.price
            }
            if (replace) alternatingPivots[alternatingPivots.lastIndex] = candidate
        }
    }
    // Default to 120 candles; pinch horizontally to widen/narrow the
    // visible candle window and drag to pan through loaded history.
    val visibleCount = (120f / horizontalZoom).toInt().coerceIn(12, data.size)
    val maxPan = (data.size - visibleCount).coerceAtLeast(0)
    val panOffset = horizontalPanCandles.toInt().coerceIn(0, maxPan)
    val visibleEndExclusive = (data.size - panOffset).coerceIn(visibleCount, data.size)
    val visibleStart = (visibleEndExclusive - visibleCount).coerceAtLeast(0)
    val visibleData = data.subList(visibleStart, visibleEndExclusive)
    val visiblePoints = alternatingPivots
        .filter { it.index in visibleStart until visibleEndExclusive }
        .map { SwingPoint(it.index, it.price, it.high) }

    Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = background)) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val trendName = when (analysis.trend.uppercase(Locale.US)) {
                "UPTREND" -> "UP TREND"
                "DOWNTREND" -> "DOWN TREND"
                else -> "TREND WAITING"
            }
            val trendColor = if (analysis.trend.equals("UPTREND", true)) supportColor else resistanceColor
            val originDescription = analysis.trendStartLevel?.let {
                "Origin: ${String.format(Locale.US, "%.2f", it)}"
            } ?: "Origin: waiting for confirmation"
            Text(
                "$trendName  •  $originDescription",
                color = trendColor,
                style = MaterialTheme.typography.labelMedium
            )
            Text("CONNECTED SWING STRUCTURE + SEPARATE HIGH/HIGH & LOW/LOW LINES", color = Color(0xFFE8EEF8), style = MaterialTheme.typography.labelMedium)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { drawingTool = if (drawingTool == "TREND") "NONE" else "TREND" },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF263448), contentColor = Color.White)
                    ) { Text("TREND LINE", color = Color.White, fontWeight = FontWeight.Bold) }
                    Button(
                        onClick = { drawingTool = if (drawingTool == "HORIZONTAL") "NONE" else "HORIZONTAL" },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF263448), contentColor = Color.White)
                    ) { Text("HORIZONTAL", color = Color.White, fontWeight = FontWeight.Bold) }
                }
                Button(
                    onClick = { drawingTool = if (drawingTool == "LEVEL") "NONE" else "LEVEL" },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (drawingTool == "LEVEL") Color(0xFF087F5B) else Color(0xFF174B62),
                        contentColor = Color.White
                    )
                ) { Text("SET PRICE LEVEL", color = Color.White, fontWeight = FontWeight.ExtraBold) }
            }
            if (manualLines.isNotEmpty() || manualLevelPrice != null) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                    if (manualLines.isNotEmpty()) {
                        Button(
                            onClick = {
                                manualLines.removeAt(manualLines.lastIndex)
                                selectedManualLine = -1
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF8A5A28),
                                contentColor = Color.White
                            ),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
                        ) { Text("DELETE LAST LINE", color = Color.White, fontWeight = FontWeight.Bold) }
                    }
                    if (manualLevelPrice != null) {
                        Button(
                            onClick = { onPivotSelected(null) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF8A5A28),
                                contentColor = Color.White
                            ),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
                        ) { Text("DELETE MARKER", color = Color.White, fontWeight = FontWeight.Bold) }
                    }
                    Button(
                        onClick = {
                            manualLines.clear()
                            onPivotSelected(null)
                            selectedManualLine = -1
                            previewTrendPoint = null
                            previewTrendStart = null
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFFB3263A),
                            contentColor = Color.White
                        ),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
                    ) { Text("CLEAR ALL", color = Color.White, fontWeight = FontWeight.Bold) }
                    }
                }
            }
            Text(
                if (drawingTool == "TREND") "Ek ungali se line ko drag karke banayein; end handles se angle/length aur beech se poori line adjust karein"
                else if (drawingTool == "HORIZONTAL") "Horizontal Line: jis price par line chahiye, chart par tap karein"
                else if (drawingTool == "LEVEL") "SET LEVEL: chart par tap karein; circle ka center exact price anchor hai. UPSIDE/DOWNSIDE se arrow direction chunein"
                else "Drawing ke liye upar se line tool chunein",
                color = Color(0xFF9AA9BF), style = MaterialTheme.typography.labelSmall
            )
            if (visibleData.size < 2) {
                Box(Modifier.fillMaxWidth().height(220.dp), contentAlignment = Alignment.Center) {
                    Text("Waiting for price data…", color = Color(0xFF9AA9BF))
                }
            } else if (visiblePoints.size < 2) {
                Box(Modifier.fillMaxWidth().height(220.dp), contentAlignment = Alignment.Center) {
                    Text("Waiting for two alternating confirmed High/Low points…", color = Color(0xFF9AA9BF))
                }
            } else {
                val currentMarketPrice = livePrice ?: data.lastOrNull()?.close
                // Scale the structure by its own confirmed pivot levels, not by
                // every candle wick in the entire loaded history. Otherwise one
                // distant historical extreme compresses all recent pivots into
                // a thin horizontal strip. Include live price for the moving tip.
                // Include every visible candle wick in the vertical price scale.
                // Pivot-only scaling distorted the price mapped from a manual tap.
                val structurePrices = visiblePoints.map { it.price } +
                    visibleData.flatMap { listOf(it.high, it.low) } +
                    listOfNotNull(currentMarketPrice) +
                    listOfNotNull(analysis.trendStartLevel)
                val low = structurePrices.minOrNull() ?: visibleData.minOf { it.low }
                val high = structurePrices.maxOrNull() ?: visibleData.maxOf { it.high }
                val baseRange = (high - low).coerceAtLeast(max(abs(high) * 0.000001, 0.0000001))
                val paddedBaseRange = baseRange * 1.24
                val zoomedRange = paddedBaseRange / verticalZoom.coerceIn(1f, 8f)
                val verticalCenter = (high + low) / 2.0 + verticalPanFraction * paddedBaseRange
                val chartLow = verticalCenter - zoomedRange / 2.0
                val chartHigh = verticalCenter + zoomedRange / 2.0
                val range = (chartHigh - chartLow).coerceAtLeast(max(abs(chartHigh) * 0.000001, 0.0000001))

                // Two-finger pinch: horizontal spread changes candle count;
                // vertical spread changes price scale. Translating fingers pans.
                Canvas(
                    Modifier.fillMaxWidth().height(250.dp).pointerInput(data.size, drawingTool, manualLines.size, horizontalPanPixels, verticalPanFraction, horizontalZoom, verticalZoom) {
                        awaitEachGesture {
                            val firstDown = awaitFirstDown(
                                requireUnconsumed = false,
                                pass = PointerEventPass.Initial
                            )
                            // Claim the gesture at the chart before LazyColumn's
                            // scroll handler receives it. This keeps the app page still.
                            firstDown.consume()
                            val drawStart = firstDown.position
                            var drawEnd = drawStart
                            if (drawingTool == "TREND") {
                                val l0 = 8.dp.toPx()
                                val b0 = size.height - 12.dp.toPx()
                                val w0 = (size.width - 16.dp.toPx()).coerceAtLeast(1f)
                                val h0 = (size.height - 24.dp.toPx()).coerceAtLeast(1f)
                                previewTrendStart = ManualStructurePoint(
                                    visibleStart.toDouble() +
                                        ((drawStart.x - l0 - horizontalPanPixels) / w0).coerceIn(0f,1f).toDouble() *
                                        (visibleData.size - 1).coerceAtLeast(1).toDouble(),
                                    chartLow + ((b0-drawStart.y)/h0).coerceIn(0f,1f).toDouble()*range
                                )
                            }
                            var editingLineIndex = -1
                            var editingFirstEndpoint = false
                            var editingWholeLine = false
                            if (drawingTool == "TREND") {
                                val l = 8.dp.toPx()
                                val r = size.width - 8.dp.toPx()
                                val t = 12.dp.toPx()
                                val b = size.height - 12.dp.toPx()
                                val w = (r - l).coerceAtLeast(1f)
                                val h = (b - t).coerceAtLeast(1f)
                                fun screenPoint(index: Double, price: Double) = Offset(
                                    l + ((index - visibleStart) / (visibleData.size - 1).coerceAtLeast(1)).toFloat() * w + horizontalPanPixels,
                                    b - ((price - chartLow) / range).toFloat() * h
                                )
                                var nearest = Float.MAX_VALUE
                                manualLines.forEachIndexed { i, line ->
                                    if (line.kind == "TREND") {
                                        val p1 = screenPoint(line.firstIndex, line.firstPrice)
                                        val p2 = screenPoint(line.secondIndex, line.secondPrice)
                                        val d1 = (p1 - drawStart).getDistance()
                                        val d2 = (p2 - drawStart).getDistance()
                                        val segment = p2 - p1
                                        val len2 = segment.x * segment.x + segment.y * segment.y
                                        val projection = if (len2 < 0.001f) 0f else
                                            (((drawStart.x-p1.x)*segment.x+(drawStart.y-p1.y)*segment.y)/len2).coerceIn(0f,1f)
                                        val nearestOnLine = Offset(p1.x+projection*segment.x,p1.y+projection*segment.y)
                                        val bodyDistance = (nearestOnLine-drawStart).getDistance()
                                        if (d1 < nearest && d1 <= 30.dp.toPx()) {
                                            nearest=d1; editingLineIndex=i; editingFirstEndpoint=true
                                        }
                                        if (d2 < nearest && d2 <= 30.dp.toPx()) {
                                            nearest=d2; editingLineIndex=i; editingFirstEndpoint=false
                                        }
                                        if (bodyDistance < nearest && bodyDistance <= 20.dp.toPx()) {
                                            nearest=bodyDistance; editingLineIndex=i; editingWholeLine=true
                                        }
                                    }
                                }
                            }
                            var previousXDistance = 0f
                            var previousYDistance = 0f
                            var previousCentroid = Offset.Zero
                            var previousSingleX: Float? = null
                            var previousSingleY: Float? = null
                            var hasPreviousPair = false
                            do {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                // Consume every pointer movement in Initial pass so
                                // the parent LazyColumn cannot scroll with this drag.
                                event.changes.forEach { change ->
                                    if (change.pressed) change.consume()
                                }
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.size >= 2) {
                                    val p1 = pressed[0].position
                                    val p2 = pressed[1].position
                                    val xDistance = kotlin.math.abs(p1.x - p2.x).coerceAtLeast(1f)
                                    val yDistance = kotlin.math.abs(p1.y - p2.y).coerceAtLeast(1f)
                                    val centroid = Offset((p1.x + p2.x) / 2f, (p1.y + p2.y) / 2f)
                                    if (hasPreviousPair) {
                                        val xFactor = (xDistance / previousXDistance).coerceIn(0.80f, 1.25f)
                                        horizontalZoom = (horizontalZoom * xFactor).coerceIn(0.5f, 8f)
                                        val yFactor = (yDistance / previousYDistance).coerceIn(0.80f, 1.25f)
                                        verticalZoom = (verticalZoom * yFactor).coerceIn(0.5f, 8f)
                                        horizontalPanPixels = (horizontalPanPixels +
                                            (centroid.x - previousCentroid.x))
                                            .coerceIn(-size.width * 2f, size.width * 2f)
                                        verticalPanFraction = (verticalPanFraction +
                                            (centroid.y - previousCentroid.y) / size.height * 1.5f)
                                            .coerceIn(-2f, 2f)
                                    }
                                    previousXDistance = xDistance
                                    previousYDistance = yDistance
                                    previousCentroid = centroid
                                    previousSingleX = null
                                    previousSingleY = null
                                    hasPreviousPair = true
                                } else if (pressed.size == 1) {
                                    val currentPosition = pressed.first().position
                                    // In drawing mode, a one-finger gesture is reserved
                                    // for placing an anchor; it must not pan the chart.
                                    if (drawingTool != "NONE") {
                                        drawEnd = currentPosition
                                        if (editingLineIndex < 0 && drawingTool == "TREND") {
                                            val l = 8.dp.toPx()
                                            val b = size.height - 12.dp.toPx()
                                            val w = (size.width - 16.dp.toPx()).coerceAtLeast(1f)
                                            val h = (size.height - 24.dp.toPx()).coerceAtLeast(1f)
                                            val idx = visibleStart.toDouble() +
                                                ((currentPosition.x - l - horizontalPanPixels) / w).coerceIn(0f, 1f).toDouble() *
                                                (visibleData.size - 1).coerceAtLeast(1).toDouble()
                                            val price = chartLow +
                                                ((b - currentPosition.y) / h).coerceIn(0f, 1f).toDouble() * range
                                            previewTrendPoint = ManualStructurePoint(idx, price)
                                        }
                                        if (editingLineIndex >= 0) {
                                            val l = 8.dp.toPx()
                                            val r = size.width - 8.dp.toPx()
                                            val t = 12.dp.toPx()
                                            val b = size.height - 12.dp.toPx()
                                            val w = (r - l).coerceAtLeast(1f)
                                            val h = (b - t).coerceAtLeast(1f)
                                            val index = visibleStart.toDouble() +
                                                ((currentPosition.x - l - horizontalPanPixels) / w)
                                                    .coerceIn(0f, 1f).toDouble() *
                                                (visibleData.size - 1).coerceAtLeast(1).toDouble()
                                            val price = chartLow +
                                                ((b - currentPosition.y) / h).coerceIn(0f, 1f).toDouble() * range
                                            val line = manualLines[editingLineIndex]
                                            if (editingWholeLine) {
                                                val startIndex = visibleStart.toDouble() +
                                                    ((drawStart.x-l-horizontalPanPixels)/w).coerceIn(0f,1f).toDouble() *
                                                    (visibleData.size-1).coerceAtLeast(1).toDouble()
                                                val startPrice = chartLow + ((b-drawStart.y)/h).coerceIn(0f,1f).toDouble()*range
                                                val dx=index-startIndex
                                                val dy=price-startPrice
                                                manualLines[editingLineIndex]=line.copy(
                                                    firstIndex=line.firstIndex+dx, secondIndex=line.secondIndex+dx,
                                                    firstPrice=line.firstPrice+dy, secondPrice=line.secondPrice+dy
                                                )
                                            } else if (editingFirstEndpoint) {
                                                manualLines[editingLineIndex]=line.copy(firstIndex=index,firstPrice=price)
                                            } else {
                                                manualLines[editingLineIndex]=line.copy(secondIndex=index,secondPrice=price)
                                            }
                                        }
                                        previousSingleX = currentPosition.x
                                        previousSingleY = currentPosition.y
                                        continue
                                    }
                                    val previousX = previousSingleX
                                    val previousY = previousSingleY
                                    if (previousX != null) {
                                        // Horizontal one-finger drag pans the timeline.
                                        horizontalPanPixels = (horizontalPanPixels +
                                            (currentPosition.x - previousX))
                                            .coerceIn(-size.width * 2f, size.width * 2f)
                                    }
                                    if (previousY != null) {
                                        // Vertical one-finger drag moves all plotted prices
                                        // up/down with the finger without changing scale.
                                        verticalPanFraction = (verticalPanFraction +
                                            (currentPosition.y - previousY) / size.height)
                                            .coerceIn(-1.5f, 1.5f)
                                    }
                                    previousSingleX = currentPosition.x
                                    previousSingleY = currentPosition.y
                                    hasPreviousPair = false
                                } else {
                                    previousSingleX = null
                                    previousSingleY = null
                                    hasPreviousPair = false
                                }
                            } while (event.changes.any { it.pressed })
                            if (drawingTool != "NONE") {
                                val leftPx = 8.dp.toPx()
                                val rightPx = size.width - 8.dp.toPx()
                                val topPx = 12.dp.toPx()
                                val bottomPx = size.height - 12.dp.toPx()
                                val plotWidth = (rightPx - leftPx).coerceAtLeast(1f)
                                val plotHeight = (bottomPx - topPx).coerceAtLeast(1f)
                                fun indexAt(position: Offset): Double =
                                    visibleStart.toDouble() +
                                        ((position.x - leftPx - horizontalPanPixels) / plotWidth)
                                            .coerceIn(0f, 1f).toDouble() *
                                        (visibleData.size - 1).coerceAtLeast(1).toDouble()
                                fun priceAt(position: Offset): Double =
                                    chartLow + ((bottomPx - position.y) / plotHeight)
                                        .coerceIn(0f, 1f).toDouble() * range
                                if (editingLineIndex >= 0) {
                                    // A tap on an existing trend line selects it; a drag
                                    // edits the same line. Keep the selection after release
                                    // so its handles remain available for the next adjustment.
                                    selectedManualLine = editingLineIndex
                                } else {
                                    val firstIndex = indexAt(drawStart)
                                    val firstPrice = priceAt(drawStart)
                                    val secondIndex = indexAt(drawEnd)
                                    val secondPrice = priceAt(drawEnd)
                                    if (drawingTool == "LEVEL") {
                                        // Set Level snaps ONLY to an actual confirmed support/resistance pivot.
                                        // A free tap between pivots must not create a false anchor.
                                        val tappedPivot = visiblePoints.map { pivot ->
                                            val x = leftPx + ((pivot.index - visibleStart).toFloat() /
                                                (visibleData.size - 1).coerceAtLeast(1)) * plotWidth + horizontalPanPixels
                                            val y = bottomPx - ((pivot.price - chartLow) / range).toFloat() * plotHeight
                                            val dx = x - drawStart.x
                                            val dy = y - drawStart.y
                                            pivot to kotlin.math.sqrt(dx * dx + dy * dy)
                                        }.minByOrNull { it.second }
                                            ?.takeIf { it.second <= 30.dp.toPx() }?.first
                                        if (tappedPivot != null) {
                                            onPivotSelected(ManualPivotSelection(tappedPivot.index, tappedPivot.price, tappedPivot.high))
                                            selectedManualLine = -1
                                        }
                                    } else if (drawingTool == "HORIZONTAL") {
                                        manualLines += ManualStructureLine("HORIZONTAL", firstIndex, firstPrice, firstIndex, firstPrice)
                                    } else if (kotlin.math.abs(secondIndex-firstIndex)>=0.25 ||
                                        kotlin.math.abs(secondPrice-firstPrice)>0.000001) {
                                        manualLines += ManualStructureLine("TREND", firstIndex, firstPrice, secondIndex, secondPrice)
                                        selectedManualLine = manualLines.lastIndex
                                    }
                                }
                                previewTrendPoint = null
                                previewTrendStart = null
                            }
                        }
                    }
                ) {
                    val left = 8.dp.toPx()
                    val right = size.width - 8.dp.toPx()
                    val top = 12.dp.toPx()
                    val bottom = size.height - 12.dp.toPx()
                    val width = right - left
                    val height = bottom - top
                    for (i in 0..4) {
                        val y = top + height * i / 4f
                        drawLine(grid, Offset(left, y), Offset(right, y), 1.dp.toPx())
                    }
                    fun point(swing: SwingPoint): Offset {
                        val xFraction = (swing.index - visibleStart).toFloat() /
                            (visibleData.size - 1).coerceAtLeast(1)
                        val yFraction = ((swing.price - chartLow) / range).toFloat()
                        // Do not clamp off-screen prices to the chart border.
                        // Clamping makes every pivot outside the viewport pile up
                        // along the top/bottom edge during vertical panning.
                        return Offset(
                            left + xFraction * width + horizontalPanPixels,
                            bottom - yFraction * height
                        )
                    }
                    // User-drawn lines are rendered in price/time coordinates, so they
                    // stay attached to their chart points while zooming and panning.
                    fun manualPoint(index: Double, price: Double): Offset {
                        val xFraction = (index - visibleStart) / (visibleData.size - 1).coerceAtLeast(1)
                        val yFraction = (price - chartLow) / range
                        return Offset(
                            left + xFraction.toFloat() * width + horizontalPanPixels,
                            bottom - yFraction.toFloat() * height
                        )
                    }
                    if (drawingTool == "TREND" && previewTrendStart != null && previewTrendPoint != null) {
                        val p1 = manualPoint(previewTrendStart!!.index, previewTrendStart!!.price)
                        val p2 = manualPoint(previewTrendPoint!!.index, previewTrendPoint!!.price)
                        drawLine(Color(0xFFB66BFF), p1, p2, 2.dp.toPx())
                        drawCircle(Color.White, 7.dp.toPx(), p1)
                        drawCircle(Color(0xFFB66BFF), 4.dp.toPx(), p1)
                        drawCircle(Color.White, 7.dp.toPx(), p2)
                        drawCircle(Color(0xFFB66BFF), 4.dp.toPx(), p2)
                    }
                    manualLevelPrice?.let { level ->
                        val pivotIndex = manualLevelPivotIndex
                        val markerPoint = if (pivotIndex >= 0) manualPoint(pivotIndex.toDouble(), level) else null
                        markerPoint?.let { center ->
                            // Support Low = green upward marker; Resistance High = red downward marker.
                            val isSupportPivot = manualLevelIsHigh == false
                            val arrowColor = if (isSupportPivot) Color(0xFF18C98B) else Color(0xFFFF5364)
                            // Only one directional arrow is drawn at the selected confirmed pivot.
                            val direction = if (isSupportPivot) -1f else 1f
                            val shaft = 13.dp.toPx()
                            val wing = 7.dp.toPx()
                            val stroke = 3.5.dp.toPx()
                            val tip = Offset(center.x, center.y + direction * shaft)
                            val tail = Offset(center.x, center.y - direction * shaft)
                            drawLine(arrowColor, tail, tip, stroke)
                            drawLine(arrowColor, tip, Offset(tip.x - wing, tip.y - direction * wing), stroke)
                            drawLine(arrowColor, tip, Offset(tip.x + wing, tip.y - direction * wing), stroke)
                        }
                    }
                    manualLines.forEachIndexed { lineIndex, line ->
                        val first = manualPoint(line.firstIndex, line.firstPrice)
                        val anchorSecond = manualPoint(line.secondIndex, line.secondPrice)
                        val rayEnd = if (line.kind == "HORIZONTAL") {
                            Offset(right + horizontalPanPixels, first.y)
                        } else {
                            val dx=line.secondIndex-line.firstIndex
                            val dy=line.secondPrice-line.firstPrice
                            val endIndex=visibleEndExclusive-1.0
                            val extendedPrice=if(kotlin.math.abs(dx)<0.000001) line.secondPrice
                                else line.firstPrice+dy/dx*(endIndex-line.firstIndex)
                            manualPoint(endIndex,extendedPrice)
                        }
                        val color=if(line.kind=="HORIZONTAL") Color(0xFFFFC16B) else Color(0xFFB66BFF)
                        drawLine(color,first,rayEnd,2.dp.toPx())
                        if(line.kind=="TREND" && (drawingTool=="TREND" || selectedManualLine==lineIndex)){
                            drawCircle(Color.White,8.dp.toPx(),first)
                            drawCircle(color,5.dp.toPx(),first)
                            drawCircle(Color.White,8.dp.toPx(),anchorSecond)
                            drawCircle(color,5.dp.toPx(),anchorSecond)
                        }
                    }
                    // Keep the original purple zigzag connecting alternating confirmed highs and lows.
                    visiblePoints.zipWithNext().forEach { (first, second) ->
                        drawLine(structureColor, point(first), point(second), 3.dp.toPx())
                    }
                    // Also draw independent, thin guides: resistance high-to-high and support low-to-low.
                    // These additional guides do not replace the original connected swing structure.
                    visiblePoints.filter { it.high }.zipWithNext().forEach { (first, second) ->
                        drawLine(resistanceColor, point(first), point(second), 1.5.dp.toPx())
                    }
                    visiblePoints.filter { !it.high }.zipWithNext().forEach { (first, second) ->
                        drawLine(supportColor, point(first), point(second), 1.5.dp.toPx())
                    }
                    visiblePoints.forEach { swing ->
                        drawCircle(
                            if (swing.high) resistanceColor else supportColor,
                            radius = 3.dp.toPx(),
                            center = point(swing)
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text("● RESISTANCE (High)", color = resistanceColor, style = MaterialTheme.typography.labelSmall)
                    Text("● SUPPORT (Low)", color = supportColor, style = MaterialTheme.typography.labelSmall)
                }
                Text(
                    "Recent 120 candles • Confirmed High/Low pivots + live price extension",
                    color = Color(0xFF9AA9BF),
                    style = MaterialTheme.typography.labelSmall
                )
                if (selectedPivot == null) {
                    Text("SET LEVEL चुनें और किसी CONFIRMED SUPPORT (LOW) या RESISTANCE (HIGH) बिंदु को टैप करें। नीचे Dashboard उसी Pivot से सभी Pressure की गणना करेगा.",
                        color = Color(0xFF9AA9BF), style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
private fun TrendPressurePanel(
    report: Step12Analysis,
    timeframe: String,
    candles: List<Candle>,
    positionState: PositionEngineState,
    selectedPivot: ManualPivotSelection?
) {
    val accent = Color(0xFF55D6BE)
    val muted = Color(0xFF9FB0C8)
    val panel = Color(0xFF111827)

    // Closed-candle counts remain confirmed historical counts.
    val activeTrendCandles = remember(selectedPivot, candles) {
        val start = selectedPivot?.index?.coerceIn(0, candles.size) ?: candles.size
        candles.drop(start).filter { it.isClosed }
    }
    val totalTrendCandles = activeTrendCandles.size
    val greenCandles = activeTrendCandles.count { it.close > it.open }
    val redCandles = activeTrendCandles.count { it.close < it.open }
    val dojiCandles = activeTrendCandles.count { it.close == it.open }

    // Pressure display includes the currently forming candle as well as all
    // closed candles from the active trend origin. Binance kline updates refresh
    // its OHLC values while the candle is live, so these cards update intrabar.
    val liveTrendCandles = remember(selectedPivot, candles) {
        val start = selectedPivot?.index?.coerceIn(0, candles.size) ?: candles.size
        candles.drop(start).distinctBy { it.time }.sortedBy { it.time }
    }
    fun pressureFor(group: List<Candle>): Pair<Double, Double> {
        var buy = 0.0
        var sell = 0.0
        var count = 0
        group.forEach { candle ->
            val range = (candle.high - candle.low).coerceAtLeast(0.0)
            if (range <= 0.0 || candle.close == candle.open) return@forEach
            val body = abs(candle.close - candle.open)
            val upperWick = (candle.high - max(candle.open, candle.close)).coerceAtLeast(0.0)
            val lowerWick = (min(candle.open, candle.close) - candle.low).coerceAtLeast(0.0)
            val green = candle.close > candle.open
            val buyers = if (green) body + lowerWick else lowerWick
            val sellers = if (green) upperWick else body + upperWick
            buy += buyers / range * 100.0
            sell += sellers / range * 100.0
            count++
        }
        return if (count == 0) 0.0 to 0.0 else (buy / count) to (sell / count)
    }
    val liveGreenCandles = liveTrendCandles.filter { it.close > it.open }
    val liveRedCandles = liveTrendCandles.filter { it.close < it.open }
    val liveGreenPressure = pressureFor(liveGreenCandles)
    val liveRedPressure = pressureFor(liveRedCandles)
    val liveOverallPressure = pressureFor(liveTrendCandles.filter { it.close != it.open })
    val liveCandleInProgress = liveTrendCandles.lastOrNull()?.takeIf { !it.isClosed }

    val tradeSetup = remember(report, candles) {
        MarketPulseTradeSetupEngine.evaluate(candles, report)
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
                    Text("PIVOT-BASED ANALYSIS • $timeframe", color = accent, style = MaterialTheme.typography.labelSmall)
                    if (selectedPivot == null) {
                        Text("Select a confirmed Support (Low) or Resistance (High) marker on the chart.", color = muted)
                    } else {
                        Text(
                            "Connected: ${if (selectedPivot.isHigh) "RESISTANCE HIGH" else "SUPPORT LOW"} • Price: ${price(selectedPivot.price)}",
                            color = Color.White
                        )
                        Text(
                            if (selectedPivot.isHigh) "DOWNTREND • RED CANDLES are counted separately from GREEN"
                            else "UPTREND • GREEN CANDLES are counted separately from RED",
                            color = muted
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column {
                            Text("PIVOT PRICE", color = muted, style = MaterialTheme.typography.labelSmall)
                            Text(price(selectedPivot?.price), color = Color.White, style = MaterialTheme.typography.titleMedium)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("CLOSED CANDLES FROM PIVOT", color = muted, style = MaterialTheme.typography.labelSmall)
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
                    border = androidx.compose.foundation.BorderStroke(1.dp, titleColor.copy(alpha = 0.55f)),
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

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("LIVE CANDLE PRESSURE", color = accent, style = MaterialTheme.typography.titleSmall)
                Text(
                    if (liveCandleInProgress != null) "● LIVE" else "● CLOSED",
                    color = if (liveCandleInProgress != null) accent else muted,
                    style = MaterialTheme.typography.labelSmall
                )
            }
            PressurePair("GREEN CANDLES • BUY / SELL", liveGreenPressure.first, liveGreenPressure.second, accent)
            PressurePair("RED CANDLES • BUY / SELL", liveRedPressure.first, liveRedPressure.second, Color(0xFFFF7185))

            Text("OVERALL PRESSURE • GREEN + RED", color = accent, style = MaterialTheme.typography.titleSmall)
            Card(
                colors = CardDefaults.cardColors(containerColor = panel),
                border = androidx.compose.foundation.BorderStroke(1.dp, accent.copy(alpha = 0.65f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Total Buying Pressure", color = accent)
                        Text(pct(liveOverallPressure.first), color = Color.White)
                    }
                    LinearProgressIndicator(
                        progress = { (liveOverallPressure.first / 100.0).toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = accent,
                        trackColor = Color(0xFF263548)
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Total Selling Pressure", color = Color(0xFFFF7185))
                        Text(pct(liveOverallPressure.second), color = Color.White)
                    }
                    LinearProgressIndicator(
                        progress = { (liveOverallPressure.second / 100.0).toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = Color(0xFFFF7185),
                        trackColor = Color(0xFF263548)
                    )
                    Text(
                        "BUY + SELL = ${(liveOverallPressure.first + liveOverallPressure.second).roundToInt()}% • " +
                            (if (liveOverallPressure.first > liveOverallPressure.second) "BUYERS"
                            else if (liveOverallPressure.second > liveOverallPressure.first) "SELLERS" else "BALANCED"),
                        color = Color.White,
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "Live strength: ${classifyPressure(liveOverallPressure.first).displayName()} BUY / " +
                            "${classifyPressure(liveOverallPressure.second).displayName()} SELL",
                        color = muted,
                        style = MaterialTheme.typography.bodySmall
                    )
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
                "Pressure: 0–59% Weak • 60–79% Medium • 80–100% Strong",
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
}// Affiliate disclosure uses the same seamless single-line scrolling pattern.
                    val affiliateDisclosure =
                        "Affiliate disclosure: If you register through this link, AGLAYUG TECH may receive a referral benefit."
                    var affiliateTextWidthPx by remember { mutableIntStateOf(0) }
                    var affiliateBoxWidthPx by remember { mutableIntStateOf(0) }
                    val affiliateOffset = remember { androidx.compose.animation.core.Animatable(0f) }
                    LaunchedEffect(affiliateTextWidthPx, affiliateBoxWidthPx) {
                        if (affiliateTextWidthPx > 0 && affiliateBoxWidthPx > 0) {
                            affiliateOffset.snapTo(-affiliateTextWidthPx.toFloat())
                            while (true) {
                                affiliateOffset.animateTo(
                                    targetValue = 0f,
                                    animationSpec = tween(
                                        durationMillis = (affiliateTextWidthPx * 18).coerceAtLeast(12000),
                                        easing = LinearEasing
                                    )
                                )
                                affiliateOffset.snapTo(-affiliateTextWidthPx.toFloat())
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(24.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .onSizeChanged { affiliateBoxWidthPx = it.width },
                        contentAlignment = Alignment.CenterStart
                    ) {
                        Row(
                            modifier = Modifier.offset {
                                androidx.compose.ui.unit.IntOffset(affiliateOffset.value.roundToInt(), 0)
                            },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            repeat(2) { copy ->
                                Text(
                                    affiliateDisclosure,
                                    modifier = Modifier.then(
                                        if (copy == 0) Modifier.onSizeChanged {
                                            affiliateTextWidthPx = it.width
                                        } else Modifier
                                    ),
                                    color = Color(0xFF9AAAC2),
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }

                item {
                    Text("CRYPTO MARKET", style = MaterialTheme.typography.titleMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("BTCUSDT", "ETHUSDT", "SOLUSDT", "BNBUSDT").forEach { selectedSymbol ->
                            val coinColors = when (selectedSymbol) {
                                "BTCUSDT" -> Triple(Color(0xFFF7931A), Color(0xFF4A2D12), Color.White)
                                "ETHUSDT" -> Triple(Color(0xFF627EEA), Color(0xFF202D58), Color.White)
                                "SOLUSDT" -> Triple(Color(0xFF9945FF), Color(0xFF35204F), Color.White)
                                else -> Triple(Color(0xFFF0B90B), Color(0xFF493B12), Color.White)
                            }
                            FilterChip(
                                selected = symbol == selectedSymbol,
                                onClick = {
                                    activeFeedKey = "$selectedSymbol|$tf"
                                    symbol = selectedSymbol
                                    price = null
                                },
                                label = { Text(selectedSymbol.removeSuffix("USDT"), fontWeight = FontWeight.Bold) },
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = coinColors.second,
                                    selectedContainerColor = coinColors.first,
                                    labelColor = coinColors.third,
                                    selectedLabelColor = Color(0xFF101828)
                                )
                            )
                        }
                    }

                    Text(
                        "Live Price: " +
                            (price?.let {
                                String.format(Locale.US, "%,.2f USDT", it)
                            } ?: "—")
                    )
                    error?.let {
                        Text("History error: $it", color = Color(0xFFFF7185))
                    }
                }

                item {
                    Text("Timeframe")
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf("1m", "5m", "15m", "1h").forEach { value ->
                            val tfColors = when (value) {
                                "1m" -> Triple(Color(0xFF087F68), Color(0xFF123D38), Color.White)
                                "5m" -> Triple(Color(0xFF2563EB), Color(0xFF172F58), Color.White)
                                "15m" -> Triple(Color(0xFF9333EA), Color(0xFF38204F), Color.White)
                                else -> Triple(Color(0xFFD97706), Color(0xFF4A3017), Color.White)
                            }
                            FilterChip(
                                selected = tf == value,
                                onClick = {
                                    activeFeedKey = "$symbol|$value"
                                    tf = value
                                },
                                label = { Text(value, fontWeight = FontWeight.Bold) },
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = tfColors.second,
                                    selectedContainerColor = tfColors.first,
                                    labelColor = tfColors.third,
                                    selectedLabelColor = Color.White
                                )
                            )
                        }
                    }
                }

                item {
                    Text(
                        "LIVE STRUCTURE LINE CHART • $tf",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color(0xFF55D6BE)
                    )
                    PriceMovementChart(data = candles)
                }

                item {
                    Text(
                        "SUPPORT–RESISTANCE STRUCTURE • $tf",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color(0xFF7AA7FF)
                    )
                    StructureLineChart(
                        timeframe = tf,
                        data = candles,
                        livePrice = price,
                        analysis = effectiveReport,
                        rule3Swings = rule3Swings,
                        selectedPivot = manualPivotSelections[activePivotKey],
                        onPivotSelected = { selection ->
                            if (selection == null) manualPivotSelections.remove(activePivotKey)
                            else manualPivotSelections[activePivotKey] = selection
                        }
                    )
                }

                item {
                    Text(
                        "Live Candlestick Chart • $tf",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color(0xFF55D6BE)
                    )
                    CandlestickChart(
                        data = candles,
                        livePrice = price,
                        analysis = effectiveReport,
                        timeframe = tf
                    )
                }

                item {
                    TrendPressurePanel(
                        report = effectiveReport,
                        timeframe = tf,
                        candles = candles,
                        positionState = positionStates[positionKey] ?: PositionEngineState(),
                        selectedPivot = manualPivotSelections[activePivotKey]
                    )
                }

                item {
                    HorizontalDivider(color = Color(0xFF334155), thickness = 1.dp)
                    Text("MULTI-FACTOR AI ANALYSIS • $tf", style = MaterialTheme.typography.titleLarge, color = Color(0xFF55D6BE))
                    MultiFactorAnalysisPage(
                        initialSymbol = symbol,
                        initialTimeframe = tf,
                        selectedPivot = manualPivotSelections[activePivotKey]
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
private fun MultiFactorAnalysisPage(
    initialSymbol: String,
    initialTimeframe: String,
    selectedPivot: ManualPivotSelection?
) {
    // This page is intentionally isolated from the locked trend/S-R engines.
    // It reads the same public market feed but does not place or execute orders.
    val feed = remember { PublicMarketFeed() }
    var symbol by remember { mutableStateOf(initialSymbol) }
    var timeframe by remember { mutableStateOf(initialTimeframe) }
    var price by remember { mutableStateOf<Double?>(null) }
    var candles by remember { mutableStateOf<List<Candle>>(emptyList()) }
    val pageCandleCache = remember { mutableStateMapOf<String, List<Candle>>() }
    var feedStatus by remember { mutableStateOf("Connecting…") }
    var higherTimeframeReport by remember { mutableStateOf<Step12Analysis?>(null) }
    var higherTimeframeName by remember { mutableStateOf<String?>(null) }

    DisposableEffect(symbol, timeframe) {
        val feedKey = "$symbol|$timeframe"
        feed.connect(
            symbol = symbol,
            timeframe = timeframe,
            onPrice = { price = it },
            onCandle = { incoming ->
                val updated = mergeCandleLists(pageCandleCache[feedKey].orEmpty(), listOf(incoming))
                pageCandleCache[feedKey] = updated
                candles = updated
            },
            onStatus = { feedStatus = it },
            onLiveCandlePrice = { _, _, _, _, _ -> }
        )
        onDispose { feed.close() }
    }
    LaunchedEffect(symbol, timeframe) {
        val feedKey = "$symbol|$timeframe"
        candles = pageCandleCache[feedKey].orEmpty()
        higherTimeframeReport = null
        higherTimeframeName = when (timeframe) {
            "1m" -> "5m"
            "5m" -> "15m"
            "15m" -> "1h"
            else -> null
        }
        runCatching { feed.candles(symbol, timeframe) }
            .onSuccess { history ->
                val merged = mergeCandleLists(history, pageCandleCache[feedKey].orEmpty())
                pageCandleCache[feedKey] = merged
                candles = merged
            }
            .onFailure { feedStatus = "History unavailable: ${it.message ?: "error"}" }
        val higherTf = higherTimeframeName
        if (higherTf != null) {
            runCatching { feed.candles(symbol, higherTf) }
                .onSuccess { history ->
                    val higherClosed = history.filter { it.isClosed }
                    if (higherClosed.size >= 10) {
                        higherTimeframeReport = MarketPulseStep12Engine.analyze(higherClosed)
                    }
                }
        }
    }

    val allClosed = candles.filter { it.isClosed }
    // Multi-factor analysis is scoped to the exact Support/Resistance pivot
    // selected on the dashboard. Without a pivot, do not silently analyze
    // the whole chart as if it were the selected trade.
    val pivotStartIndex = selectedPivot?.index?.coerceIn(0, allClosed.size)
    val closed = if (pivotStartIndex != null) allClosed.drop(pivotStartIndex) else emptyList()
    val report = remember(closed) { MarketPulseStep12Engine.analyze(closed) }
    fun pivotPressure(group: List<Candle>): Pair<Double, Double> {
        var buy = 0.0
        var sell = 0.0
        var count = 0
        group.forEach { candle ->
            val range = (candle.high - candle.low).coerceAtLeast(0.0)
            if (range <= 0.0 || candle.close == candle.open) return@forEach
            val body = abs(candle.close - candle.open)
            val upperWick = (candle.high - max(candle.open, candle.close)).coerceAtLeast(0.0)
            val lowerWick = (min(candle.open, candle.close) - candle.low).coerceAtLeast(0.0)
            val green = candle.close > candle.open
            buy += (if (green) body + lowerWick else lowerWick) / range * 100.0
            sell += (if (green) upperWick else body + upperWick) / range * 100.0
            count++
        }
        return if (count == 0) 0.0 to 0.0 else buy / count to sell / count
    }
    val pivotOverallPressure = remember(closed) { pivotPressure(closed) }
    val recent = closed.takeLast(20)
    val prior = closed.dropLast(1).takeLast(19)
    val avgVolume = prior.map { it.volume }.average().takeIf { it.isFinite() && it > 0.0 }
    val latest = closed.lastOrNull()
    val volumeRatio = if (latest != null && avgVolume != null) latest.volume / avgVolume else null
    val momentum = if (closed.size >= 6) {
        val first = closed[closed.lastIndex - 5].close
        val last = closed.last().close
        if (first > 0.0) ((last - first) / first) * 100.0 else null
    } else null

    // Eight-factor directional model. Locked trend/S-R engines are read-only here.
    val selectedDirection = when {
        selectedPivot == null -> "WAIT • SELECT PIVOT"
        selectedPivot.isHigh -> "DOWNTREND"
        else -> "UPTREND"
    }
    val trendScore = when (selectedDirection) {
        "UPTREND" -> 1.0
        "DOWNTREND" -> -1.0
        else -> 0.0
    }
    val pressureScore = ((pivotOverallPressure.first - pivotOverallPressure.second) / 100.0)
        .coerceIn(-1.0, 1.0)
    val momentumScore = ((momentum ?: 0.0) / 1.0).coerceIn(-1.0, 1.0)
    val volumeDirection = when {
        volumeRatio == null || volumeRatio < 1.15 || latest == null -> 0.0
        latest.close > latest.open -> 1.0
        latest.close < latest.open -> -1.0
        else -> 0.0
    }
    val support = selectedPivot?.takeIf { !it.isHigh }?.price
    val resistance = selectedPivot?.takeIf { it.isHigh }?.price
    val structureScore = when {
        selectedDirection == "UPTREND" && support != null && latest != null && latest.close > support -> 1.0
        selectedDirection == "DOWNTREND" && resistance != null && latest != null && latest.close < resistance -> -1.0
        else -> 0.0
    }
    val higherTrendScore = when (higherTimeframeReport?.trend) {
        "UPTREND" -> 1.0
        "DOWNTREND" -> -1.0
        else -> 0.0
    }
    val alignmentScore = when {
        higherTimeframeReport == null -> 0.0
        trendScore != 0.0 && higherTrendScore == trendScore -> trendScore
        trendScore != 0.0 && higherTrendScore == -trendScore -> -trendScore
        else -> 0.0
    }
    val sweepWindow = closed.dropLast(1).takeLast(10)
    val priorHigh = sweepWindow.maxOfOrNull { it.high }
    val priorLow = sweepWindow.minOfOrNull { it.low }
    val liquiditySweep = when {
        latest != null && priorLow != null && latest.low < priorLow && latest.close > priorLow -> 1.0
        latest != null && priorHigh != null && latest.high > priorHigh && latest.close < priorHigh -> -1.0
        else -> 0.0
    }
    val atrValues = closed.zipWithNext().takeLast(14).map { (previous, current) ->
        max(current.high - current.low, max(abs(current.high - previous.close), abs(current.low - previous.close)))
    }
    val atr = atrValues.average().takeIf { it.isFinite() && it > 0.0 }
    val atrPercent = if (atr != null && latest != null && latest.close > 0.0) atr / latest.close * 100.0 else null
    // ATR measures tradability/volatility, not BUY or SELL direction.
    val volatilityScore = if (atrPercent != null && atrPercent >= 0.05) 0.0 else 0.0

    val weightedNet = trendScore * 0.20 +
        pressureScore * 0.25 +
        momentumScore * 0.15 +
        volumeDirection * 0.10 +
        structureScore * 0.15 +
        alignmentScore * 0.05 +
        liquiditySweep * 0.05 +
        volatilityScore * 0.05
    val availableCount = listOf(
        closed.size >= 10, closed.size >= 10, momentum != null, volumeRatio != null,
        support != null || resistance != null,
        higherTimeframeName == null || higherTimeframeReport != null,
        sweepWindow.size >= 10, atrPercent != null
    ).count { it }
    // The displayed score is normalized to the weights of factors with real data.
    val availableWeight = (if (closed.size >= 10) 0.20 else 0.0) +
        (if (closed.size >= 10) 0.25 else 0.0) +
        (if (momentum != null) 0.15 else 0.0) +
        (if (volumeRatio != null) 0.10 else 0.0) +
        (if (support != null || resistance != null) 0.15 else 0.0) +
        (if (higherTimeframeReport != null) 0.05 else 0.0) +
        (if (sweepWindow.size >= 10) 0.05 else 0.0) +
        (if (atrPercent != null) 0.05 else 0.0)
    val normalizedNet = if (availableWeight > 0.0) (weightedNet / availableWeight).coerceIn(-1.0, 1.0) else 0.0
    val buyScore = ((50.0 + normalizedNet * 50.0).roundToInt()).coerceIn(0, 100)
    val sellScore = 100 - buyScore
    val directionalEdge = kotlin.math.abs(buyScore - sellScore)
    // Signal strength alone never authorizes an entry. Require directional
    // agreement from trend, pressure, momentum, volume and confirmed structure.
    val rawSignal = when {
        closed.size < 20 || availableCount < 6 -> "WAIT"
        directionalEdge < 30 -> "WAIT"
        buyScore >= 65 -> "BUY"
        sellScore >= 65 -> "SELL"
        else -> "WAIT"
    }
    val higherTimeframeRequired = higherTimeframeName != null
    val higherTimeframeConflict = higherTimeframeReport != null &&
        ((rawSignal == "BUY" && higherTrendScore < 0.0) ||
            (rawSignal == "SELL" && higherTrendScore > 0.0))
    val higherTimeframeUnconfirmed = higherTimeframeRequired && higherTimeframeReport == null
    val entryPrice = latest?.close

    // Reversal confirmation is delegated to the existing, separate trade-setup
    // engine. It requires a closed multi-candle reversal pattern, a confirmed
    // S/R breakout or breakdown, eligible prior-trend pressure, and above-baseline
    // pattern volume. The locked Trend and S/R engines remain read-only here.
    val reversalSetup = MarketPulseTradeSetupEngine.evaluate(closed, report)
    val reversalBuyConfirmed = reversalSetup.signal == "BUY SETUP"
    val reversalSellConfirmed = reversalSetup.signal == "SELL SETUP"

    // Continuation trades use the current trend's matching pressure.
    val continuationChecksPass = when (rawSignal) {
        "BUY" -> trendScore > 0.0 && pressureScore >= 0.10 &&
            momentumScore > 0.0 && volumeDirection > 0.0 && structureScore > 0.0
        "SELL" -> trendScore < 0.0 && pressureScore <= -0.10 &&
            momentumScore < 0.0 && volumeDirection < 0.0 && structureScore < 0.0
        else -> false
    }

    // Reversal trades may oppose the still-active prior trend only when the
    // dedicated engine confirms the opposite closed-candle S/R break. The
    // existing reversal engine independently blocks strong prior pressure.
    // Momentum and relative volume must confirm the reversal direction too.
    val reversalChecksPass = when (rawSignal) {
        "BUY" -> reversalBuyConfirmed && trendScore < 0.0 &&
            momentumScore > 0.0 && volumeDirection > 0.0 &&
            resistance != null && entryPrice != null && entryPrice > resistance
        "SELL" -> reversalSellConfirmed && trendScore > 0.0 &&
            momentumScore < 0.0 && volumeDirection < 0.0 &&
            support != null && entryPrice != null && entryPrice < support
        else -> false
    }
    val directionChecksPass = continuationChecksPass || reversalChecksPass

    // For a breakout reversal, the broken confirmed S/R level becomes the
    // protective stop; continuation entries keep using the trend-side level.
    val stopLoss = when {
        rawSignal == "BUY" && reversalBuyConfirmed ->
            resistance?.takeIf { entryPrice != null && it < entryPrice }
        rawSignal == "SELL" && reversalSellConfirmed ->
            support?.takeIf { entryPrice != null && it > entryPrice }
        rawSignal == "BUY" ->
            support?.takeIf { entryPrice != null && it < entryPrice }
        rawSignal == "SELL" ->
            resistance?.takeIf { entryPrice != null && it > entryPrice }
        else -> null
    }
    val finalSignal = when {
        rawSignal == "WAIT" -> "WAIT"
        higherTimeframeConflict || higherTimeframeUnconfirmed -> "WAIT"
        !directionChecksPass -> "WAIT"
        stopLoss == null -> "WAIT"
        else -> rawSignal
    }
    val riskDistance = if (entryPrice != null && stopLoss != null) abs(entryPrice - stopLoss) else null
    val target1 = if (riskDistance != null && entryPrice != null) {
        if (finalSignal == "BUY") entryPrice + riskDistance else entryPrice - riskDistance
    } else null
    val target2 = if (riskDistance != null && entryPrice != null) {
        if (finalSignal == "BUY") entryPrice + riskDistance * 2 else entryPrice - riskDistance * 2
    } else null
    val target3 = if (riskDistance != null && entryPrice != null) {
        if (finalSignal == "BUY") entryPrice + riskDistance * 3 else entryPrice - riskDistance * 3
    } else null
    val signalColor = when (finalSignal) {
        "BUY" -> Color(0xFF20C997)
        "SELL" -> Color(0xFFFF6677)
        else -> Color(0xFFFFC16B)
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF142238))) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("SELECTED DASHBOARD TRADE", color = Color(0xFF55D6BE), style = MaterialTheme.typography.labelLarge)
                    Text(
                        if (selectedPivot == null) "No Support/Resistance pivot selected. Go back and tap a confirmed pivot on the chart."
                        else "${symbol.removeSuffix("USDT")} • $timeframe • ${if (selectedPivot.isHigh) "RESISTANCE / DOWNTREND" else "SUPPORT / UPTREND"} • ${String.format(Locale.US, "%.2f", selectedPivot.price)}",
                        color = Color.White
                    )
                    Text("All candle-based factors below use closed candles starting at the selected pivot candle.", color = Color(0xFF9AAAC2), style = MaterialTheme.typography.bodySmall)
                }
            }
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF17243A))) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("FINAL CONSOLIDATED SIGNAL", color = Color(0xFF9AAAC2))
                    Text(finalSignal, style = MaterialTheme.typography.headlineLarge, color = signalColor)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("BUY: $buyScore%", color = Color(0xFF20C997), style = MaterialTheme.typography.titleMedium)
                        Text("SELL: $sellScore%", color = Color(0xFFFF6677), style = MaterialTheme.typography.titleMedium)
                    }
                    Row(Modifier.fillMaxWidth().height(10.dp)) {
                        Box(Modifier.weight(buyScore.coerceAtLeast(1).toFloat()).fillMaxHeight().background(Color(0xFF20C997)))
                        Box(Modifier.weight(sellScore.coerceAtLeast(1).toFloat()).fillMaxHeight().background(Color(0xFFFF6677)))
                    }
                    Text("BUY + SELL = 100% • Directional strength score, not win probability.", style = MaterialTheme.typography.bodySmall)
                    Text("Raw: $rawSignal • Final: $finalSignal • Factors available: $availableCount/8", style = MaterialTheme.typography.bodySmall, color = signalColor)
                    if (finalSignal == "WAIT") {
                        Text("No entry: wait for strong score and full factor confirmation.", style = MaterialTheme.typography.bodySmall, color = Color(0xFFFFC16B))
                    }
                    Text("BUY / SELL execution is not automatic. WAIT means confirmation or data is insufficient.")
                    Text("Price: ${price?.let { String.format(Locale.US, "%,.2f USDT", it) } ?: "—"}  •  $feedStatus", style = MaterialTheme.typography.bodySmall)
                }
            }
            Text("AVAILABLE MARKET FACTORS", style = MaterialTheme.typography.titleMedium)
            FactorRow("Market trend", selectedDirection, if (trendScore > 0) "BUY bias • selected Support pivot" else if (trendScore < 0) "SELL bias • selected Resistance pivot" else "Select a confirmed chart pivot")
            FactorRow("Candle buying pressure", String.format(Locale.US, "%.1f%%", pivotOverallPressure.first), String.format(Locale.US, "Selling: %.1f%% • from selected pivot", pivotOverallPressure.second))
            FactorRow("Recent price momentum", momentum?.let { String.format(Locale.US, "%.3f%%", it) } ?: "DATA UNAVAILABLE", "Last 6 closed candles")
            FactorRow("Relative volume", volumeRatio?.let { String.format(Locale.US, "%.2fx average", it) } ?: "DATA UNAVAILABLE", "Latest closed candle vs prior 19")
            FactorRow("Support / Resistance structure", if (selectedPivot == null) "PIVOT NOT SELECTED" else if (selectedPivot.isHigh) "RESISTANCE HIGH" else "SUPPORT LOW", "Selected trade anchor: ${selectedPivot?.price?.let { String.format(Locale.US, "%.2f", it) } ?: "—"}")
            FactorRow("Multi-timeframe alignment", higherTimeframeReport?.trend ?: if (higherTimeframeName == null) "NOT REQUIRED" else "DATA UNAVAILABLE", higherTimeframeName?.let { "Higher timeframe: $it" } ?: "No higher timeframe filter")
            FactorRow("Liquidity sweep", when (liquiditySweep) { 1.0 -> "BUY-SIDE REVERSAL" ; -1.0 -> "SELL-SIDE REVERSAL"; else -> "NO CONFIRMED SWEEP" }, "Last closed candle vs previous 10-candle high/low")
            FactorRow("Volatility / ATR", atrPercent?.let { String.format(Locale.US, "%.3f%% ATR", it) } ?: "DATA UNAVAILABLE", "14-period average true range • tradeability filter")
            HorizontalDivider()
            Text("TRADE PLAN", style = MaterialTheme.typography.titleMedium, color = Color(0xFF55D6BE))
            val tradePlanConfirmed = finalSignal != "WAIT" && entryPrice != null && stopLoss != null &&
                target1 != null && target2 != null && target3 != null
            FactorRow("Entry", if (tradePlanConfirmed) entryPrice!!.let { String.format(Locale.US, "%.2f", it) } else "WAIT", "Only after final BUY / SELL confirmation and a valid stop")
            FactorRow("Stop Loss", if (tradePlanConfirmed) stopLoss!!.let { String.format(Locale.US, "%.2f", it) } else "—", if (tradePlanConfirmed) "Confirmed trade stop" else "Not active • appears after BUY / SELL confirmation")
            FactorRow("Targets", if (tradePlanConfirmed) listOf(target1!!, target2!!, target3!!).joinToString(" / ") { String.format(Locale.US, "%.2f", it) } else "—", if (tradePlanConfirmed) "T1 = 1R • T2 = 2R • T3 = 3R" else "Not active • appears after BUY / SELL confirmation")
            FactorRow("Entry mode", when {
                finalSignal == "WAIT" -> "WAIT"
                reversalChecksPass -> "REVERSAL ENTRY"
                continuationChecksPass -> "TREND CONTINUATION"
                else -> "WAIT"
            }, "Continuation follows trend pressure; reversal requires confirmed S/R break + eligible prior pressure")
            FactorRow("Reversal setup", reversalSetup.signal, reversalSetup.reason)
            FactorRow("Trade confirmation gate", when {
                rawSignal == "WAIT" -> "WEAK / INSUFFICIENT • WAIT"
                higherTimeframeConflict -> "HIGHER TIMEFRAME CONFLICT • WAIT"
                higherTimeframeUnconfirmed -> "HIGHER TIMEFRAME NOT CONFIRMED • WAIT"
                !directionChecksPass -> "FACTORS NOT ALIGNED / REVERSAL NOT CONFIRMED • WAIT"
                stopLoss == null -> "CONFIRMED STOP NOT AVAILABLE • WAIT"
                else -> "ALL CHECKS PASSED"
            }, "65%+ score + trend/pressure mode + momentum + relative volume + confirmed S/R + higher timeframe")
            FactorRow("Higher-timeframe filter", higherTimeframeReport?.trend ?: if (higherTimeframeRequired) "NOT CONFIRMED" else "NOT REQUIRED", "Opposite or unavailable higher timeframe blocks entry when a higher timeframe exists")
            Text(
                "Scoring note: Eight weighted factors are used: Trend 20%, Pressure 25%, Momentum 15%, Relative Volume 10%, S/R Structure 15%, Multi-Timeframe 5%, Liquidity Sweep 5%, ATR 5%. Scores are normalized over available data and are not win probabilities. ATR is a volatility filter, not a directional predictor. Reversal entries additionally require the existing closed-candle reversal setup, confirmed S/R breakout/breakdown, eligible prior-trend pressure, pattern volume confirmation, directional momentum/relative volume, higher-timeframe agreement, and a valid stop at the broken confirmed level. Missing external data is never invented. Existing trend/S-R engines are unchanged.",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF9AAAC2)
            )
    }
}

@Composable
private fun FactorRow(title: String, value: String, detail: String) {
    // Consistent MARKETPULSE navy/teal brand palette with subtle per-card variation.
    // The title-based selection stays stable during recomposition.
    val cardPalette = listOf(
        Color(0xFF142238),
        Color(0xFF17263A),
        Color(0xFF132B35),
        Color(0xFF1A253B),
        Color(0xFF162D3A),
        Color(0xFF19263A)
    )
    val paletteIndex = (title.hashCode().ushr(1) % cardPalette.size)
    val cardBackground = cardPalette[paletteIndex]
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = cardBackground),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = Color(0xFFE8EEF8))
            Text(value, style = MaterialTheme.typography.titleMedium, color = Color(0xFF55D6BE))
            Text(detail, style = MaterialTheme.typography.bodySmall, color = Color(0xFFAAB8CC))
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
                .background(Color(0xFF0B1220))
                .verticalScroll(rememberScrollState())
                .padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            TextButton(onClick = onBack) {
                Text("← MARKETPULSE AI पर वापस जाएँ", color = Color(0xFF55D6BE))
            }
            Text(
                "COINSWITCH",
                style = MaterialTheme.typography.headlineMedium,
                color = Color(0xFF55D6BE),
                fontWeight = FontWeight.Bold
            )
            Text(
                "भारत में Crypto शुरू करना चाहते हैं?",
                style = MaterialTheme.typography.titleLarge,
                color = Color.White,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                "CoinSwitch एक India-focused Crypto platform है। इसकी operator Bitcipher Labs LLP, FIU-IND में PMLA के तहत Reporting Entity के रूप में registered है। यहाँ KYC और लेन-देन की निगरानी से जुड़े नियम लागू होते हैं।",
                color = Color(0xFFD5DFEC)
            )
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF132D35)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("COINSWITCH के फायदे", color = Color(0xFF55D6BE), fontWeight = FontWeight.Bold)
                    Text("• भारतीय ग्राहकों के लिए Crypto platform और INR से जुड़ी सुविधाएँ।", color = Color(0xFFD5DFEC))
                    Text("• FIU-IND Reporting Entity registration और KYC/AML compliance framework।", color = Color(0xFFD5DFEC))
                    Text("• Crypto खरीदने-बेचने के लिए एक ही platform पर शुरुआत करने का विकल्प।", color = Color(0xFFD5DFEC))
                }
            }
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF18263A)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("CFD / FOREX BROKERS से अंतर", color = Color(0xFFFFC16B), fontWeight = FontWeight.Bold)
                    Text("Exness या XM जैसे platforms पर Forex/CFD products हो सकते हैं; CoinSwitch पर Crypto products मिलते हैं। दोनों एक जैसे नहीं हैं। भारत में Forex केवल RBI के नियमों के अनुसार authorised persons/ETPs या recognised exchanges के माध्यम से करें। किसी broker की स्थिति RBI की latest list में जाँचें।", color = Color(0xFFD5DFEC))
                    Text("अगर आपका उद्देश्य भारत में Crypto खरीदना-बेचना है, तो CoinSwitch एक विचार करने योग्य विकल्प है—Forex/CFD का विकल्प नहीं।", color = Color(0xFF55D6BE), fontWeight = FontWeight.SemiBold)
                }
            }
            Text(
                "जोखिम और नुकसान भी समझें: Crypto की कीमत बहुत तेजी से ऊपर-नीचे हो सकती है और आपका पूरा लगाया हुआ पैसा भी डूब सकता है। Trading fees और लागू tax भी देखें। FIU-IND registration का मतलब profit, zero risk या bank account कभी freeze न होने की guarantee नहीं है।",
                color = Color(0xFFFFC16B),
                style = MaterialTheme.typography.bodyMedium
            )
            Text(
                "हमारी सलाह: पहले platform की fees, terms और risks पढ़ें। केवल उतना ही पैसा लगाएँ जिसका नुकसान आप सह सकते हैं।",
                color = Color(0xFFD5DFEC)
            )
            Button(
                onClick = {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(COINSWITCH_URL)))
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF087F68),
                    contentColor = Color.White
                ),
                contentPadding = PaddingValues(vertical = 16.dp)
            ) {
                Text("COINSWITCH पर आगे बढ़ें", fontWeight = FontWeight.Bold)
            }
            Text("रेफरल कोड: ZUBQFCc", color = Color(0xFFAAB8CC), style = MaterialTheme.typography.bodySmall)
            Text(
                "Affiliate जानकारी: इस link से आप register करते हैं, तो AGLAYUG TECH को referral benefit मिल सकता है। Account बनाना, KYC approval, service availability और trading—ये सभी CoinSwitch की terms और आपकी eligibility पर निर्भर हैं।",
                color = Color(0xFFAAB8CC),
                style = MaterialTheme.typography.bodySmall
            )
            TextButton(onClick = onBack) { Text("Dashboard पर वापस जाएँ") }
        }
    }
}

@Composable
fun CandlestickChart(
    data: List<Candle>,
    livePrice: Double?,
    analysis: Step12Analysis,
    timeframe: String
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

        if (selectedIndex in data.indices) {
            val selectedCandle = data[selectedIndex]
            val candleColorName = if (selectedCandle.close >= selectedCandle.open) "GREEN" else "RED"
            val candleTimeText = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .format(java.util.Date(selectedCandle.time))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF172438))
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Text("CANDLE DETAILS • $timeframe", color = Color(0xFF55D6BE), style = MaterialTheme.typography.titleSmall)
                    Text("Time: $candleTimeText", color = Color(0xFFE8EEF8))
                    Text("Open: ${String.format(Locale.US, "%.8f", selectedCandle.open)}", color = Color(0xFFE8EEF8))
                    Text("High: ${String.format(Locale.US, "%.8f", selectedCandle.high)}", color = Color(0xFFE8EEF8))
                    Text("Low: ${String.format(Locale.US, "%.8f", selectedCandle.low)}", color = Color(0xFFE8EEF8))
                    Text("Close: ${String.format(Locale.US, "%.8f", selectedCandle.close)}", color = Color(0xFFE8EEF8))
                    Text(
                        "Color: $candleColorName" + if (selectedCandle.isClosed) " • CLOSED" else " • LIVE (NOT CLOSED)",
                        color = if (candleColorName == "GREEN") Color(0xFF55D6BE) else Color(0xFFF23645)
                    )
                }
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

            val candleMin = visibleCandles.minOf { it.low }
            val candleMax = visibleCandles.maxOf { it.high }
            val rawMin = candleMin
            val rawMax = candleMax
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
                                // Handle input in the Initial pass so the parent page's
                                // vertical scroll never gets first chance to consume a drag.
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                event.changes.forEach { change ->
                                    if (change.pressed && change.position != change.previousPosition) {
                                        change.consume()
                                    }
                                }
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
private fun PriceMovementChart(data: List<Candle>) {
    val background = Color(0xFF0E1726)
    val grid = Color(0xFF344054)
    val line = Color(0xFF55D6BE)
    Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = background)) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("PRICE MOVEMENT", color = Color(0xFFE8EEF8), style = MaterialTheme.typography.labelMedium)
            if (data.size < 2) {
                Box(Modifier.fillMaxWidth().height(220.dp), contentAlignment = Alignment.Center) {
                    Text("Waiting for price data…", color = Color(0xFF9AA9BF))
                }
            } else {
                val visible = data.takeLast(120)
                val low = visible.minOf { it.close }
                val high = visible.maxOf { it.close }
                val range = (high - low).coerceAtLeast(max(abs(high) * 0.000001, 0.0000001))
                Canvas(Modifier.fillMaxWidth().height(250.dp)) {
                    val left = 8.dp.toPx()
                    val right = size.width - 8.dp.toPx()
                    val top = 12.dp.toPx()
                    val bottom = size.height - 12.dp.toPx()
                    val width = right - left
                    val height = bottom - top
                    for (i in 0..4) {
                        val y = top + height * i / 4f
                        drawLine(grid, Offset(left, y), Offset(right, y), 1.dp.toPx())
                    }
                    val points = visible.mapIndexed { index, candle ->
                        Offset(left + index.toFloat() / (visible.size - 1).coerceAtLeast(1) * width,
                            bottom - ((candle.close - low) / range).toFloat() * height)
                    }
                    points.zipWithNext().forEach { (first, second) ->
                        drawLine(line, first, second, 2.dp.toPx())
                    }
                    points.lastOrNull()?.let { drawCircle(line, radius = 4.dp.toPx(), center = it) }
                }
                Text("Last closing prices", color = Color(0xFF9AA9BF), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

private data class ManualStructurePoint(
    val index: Double,
    val price: Double
)

private data class ManualStructureLine(
    val kind: String,
    val firstIndex: Double,
    val firstPrice: Double,
    val secondIndex: Double,
    val secondPrice: Double
)

private data class ManualPivotSelection(
    val index: Int,
    val price: Double,
    val isHigh: Boolean
)

/**
 * Connected structure chart. It uses only confirmed Support/Resistance points
 * already published by the independent Rule 1, Rule 2 and Rule 3 streams,
 * plus confirmed trend origins. No provisional candle pivots are created here.
 */
@Composable
private fun StructureLineChart(
    timeframe: String,
    data: List<Candle>,
    livePrice: Double?,
    analysis: Step12Analysis,
    rule3Swings: List<Rule3ConfirmedSwing>,
    selectedPivot: ManualPivotSelection?,
    onPivotSelected: (ManualPivotSelection?) -> Unit
) {
    val background = Color(0xFF0E1726)
    val grid = Color(0xFF344054)
    val supportColor = Color(0xFF55D6BE)
    val resistanceColor = Color(0xFFFFC16B)
    val structureColor = Color(0xFFB66BFF)
    // Independent pinch zoom and pan state for each timeframe's S/R structure chart.
    var horizontalZoom by remember(timeframe) { mutableStateOf(1f) }
    var verticalZoom by remember(timeframe) { mutableStateOf(1f) }
    var horizontalPanCandles by remember(timeframe) { mutableStateOf(0f) }
    // Pixel translation lets the user physically drag the plotted structure
    // left/right instead of merely selecting and refitting another candle window.
    var horizontalPanPixels by remember(timeframe) { mutableStateOf(0f) }
    var verticalPanFraction by remember(timeframe) { mutableStateOf(0f) }
    // Manual drawings are independent for each timeframe and never feed the trading engine.
    var drawingTool by remember(timeframe) { mutableStateOf("NONE") }
    val manualLevelPrice = selectedPivot?.price
    val manualLevelPivotIndex = selectedPivot?.index ?: -1
    val manualLevelIsHigh = selectedPivot?.isHigh
    var selectedManualLine by remember(timeframe) { mutableIntStateOf(-1) }
    var previewTrendStart by remember(timeframe) { mutableStateOf<ManualStructurePoint?>(null) }
    var previewTrendPoint by remember(timeframe) { mutableStateOf<ManualStructurePoint?>(null) }
    val manualLines = remember(timeframe) { mutableStateListOf<ManualStructureLine>() }
    data class SwingPoint(val index: Int, val price: Double, val high: Boolean)
    // The structure chart uses one canonical source of confirmed candle
    // pivots. Do not mix Rule 3 events or trend-origin markers into this
    // sequence: those are separate signals and can create duplicate or
    // out-of-order Support/Resistance dots.
    val rawPivots = MarketPulseStep12Engine.confirmedSwingsForChart(data)
        .filter { it.index in data.indices }
        .sortedWith(compareBy<Step12Swing> { it.index }.thenBy { if (it.high) 1 else 0 })

    // Keep the most extreme pivot when several consecutive pivots have the
    // same side. The displayed structure must alternate Low -> High -> Low
    // or High -> Low -> High, with each retained point connected in time.
    val alternatingPivots = mutableListOf<Step12Swing>()
    rawPivots.forEach { candidate ->
        val previous = alternatingPivots.lastOrNull()
        if (previous == null || previous.high != candidate.high) {
            alternatingPivots += candidate
        } else {
            val replace = if (candidate.high) {
                candidate.price > previous.price
            } else {
                candidate.price < previous.price
            }
            if (replace) alternatingPivots[alternatingPivots.lastIndex] = candidate
        }
    }
    // Default to 120 candles; pinch horizontally to widen/narrow the
    // visible candle window and drag to pan through loaded history.
    val visibleCount = (120f / horizontalZoom).toInt().coerceIn(12, data.size)
    val maxPan = (data.size - visibleCount).coerceAtLeast(0)
    val panOffset = horizontalPanCandles.toInt().coerceIn(0, maxPan)
    val visibleEndExclusive = (data.size - panOffset).coerceIn(visibleCount, data.size)
    val visibleStart = (visibleEndExclusive - visibleCount).coerceAtLeast(0)
    val visibleData = data.subList(visibleStart, visibleEndExclusive)
    val visiblePoints = alternatingPivots
        .filter { it.index in visibleStart until visibleEndExclusive }
        .map { SwingPoint(it.index, it.price, it.high) }

    Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = background)) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val trendName = when (analysis.trend.uppercase(Locale.US)) {
                "UPTREND" -> "UP TREND"
                "DOWNTREND" -> "DOWN TREND"
                else -> "TREND WAITING"
            }
            val trendColor = if (analysis.trend.equals("UPTREND", true)) supportColor else resistanceColor
            val originDescription = analysis.trendStartLevel?.let {
                "Origin: ${String.format(Locale.US, "%.2f", it)}"
            } ?: "Origin: waiting for confirmation"
            Text(
                "$trendName  •  $originDescription",
                color = trendColor,
                style = MaterialTheme.typography.labelMedium
            )
            Text("CONNECTED SWING STRUCTURE + SEPARATE HIGH/HIGH & LOW/LOW LINES", color = Color(0xFFE8EEF8), style = MaterialTheme.typography.labelMedium)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { drawingTool = if (drawingTool == "TREND") "NONE" else "TREND" },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF263448), contentColor = Color.White)
                    ) { Text("TREND LINE", color = Color.White, fontWeight = FontWeight.Bold) }
                    Button(
                        onClick = { drawingTool = if (drawingTool == "HORIZONTAL") "NONE" else "HORIZONTAL" },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF263448), contentColor = Color.White)
                    ) { Text("HORIZONTAL", color = Color.White, fontWeight = FontWeight.Bold) }
                }
                Button(
                    onClick = { drawingTool = if (drawingTool == "LEVEL") "NONE" else "LEVEL" },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (drawingTool == "LEVEL") Color(0xFF087F5B) else Color(0xFF174B62),
                        contentColor = Color.White
                    )
                ) { Text("SET PRICE LEVEL", color = Color.White, fontWeight = FontWeight.ExtraBold) }
            }
            if (manualLines.isNotEmpty() || manualLevelPrice != null) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                    if (manualLines.isNotEmpty()) {
                        Button(
                            onClick = {
                                manualLines.removeAt(manualLines.lastIndex)
                                selectedManualLine = -1
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF8A5A28),
                                contentColor = Color.White
                            ),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
                        ) { Text("DELETE LAST LINE", color = Color.White, fontWeight = FontWeight.Bold) }
                    }
                    if (manualLevelPrice != null) {
                        Button(
                            onClick = { onPivotSelected(null) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF8A5A28),
                                contentColor = Color.White
                            ),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
                        ) { Text("DELETE MARKER", color = Color.White, fontWeight = FontWeight.Bold) }
                    }
                    Button(
                        onClick = {
                            manualLines.clear()
                            onPivotSelected(null)
                            selectedManualLine = -1
                            previewTrendPoint = null
                            previewTrendStart = null
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFFB3263A),
                            contentColor = Color.White
                        ),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
                    ) { Text("CLEAR ALL", color = Color.White, fontWeight = FontWeight.Bold) }
                    }
                }
            }
            Text(
                if (drawingTool == "TREND") "Ek ungali se line ko drag karke banayein; end handles se angle/length aur beech se poori line adjust karein"
                else if (drawingTool == "HORIZONTAL") "Horizontal Line: jis price par line chahiye, chart par tap karein"
                else if (drawingTool == "LEVEL") "SET LEVEL: chart par tap karein; circle ka center exact price anchor hai. UPSIDE/DOWNSIDE se arrow direction chunein"
                else "Drawing ke liye upar se line tool chunein",
                color = Color(0xFF9AA9BF), style = MaterialTheme.typography.labelSmall
            )
            if (visibleData.size < 2) {
                Box(Modifier.fillMaxWidth().height(220.dp), contentAlignment = Alignment.Center) {
                    Text("Waiting for price data…", color = Color(0xFF9AA9BF))
                }
            } else if (visiblePoints.size < 2) {
                Box(Modifier.fillMaxWidth().height(220.dp), contentAlignment = Alignment.Center) {
                    Text("Waiting for two alternating confirmed High/Low points…", color = Color(0xFF9AA9BF))
                }
            } else {
                val currentMarketPrice = livePrice ?: data.lastOrNull()?.close
                // Scale the structure by its own confirmed pivot levels, not by
                // every candle wick in the entire loaded history. Otherwise one
                // distant historical extreme compresses all recent pivots into
                // a thin horizontal strip. Include live price for the moving tip.
                // Include every visible candle wick in the vertical price scale.
                // Pivot-only scaling distorted the price mapped from a manual tap.
                val structurePrices = visiblePoints.map { it.price } +
                    visibleData.flatMap { listOf(it.high, it.low) } +
                    listOfNotNull(currentMarketPrice) +
                    listOfNotNull(analysis.trendStartLevel)
                val low = structurePrices.minOrNull() ?: visibleData.minOf { it.low }
                val high = structurePrices.maxOrNull() ?: visibleData.maxOf { it.high }
                val baseRange = (high - low).coerceAtLeast(max(abs(high) * 0.000001, 0.0000001))
                val paddedBaseRange = baseRange * 1.24
                val zoomedRange = paddedBaseRange / verticalZoom.coerceIn(1f, 8f)
                val verticalCenter = (high + low) / 2.0 + verticalPanFraction * paddedBaseRange
                val chartLow = verticalCenter - zoomedRange / 2.0
                val chartHigh = verticalCenter + zoomedRange / 2.0
                val range = (chartHigh - chartLow).coerceAtLeast(max(abs(chartHigh) * 0.000001, 0.0000001))

                // Two-finger pinch: horizontal spread changes candle count;
                // vertical spread changes price scale. Translating fingers pans.
                Canvas(
                    Modifier.fillMaxWidth().height(250.dp).pointerInput(data.size, drawingTool, manualLines.size, horizontalPanPixels, verticalPanFraction, horizontalZoom, verticalZoom) {
                        awaitEachGesture {
                            val firstDown = awaitFirstDown(
                                requireUnconsumed = false,
                                pass = PointerEventPass.Initial
                            )
                            // Claim the gesture at the chart before LazyColumn's
                            // scroll handler receives it. This keeps the app page still.
                            firstDown.consume()
                            val drawStart = firstDown.position
                            var drawEnd = drawStart
                            if (drawingTool == "TREND") {
                                val l0 = 8.dp.toPx()
                                val b0 = size.height - 12.dp.toPx()
                                val w0 = (size.width - 16.dp.toPx()).coerceAtLeast(1f)
                                val h0 = (size.height - 24.dp.toPx()).coerceAtLeast(1f)
                                previewTrendStart = ManualStructurePoint(
                                    visibleStart.toDouble() +
                                        ((drawStart.x - l0 - horizontalPanPixels) / w0).coerceIn(0f,1f).toDouble() *
                                        (visibleData.size - 1).coerceAtLeast(1).toDouble(),
                                    chartLow + ((b0-drawStart.y)/h0).coerceIn(0f,1f).toDouble()*range
                                )
                            }
                            var editingLineIndex = -1
                            var editingFirstEndpoint = false
                            var editingWholeLine = false
                            if (drawingTool == "TREND") {
                                val l = 8.dp.toPx()
                                val r = size.width - 8.dp.toPx()
                                val t = 12.dp.toPx()
                                val b = size.height - 12.dp.toPx()
                                val w = (r - l).coerceAtLeast(1f)
                                val h = (b - t).coerceAtLeast(1f)
                                fun screenPoint(index: Double, price: Double) = Offset(
                                    l + ((index - visibleStart) / (visibleData.size - 1).coerceAtLeast(1)).toFloat() * w + horizontalPanPixels,
                                    b - ((price - chartLow) / range).toFloat() * h
                                )
                                var nearest = Float.MAX_VALUE
                                manualLines.forEachIndexed { i, line ->
                                    if (line.kind == "TREND") {
                                        val p1 = screenPoint(line.firstIndex, line.firstPrice)
                                        val p2 = screenPoint(line.secondIndex, line.secondPrice)
                                        val d1 = (p1 - drawStart).getDistance()
                                        val d2 = (p2 - drawStart).getDistance()
                                        val segment = p2 - p1
                                        val len2 = segment.x * segment.x + segment.y * segment.y
                                        val projection = if (len2 < 0.001f) 0f else
                                            (((drawStart.x-p1.x)*segment.x+(drawStart.y-p1.y)*segment.y)/len2).coerceIn(0f,1f)
                                        val nearestOnLine = Offset(p1.x+projection*segment.x,p1.y+projection*segment.y)
                                        val bodyDistance = (nearestOnLine-drawStart).getDistance()
                                        if (d1 < nearest && d1 <= 30.dp.toPx()) {
                                            nearest=d1; editingLineIndex=i; editingFirstEndpoint=true
                                        }
                                        if (d2 < nearest && d2 <= 30.dp.toPx()) {
                                            nearest=d2; editingLineIndex=i; editingFirstEndpoint=false
                                        }
                                        if (bodyDistance < nearest && bodyDistance <= 20.dp.toPx()) {
                                            nearest=bodyDistance; editingLineIndex=i; editingWholeLine=true
                                        }
                                    }
                                }
                            }
                            var previousXDistance = 0f
                            var previousYDistance = 0f
                            var previousCentroid = Offset.Zero
                            var previousSingleX: Float? = null
                            var previousSingleY: Float? = null
                            var hasPreviousPair = false
                            do {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                // Consume every pointer movement in Initial pass so
                                // the parent LazyColumn cannot scroll with this drag.
                                event.changes.forEach { change ->
                                    if (change.pressed) change.consume()
                                }
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.size >= 2) {
                                    val p1 = pressed[0].position
                                    val p2 = pressed[1].position
                                    val xDistance = kotlin.math.abs(p1.x - p2.x).coerceAtLeast(1f)
                                    val yDistance = kotlin.math.abs(p1.y - p2.y).coerceAtLeast(1f)
                                    val centroid = Offset((p1.x + p2.x) / 2f, (p1.y + p2.y) / 2f)
                                    if (hasPreviousPair) {
                                        val xFactor = (xDistance / previousXDistance).coerceIn(0.80f, 1.25f)
                                        horizontalZoom = (horizontalZoom * xFactor).coerceIn(0.5f, 8f)
                                        val yFactor = (yDistance / previousYDistance).coerceIn(0.80f, 1.25f)
                                        verticalZoom = (verticalZoom * yFactor).coerceIn(0.5f, 8f)
                                        horizontalPanPixels = (horizontalPanPixels +
                                            (centroid.x - previousCentroid.x))
                                            .coerceIn(-size.width * 2f, size.width * 2f)
                                        verticalPanFraction = (verticalPanFraction +
                                            (centroid.y - previousCentroid.y) / size.height * 1.5f)
                                            .coerceIn(-2f, 2f)
                                    }
                                    previousXDistance = xDistance
                                    previousYDistance = yDistance
                                    previousCentroid = centroid
                                    previousSingleX = null
                                    previousSingleY = null
                                    hasPreviousPair = true
                                } else if (pressed.size == 1) {
                                    val currentPosition = pressed.first().position
                                    // In drawing mode, a one-finger gesture is reserved
                                    // for placing an anchor; it must not pan the chart.
                                    if (drawingTool != "NONE") {
                                        drawEnd = currentPosition
                                        if (editingLineIndex < 0 && drawingTool == "TREND") {
                                            val l = 8.dp.toPx()
                                            val b = size.height - 12.dp.toPx()
                                            val w = (size.width - 16.dp.toPx()).coerceAtLeast(1f)
                                            val h = (size.height - 24.dp.toPx()).coerceAtLeast(1f)
                                            val idx = visibleStart.toDouble() +
                                                ((currentPosition.x - l - horizontalPanPixels) / w).coerceIn(0f, 1f).toDouble() *
                                                (visibleData.size - 1).coerceAtLeast(1).toDouble()
                                            val price = chartLow +
                                                ((b - currentPosition.y) / h).coerceIn(0f, 1f).toDouble() * range
                                            previewTrendPoint = ManualStructurePoint(idx, price)
                                        }
                                        if (editingLineIndex >= 0) {
                                            val l = 8.dp.toPx()
                                            val r = size.width - 8.dp.toPx()
                                            val t = 12.dp.toPx()
                                            val b = size.height - 12.dp.toPx()
                                            val w = (r - l).coerceAtLeast(1f)
                                            val h = (b - t).coerceAtLeast(1f)
                                            val index = visibleStart.toDouble() +
                                                ((currentPosition.x - l - horizontalPanPixels) / w)
                                                    .coerceIn(0f, 1f).toDouble() *
                                                (visibleData.size - 1).coerceAtLeast(1).toDouble()
                                            val price = chartLow +
                                                ((b - currentPosition.y) / h).coerceIn(0f, 1f).toDouble() * range
                                            val line = manualLines[editingLineIndex]
                                            if (editingWholeLine) {
                                                val startIndex = visibleStart.toDouble() +
                                                    ((drawStart.x-l-horizontalPanPixels)/w).coerceIn(0f,1f).toDouble() *
                                                    (visibleData.size-1).coerceAtLeast(1).toDouble()
                                                val startPrice = chartLow + ((b-drawStart.y)/h).coerceIn(0f,1f).toDouble()*range
                                                val dx=index-startIndex
                                                val dy=price-startPrice
                                                manualLines[editingLineIndex]=line.copy(
                                                    firstIndex=line.firstIndex+dx, secondIndex=line.secondIndex+dx,
                                                    firstPrice=line.firstPrice+dy, secondPrice=line.secondPrice+dy
                                                )
                                            } else if (editingFirstEndpoint) {
                                                manualLines[editingLineIndex]=line.copy(firstIndex=index,firstPrice=price)
                                            } else {
                                                manualLines[editingLineIndex]=line.copy(secondIndex=index,secondPrice=price)
                                            }
                                        }
                                        previousSingleX = currentPosition.x
                                        previousSingleY = currentPosition.y
                                        continue
                                    }
                                    val previousX = previousSingleX
                                    val previousY = previousSingleY
                                    if (previousX != null) {
                                        // Horizontal one-finger drag pans the timeline.
                                        horizontalPanPixels = (horizontalPanPixels +
                                            (currentPosition.x - previousX))
                                            .coerceIn(-size.width * 2f, size.width * 2f)
                                    }
                                    if (previousY != null) {
                                        // Vertical one-finger drag moves all plotted prices
                                        // up/down with the finger without changing scale.
                                        verticalPanFraction = (verticalPanFraction +
                                            (currentPosition.y - previousY) / size.height)
                                            .coerceIn(-1.5f, 1.5f)
                                    }
                                    previousSingleX = currentPosition.x
                                    previousSingleY = currentPosition.y
                                    hasPreviousPair = false
                                } else {
                                    previousSingleX = null
                                    previousSingleY = null
                                    hasPreviousPair = false
                                }
                            } while (event.changes.any { it.pressed })
                            if (drawingTool != "NONE") {
                                val leftPx = 8.dp.toPx()
                                val rightPx = size.width - 8.dp.toPx()
                                val topPx = 12.dp.toPx()
                                val bottomPx = size.height - 12.dp.toPx()
                                val plotWidth = (rightPx - leftPx).coerceAtLeast(1f)
                                val plotHeight = (bottomPx - topPx).coerceAtLeast(1f)
                                fun indexAt(position: Offset): Double =
                                    visibleStart.toDouble() +
                                        ((position.x - leftPx - horizontalPanPixels) / plotWidth)
                                            .coerceIn(0f, 1f).toDouble() *
                                        (visibleData.size - 1).coerceAtLeast(1).toDouble()
                                fun priceAt(position: Offset): Double =
                                    chartLow + ((bottomPx - position.y) / plotHeight)
                                        .coerceIn(0f, 1f).toDouble() * range
                                if (editingLineIndex >= 0) {
                                    // A tap on an existing trend line selects it; a drag
                                    // edits the same line. Keep the selection after release
                                    // so its handles remain available for the next adjustment.
                                    selectedManualLine = editingLineIndex
                                } else {
                                    val firstIndex = indexAt(drawStart)
                                    val firstPrice = priceAt(drawStart)
                                    val secondIndex = indexAt(drawEnd)
                                    val secondPrice = priceAt(drawEnd)
                                    if (drawingTool == "LEVEL") {
                                        // Set Level snaps ONLY to an actual confirmed support/resistance pivot.
                                        // A free tap between pivots must not create a false anchor.
                                        val tappedPivot = visiblePoints.map { pivot ->
                                            val x = leftPx + ((pivot.index - visibleStart).toFloat() /
                                                (visibleData.size - 1).coerceAtLeast(1)) * plotWidth + horizontalPanPixels
                                            val y = bottomPx - ((pivot.price - chartLow) / range).toFloat() * plotHeight
                                            val dx = x - drawStart.x
                                            val dy = y - drawStart.y
                                            pivot to kotlin.math.sqrt(dx * dx + dy * dy)
                                        }.minByOrNull { it.second }
                                            ?.takeIf { it.second <= 30.dp.toPx() }?.first
                                        if (tappedPivot != null) {
                                            onPivotSelected(ManualPivotSelection(tappedPivot.index, tappedPivot.price, tappedPivot.high))
                                            selectedManualLine = -1
                                        }
                                    } else if (drawingTool == "HORIZONTAL") {
                                        manualLines += ManualStructureLine("HORIZONTAL", firstIndex, firstPrice, firstIndex, firstPrice)
                                    } else if (kotlin.math.abs(secondIndex-firstIndex)>=0.25 ||
                                        kotlin.math.abs(secondPrice-firstPrice)>0.000001) {
                                        manualLines += ManualStructureLine("TREND", firstIndex, firstPrice, secondIndex, secondPrice)
                                        selectedManualLine = manualLines.lastIndex
                                    }
                                }
                                previewTrendPoint = null
                                previewTrendStart = null
                            }
                        }
                    }
                ) {
                    val left = 8.dp.toPx()
                    val right = size.width - 8.dp.toPx()
                    val top = 12.dp.toPx()
                    val bottom = size.height - 12.dp.toPx()
                    val width = right - left
                    val height = bottom - top
                    for (i in 0..4) {
                        val y = top + height * i / 4f
                        drawLine(grid, Offset(left, y), Offset(right, y), 1.dp.toPx())
                    }
                    fun point(swing: SwingPoint): Offset {
                        val xFraction = (swing.index - visibleStart).toFloat() /
                            (visibleData.size - 1).coerceAtLeast(1)
                        val yFraction = ((swing.price - chartLow) / range).toFloat()
                        // Do not clamp off-screen prices to the chart border.
                        // Clamping makes every pivot outside the viewport pile up
                        // along the top/bottom edge during vertical panning.
                        return Offset(
                            left + xFraction * width + horizontalPanPixels,
                            bottom - yFraction * height
                        )
                    }
                    // User-drawn lines are rendered in price/time coordinates, so they
                    // stay attached to their chart points while zooming and panning.
                    fun manualPoint(index: Double, price: Double): Offset {
                        val xFraction = (index - visibleStart) / (visibleData.size - 1).coerceAtLeast(1)
                        val yFraction = (price - chartLow) / range
                        return Offset(
                            left + xFraction.toFloat() * width + horizontalPanPixels,
                            bottom - yFraction.toFloat() * height
                        )
                    }
                    if (drawingTool == "TREND" && previewTrendStart != null && previewTrendPoint != null) {
                        val p1 = manualPoint(previewTrendStart!!.index, previewTrendStart!!.price)
                        val p2 = manualPoint(previewTrendPoint!!.index, previewTrendPoint!!.price)
                        drawLine(Color(0xFFB66BFF), p1, p2, 2.dp.toPx())
                        drawCircle(Color.White, 7.dp.toPx(), p1)
                        drawCircle(Color(0xFFB66BFF), 4.dp.toPx(), p1)
                        drawCircle(Color.White, 7.dp.toPx(), p2)
                        drawCircle(Color(0xFFB66BFF), 4.dp.toPx(), p2)
                    }
                    manualLevelPrice?.let { level ->
                        val pivotIndex = manualLevelPivotIndex
                        val markerPoint = if (pivotIndex >= 0) manualPoint(pivotIndex.toDouble(), level) else null
                        markerPoint?.let { center ->
                            // Support Low = green upward marker; Resistance High = red downward marker.
                            val isSupportPivot = manualLevelIsHigh == false
                            val arrowColor = if (isSupportPivot) Color(0xFF18C98B) else Color(0xFFFF5364)
                            // Only one directional arrow is drawn at the selected confirmed pivot.
                            val direction = if (isSupportPivot) -1f else 1f
                            val shaft = 13.dp.toPx()
                            val wing = 7.dp.toPx()
                            val stroke = 3.5.dp.toPx()
                            val tip = Offset(center.x, center.y + direction * shaft)
                            val tail = Offset(center.x, center.y - direction * shaft)
                            drawLine(arrowColor, tail, tip, stroke)
                            drawLine(arrowColor, tip, Offset(tip.x - wing, tip.y - direction * wing), stroke)
                            drawLine(arrowColor, tip, Offset(tip.x + wing, tip.y - direction * wing), stroke)
                        }
                    }
                    manualLines.forEachIndexed { lineIndex, line ->
                        val first = manualPoint(line.firstIndex, line.firstPrice)
                        val anchorSecond = manualPoint(line.secondIndex, line.secondPrice)
                        val rayEnd = if (line.kind == "HORIZONTAL") {
                            Offset(right + horizontalPanPixels, first.y)
                        } else {
                            val dx=line.secondIndex-line.firstIndex
                            val dy=line.secondPrice-line.firstPrice
                            val endIndex=visibleEndExclusive-1.0
                            val extendedPrice=if(kotlin.math.abs(dx)<0.000001) line.secondPrice
                                else line.firstPrice+dy/dx*(endIndex-line.firstIndex)
                            manualPoint(endIndex,extendedPrice)
                        }
                        val color=if(line.kind=="HORIZONTAL") Color(0xFFFFC16B) else Color(0xFFB66BFF)
                        drawLine(color,first,rayEnd,2.dp.toPx())
                        if(line.kind=="TREND" && (drawingTool=="TREND" || selectedManualLine==lineIndex)){
                            drawCircle(Color.White,8.dp.toPx(),first)
                            drawCircle(color,5.dp.toPx(),first)
                            drawCircle(Color.White,8.dp.toPx(),anchorSecond)
                            drawCircle(color,5.dp.toPx(),anchorSecond)
                        }
                    }
                    // Keep the original purple zigzag connecting alternating confirmed highs and lows.
                    visiblePoints.zipWithNext().forEach { (first, second) ->
                        drawLine(structureColor, point(first), point(second), 3.dp.toPx())
                    }
                    // Also draw independent, thin guides: resistance high-to-high and support low-to-low.
                    // These additional guides do not replace the original connected swing structure.
                    visiblePoints.filter { it.high }.zipWithNext().forEach { (first, second) ->
                        drawLine(resistanceColor, point(first), point(second), 1.5.dp.toPx())
                    }
                    visiblePoints.filter { !it.high }.zipWithNext().forEach { (first, second) ->
                        drawLine(supportColor, point(first), point(second), 1.5.dp.toPx())
                    }
                    visiblePoints.forEach { swing ->
                        drawCircle(
                            if (swing.high) resistanceColor else supportColor,
                            radius = 3.dp.toPx(),
                            center = point(swing)
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text("● RESISTANCE (High)", color = resistanceColor, style = MaterialTheme.typography.labelSmall)
                    Text("● SUPPORT (Low)", color = supportColor, style = MaterialTheme.typography.labelSmall)
                }
                Text(
                    "Recent 120 candles • Confirmed High/Low pivots + live price extension",
                    color = Color(0xFF9AA9BF),
                    style = MaterialTheme.typography.labelSmall
                )
                if (selectedPivot == null) {
                    Text("SET LEVEL चुनें और किसी CONFIRMED SUPPORT (LOW) या RESISTANCE (HIGH) बिंदु को टैप करें। नीचे Dashboard उसी Pivot से सभी Pressure की गणना करेगा.",
                        color = Color(0xFF9AA9BF), style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
private fun TrendPressurePanel(
    report: Step12Analysis,
    timeframe: String,
    candles: List<Candle>,
    positionState: PositionEngineState,
    selectedPivot: ManualPivotSelection?
) {
    val accent = Color(0xFF55D6BE)
    val muted = Color(0xFF9FB0C8)
    val panel = Color(0xFF111827)

    // Closed-candle counts remain confirmed historical counts.
    val activeTrendCandles = remember(selectedPivot, candles) {
        val start = selectedPivot?.index?.coerceIn(0, candles.size) ?: candles.size
        candles.drop(start).filter { it.isClosed }
    }
    val totalTrendCandles = activeTrendCandles.size
    val greenCandles = activeTrendCandles.count { it.close > it.open }
    val redCandles = activeTrendCandles.count { it.close < it.open }
    val dojiCandles = activeTrendCandles.count { it.close == it.open }

    // Pressure display includes the currently forming candle as well as all
    // closed candles from the active trend origin. Binance kline updates refresh
    // its OHLC values while the candle is live, so these cards update intrabar.
    val liveTrendCandles = remember(selectedPivot, candles) {
        val start = selectedPivot?.index?.coerceIn(0, candles.size) ?: candles.size
        candles.drop(start).distinctBy { it.time }.sortedBy { it.time }
    }
    fun pressureFor(group: List<Candle>): Pair<Double, Double> {
        var buy = 0.0
        var sell = 0.0
        var count = 0
        group.forEach { candle ->
            val range = (candle.high - candle.low).coerceAtLeast(0.0)
            if (range <= 0.0 || candle.close == candle.open) return@forEach
            val body = abs(candle.close - candle.open)
            val upperWick = (candle.high - max(candle.open, candle.close)).coerceAtLeast(0.0)
            val lowerWick = (min(candle.open, candle.close) - candle.low).coerceAtLeast(0.0)
            val green = candle.close > candle.open
            val buyers = if (green) body + lowerWick else lowerWick
            val sellers = if (green) upperWick else body + upperWick
            buy += buyers / range * 100.0
            sell += sellers / range * 100.0
            count++
        }
        return if (count == 0) 0.0 to 0.0 else (buy / count) to (sell / count)
    }
    val liveGreenCandles = liveTrendCandles.filter { it.close > it.open }
    val liveRedCandles = liveTrendCandles.filter { it.close < it.open }
    val liveGreenPressure = pressureFor(liveGreenCandles)
    val liveRedPressure = pressureFor(liveRedCandles)
    val liveOverallPressure = pressureFor(liveTrendCandles.filter { it.close != it.open })
    val liveCandleInProgress = liveTrendCandles.lastOrNull()?.takeIf { !it.isClosed }

    val tradeSetup = remember(report, candles) {
        MarketPulseTradeSetupEngine.evaluate(candles, report)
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
                    Text("PIVOT-BASED ANALYSIS • $timeframe", color = accent, style = MaterialTheme.typography.labelSmall)
                    if (selectedPivot == null) {
                        Text("Select a confirmed Support (Low) or Resistance (High) marker on the chart.", color = muted)
                    } else {
                        Text(
                            "Connected: ${if (selectedPivot.isHigh) "RESISTANCE HIGH" else "SUPPORT LOW"} • Price: ${price(selectedPivot.price)}",
                            color = Color.White
                        )
                        Text(
                            if (selectedPivot.isHigh) "DOWNTREND • RED CANDLES are counted separately from GREEN"
                            else "UPTREND • GREEN CANDLES are counted separately from RED",
                            color = muted
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column {
                            Text("PIVOT PRICE", color = muted, style = MaterialTheme.typography.labelSmall)
                            Text(price(selectedPivot?.price), color = Color.White, style = MaterialTheme.typography.titleMedium)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("CLOSED CANDLES FROM PIVOT", color = muted, style = MaterialTheme.typography.labelSmall)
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
                    border = androidx.compose.foundation.BorderStroke(1.dp, titleColor.copy(alpha = 0.55f)),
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

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("LIVE CANDLE PRESSURE", color = accent, style = MaterialTheme.typography.titleSmall)
                Text(
                    if (liveCandleInProgress != null) "● LIVE" else "● CLOSED",
                    color = if (liveCandleInProgress != null) accent else muted,
                    style = MaterialTheme.typography.labelSmall
                )
            }
            PressurePair("GREEN CANDLES • BUY / SELL", liveGreenPressure.first, liveGreenPressure.second, accent)
            PressurePair("RED CANDLES • BUY / SELL", liveRedPressure.first, liveRedPressure.second, Color(0xFFFF7185))

            Text("OVERALL PRESSURE • GREEN + RED", color = accent, style = MaterialTheme.typography.titleSmall)
            Card(
                colors = CardDefaults.cardColors(containerColor = panel),
                border = androidx.compose.foundation.BorderStroke(1.dp, accent.copy(alpha = 0.65f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Total Buying Pressure", color = accent)
                        Text(pct(liveOverallPressure.first), color = Color.White)
                    }
                    LinearProgressIndicator(
                        progress = { (liveOverallPressure.first / 100.0).toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = accent,
                        trackColor = Color(0xFF263548)
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Total Selling Pressure", color = Color(0xFFFF7185))
                        Text(pct(liveOverallPressure.second), color = Color.White)
                    }
                    LinearProgressIndicator(
                        progress = { (liveOverallPressure.second / 100.0).toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = Color(0xFFFF7185),
                        trackColor = Color(0xFF263548)
                    )
                    Text(
                        "BUY + SELL = ${(liveOverallPressure.first + liveOverallPressure.second).roundToInt()}% • " +
                            (if (liveOverallPressure.first > liveOverallPressure.second) "BUYERS"
                            else if (liveOverallPressure.second > liveOverallPressure.first) "SELLERS" else "BALANCED"),
                        color = Color.White,
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "Live strength: ${classifyPressure(liveOverallPressure.first).displayName()} BUY / " +
                            "${classifyPressure(liveOverallPressure.second).displayName()} SELL",
                        color = muted,
                        style = MaterialTheme.typography.bodySmall
                    )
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
                "Pressure: 0–59% Weak • 60–79% Medium • 80–100% Strong",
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
