package com.aglayugtech.trading

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.Dispatchers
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

enum class PressureStrength {
    WEAK, MEDIUM, STRONG
}

private fun classifyPressure(value: Double): PressureStrength = when {
    value >= 85.0 -> PressureStrength.STRONG
    value >= 61.0 -> PressureStrength.MEDIUM
    else -> PressureStrength.WEAK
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
    val activeSwingIndices: List<Int> = emptyList()
)

internal data class Step12Swing(
    val index: Int,
    val price: Double,
    val high: Boolean
)

object MarketPulseStep12Engine {
    private const val LEFT_BARS = 2
    private const val RIGHT_BARS = 3

    fun analyze(candles: List<Candle>): Step12Analysis {
        if (candles.size < LEFT_BARS + RIGHT_BARS + 5) {
            return empty("Waiting for enough candles to confirm trend structure")
        }

        val swings = confirmedSwings(candles)
        val highs = swings.filter { it.high }
        val lows = swings.filter { !it.high }

        if (highs.size < 2 || lows.size < 2) {
            return empty("Waiting for two confirmed swing highs and lows")
        }

        val previousHigh = highs[highs.lastIndex - 1]
        val latestHigh = highs.last()
        val previousLow = lows[lows.lastIndex - 1]
        val latestLow = lows.last()

        val higherHigh = latestHigh.price > previousHigh.price
        val higherLow = latestLow.price > previousLow.price
        val lowerHigh = latestHigh.price < previousHigh.price
        val lowerLow = latestLow.price < previousLow.price

        // Step 1: chronological, locked-reference structure engine.
        // A new structure decision is made only after a confirmed High AND
        // a confirmed Low have both formed after the previous reference pair.
        // A one-sided shift never changes the active trend or its origin.
        var confirmedDirection = ""
        var confirmedStartIndex = 0
        var confirmedStartLevel = candles.first().close
        val originHistory = mutableListOf<TrendOrigin>()

        val chronological = swings.sortedBy { it.index }
        val seenHighs = mutableListOf<Step12Swing>()
        val seenLows = mutableListOf<Step12Swing>()
        var referenceHigh: Step12Swing? = null
        var referenceLow: Step12Swing? = null
        var candidateHigh: Step12Swing? = null
        var candidateLow: Step12Swing? = null

        chronological.forEach { swing ->
            if (confirmedDirection.isEmpty()) {
                if (swing.high) seenHighs += swing else seenLows += swing

                // Bootstrap from the most recent pair of confirmed highs/lows.
                // Do not label a trend until BOTH sides agree.
                if (seenHighs.size >= 2 && seenLows.size >= 2) {
                    val priorHigh = seenHighs[seenHighs.lastIndex - 1]
                    val latestHigh = seenHighs.last()
                    val priorLow = seenLows[seenLows.lastIndex - 1]
                    val latestLow = seenLows.last()
                    val initialDirection = when {
                        latestHigh.price > priorHigh.price && latestLow.price > priorLow.price -> "UPTREND"
                        latestHigh.price < priorHigh.price && latestLow.price < priorLow.price -> "DOWNTREND"
                        else -> ""
                    }
                    if (initialDirection.isNotEmpty()) {
                        confirmedDirection = initialDirection
                        referenceHigh = latestHigh
                        referenceLow = latestLow
                        confirmedStartIndex =
                            if (initialDirection == "UPTREND") latestLow.index else latestHigh.index
                        confirmedStartLevel =
                            if (initialDirection == "UPTREND") latestLow.price else latestHigh.price
                        originHistory += TrendOrigin(
                            initialDirection, confirmedStartIndex, confirmedStartLevel
                        )
                    }
                }
                return@forEach
            }

            val baseHigh = referenceHigh ?: return@forEach
            val baseLow = referenceLow ?: return@forEach
            val pairStartIndex = max(baseHigh.index, baseLow.index)

            // Ignore pivots that belong to the previous reference pair.
            if (swing.index <= pairStartIndex) return@forEach

            if (swing.high) {
                // Keep the newest confirmed resistance candidate after the reference pair.
                candidateHigh = swing
            } else {
                // Keep the newest confirmed support candidate after the reference pair.
                candidateLow = swing
            }

            val newHigh = candidateHigh ?: return@forEach
            val newLow = candidateLow ?: return@forEach

            // Both candidates must be newer than BOTH locked references.
            if (newHigh.index <= pairStartIndex || newLow.index <= pairStartIndex) return@forEach

            val highHigher = newHigh.price > baseHigh.price
            val lowHigher = newLow.price > baseLow.price
            val highLower = newHigh.price < baseHigh.price
            val lowLower = newLow.price < baseLow.price

            val confirmedNext = when (confirmedDirection) {
                "UPTREND" -> when {
                    highLower && lowLower -> "DOWNTREND"
                    highHigher && lowHigher -> "UPTREND"
                    else -> ""
                }
                "DOWNTREND" -> when {
                    highHigher && lowHigher -> "UPTREND"
                    highLower && lowLower -> "DOWNTREND"
                    else -> ""
                }
                else -> ""
            }

            if (confirmedNext.isNotEmpty()) {
                val changedDirection = confirmedNext != confirmedDirection
                if (changedDirection) {
                    // The new trend starts at the confirmed pattern extreme:
                    // LH for a new downtrend, HL for a new uptrend.
                    val origin = if (confirmedNext == "DOWNTREND") newHigh else newLow
                    confirmedDirection = confirmedNext
                    confirmedStartIndex = origin.index
                    confirmedStartLevel = origin.price
                    originHistory += TrendOrigin(
                        confirmedNext, origin.index, origin.price
                    )
                }

                // Advance both locked references together only after both sides agree.
                referenceHigh = newHigh
                referenceLow = newLow
                candidateHigh = null
                candidateLow = null
            }
        }

        val trend: String
        val state: String
        val startIndex: Int
        val startLevel: Double?
        when {
            confirmedDirection.isNotEmpty() -> {
                trend = confirmedDirection
                startIndex = confirmedStartIndex
                startLevel = confirmedStartLevel
                state = when {
                    confirmedDirection == "UPTREND" && higherHigh && higherLow ->
                        "Confirmed • Higher High + Higher Low"
                    confirmedDirection == "DOWNTREND" && lowerHigh && lowerLow ->
                        "Confirmed • Lower High + Lower Low"
                    else -> "Confirmed trend retained • waiting for both-level reversal"
                }
            }
            else -> {
                trend = "WAIT / STRUCTURE MIXED"
                state = "No confirmed trend • waiting for HH+HL or LH+LL"
                startIndex = minOf(latestHigh.index, latestLow.index)
                startLevel = null
            }
        }

        // Step 2: average each candle's buyer/seller share separately,
        // starting from the currently identified trend-origin candle.
        val segmentStart = startIndex.coerceIn(0, candles.lastIndex)
        val trendCandles = candles.subList(segmentStart, candles.size)
        val pressure = calculatePressureAverages(trendCandles)

        val alignedAverage = when (trend) {
            "UPTREND" -> pressure.first
            "DOWNTREND" -> pressure.second
            else -> 0.0
        }

        val pressureText = when (trend) {
            "UPTREND" ->
                "${classifyPressure(pressure.first).displayName()} BUYING PRESSURE"
            "DOWNTREND" ->
                "${classifyPressure(pressure.second).displayName()} SELLING PRESSURE"
            else -> "Not classified"
        }

        val currentPrice = candles.last().close
        val averageRange = candles.takeLast(50).map { (it.high - it.low).coerceAtLeast(0.0) }
            .average().takeIf { it.isFinite() && it > 0.0 } ?: currentPrice * 0.001
        val levelTolerance = max(averageRange * 0.35, currentPrice * 0.0005)
        val support = selectStructuralLevel(
            lows.filter { it.price < currentPrice }, currentPrice, levelTolerance, resistance = false
        )
        val resistance = selectStructuralLevel(
            highs.filter { it.price > currentPrice }, currentPrice, levelTolerance, resistance = true
        )
        // Keep legacy BSL/SSL outputs for downstream compatibility.
        val bsl = resistance
        val ssl = support

        val dominantSide = when {
            pressure.first > pressure.second -> "BUYERS"
            pressure.second > pressure.first -> "SELLERS"
            else -> "BALANCED"
        }

        return Step12Analysis(
            trend = trend,
            trendState = state,
            trendStartIndex = startIndex,
            trendStartLevel = startLevel,
            historicalOrigins = (
                originHistory +
                    listOfNotNull(
                        startLevel?.let { originPrice ->
                            TrendOrigin(
                                direction = trend,
                                candleIndex = startIndex,
                                price = originPrice
                            )
                        }
                    )
                ).distinctBy { Triple(it.direction, it.candleIndex, it.price) },
            supportLevel = support,
            resistanceLevel = resistance,
            buyingPercent = pressure.first,
            sellingPercent = pressure.second,
            buyingSignal = classifyPressure(pressure.first).displayName(),
            sellingSignal = classifyPressure(pressure.second).displayName(),
            dominantSide = dominantSide,
            pressure = pressureText,
            bsl = bsl,
            ssl = ssl,
            analyzedCandles = pressure.third,
            message = "Pressure averages use candles from the identified trend origin to the latest selected-timeframe candle. The live candle is provisional until it closes.",
            debugReferenceHigh = referenceHigh?.let { "${String.format(Locale.US, "%.4f", it.price)} • candle ${it.index + 1}" } ?: "—",
            debugReferenceLow = referenceLow?.let { "${String.format(Locale.US, "%.4f", it.price)} • candle ${it.index + 1}" } ?: "—",
            debugCandidateHigh = candidateHigh?.let { "${String.format(Locale.US, "%.4f", it.price)} • candle ${it.index + 1}" } ?: "—",
            debugCandidateLow = candidateLow?.let { "${String.format(Locale.US, "%.4f", it.price)} • candle ${it.index + 1}" } ?: "—",
            debugReversalStatus = when {
                confirmedDirection.isEmpty() ->
                    "WAITING FOR INITIAL CONFIRMED HH+HL / LH+LL"

                confirmedDirection == "UPTREND" -> {
                    val highShiftedDown = candidateHigh?.let {
                        referenceHigh != null && it.price < referenceHigh.price
                    } == true
                    val lowShiftedDown = candidateLow?.let {
                        referenceLow != null && it.price < referenceLow.price
                    } == true
                    when {
                        highShiftedDown && lowShiftedDown ->
                            "BEARISH LH+LL CONFIRMED"
                        highShiftedDown ->
                            "WAITING FOR LOWER LOW (SUPPORT SHIFT)"
                        lowShiftedDown ->
                            "WAITING FOR LOWER HIGH (RESISTANCE SHIFT)"
                        candidateHigh != null || candidateLow != null ->
                            "CANDIDATE PRESENT • NO BEARISH SHIFT YET"
                        else -> "UPTREND ACTIVE • NO REVERSAL CANDIDATE"
                    }
                }

                confirmedDirection == "DOWNTREND" -> {
                    val highShiftedUp = candidateHigh?.let {
                        referenceHigh != null && it.price > referenceHigh.price
                    } == true
                    val lowShiftedUp = candidateLow?.let {
                        referenceLow != null && it.price > referenceLow.price
                    } == true
                    when {
                        highShiftedUp && lowShiftedUp ->
                            "BULLISH HL+HH CONFIRMED"
                        highShiftedUp ->
                            "WAITING FOR HIGHER LOW (SUPPORT SHIFT)"
                        lowShiftedUp ->
                            "WAITING FOR HIGHER HIGH (RESISTANCE SHIFT)"
                        candidateHigh != null || candidateLow != null ->
                            "CANDIDATE PRESENT • NO BULLISH SHIFT YET"
                        else -> "DOWNTREND ACTIVE • NO REVERSAL CANDIDATE"
                    }
                }

                else -> "WAITING FOR STRUCTURE"
            },
            activeSwingIndices = swings
                .filter { it.index >= startIndex }
                .map { it.index }
        )
    }

    /**
     * Each candle contributes its own buyer/seller percentage.
     * The final values are arithmetic averages across valid candles.
     * Each valid candle's buyer + seller allocation equals 100%.
     */
    private fun calculatePressureAverages(
        candles: List<Candle>
    ): Triple<Double, Double, Int> {
        var buyingTotal = 0.0
        var sellingTotal = 0.0
        var count = 0

        candles.forEach { candle ->
            val range = (candle.high - candle.low).coerceAtLeast(0.0)
            if (range <= 0.0) return@forEach

            val body = abs(candle.close - candle.open)
            val upperWick =
                (candle.high - max(candle.open, candle.close)).coerceAtLeast(0.0)
            val lowerWick =
                (min(candle.open, candle.close) - candle.low).coerceAtLeast(0.0)

            val isGreen = candle.close >= candle.open
            val buyers = if (isGreen) body + lowerWick else lowerWick
            val sellers = if (isGreen) upperWick else body + upperWick

            buyingTotal += (buyers / range) * 100.0
            sellingTotal += (sellers / range) * 100.0
            count++
        }

        val buyingAverage = if (count == 0) 0.0
        else (buyingTotal / count).coerceIn(0.0, 100.0)

        val sellingAverage = if (count == 0) 0.0
        else (sellingTotal / count).coerceIn(0.0, 100.0)

        return Triple(buyingAverage, sellingAverage, count)
    }

    /** Return the nearest confirmed swing price without averaging wick prices. */
    private fun selectStructuralLevel(
        pivots: List<Step12Swing>,
        currentPrice: Double,
        tolerance: Double,
        resistance: Boolean
    ): Double? {
        if (pivots.isEmpty()) return null
        val eligible = if (resistance) pivots.filter { it.price > currentPrice }
            else pivots.filter { it.price < currentPrice }
        if (eligible.isEmpty()) return null
        return if (resistance) eligible.minByOrNull { it.price - currentPrice }?.price
            else eligible.minByOrNull { currentPrice - it.price }?.price
    }

    /**
     * One shared swing stream for both the trend engine and the structure chart.
     * Consecutive highs cannot appear without a confirmed low between them,
     * and consecutive lows cannot appear without a confirmed high between them.
     * If another pivot of the same type arrives before the opposite pivot,
     * retain only the more extreme pivot (higher high / lower low).
     */
    internal fun confirmedSwingsForChart(candles: List<Candle>): List<Step12Swing> =
        confirmedSwings(candles)

    private fun confirmedSwings(candles: List<Candle>): List<Step12Swing> {
        val raw = mutableListOf<Step12Swing>()
        // A pivot is eligible only when it has two earlier CLOSED candles
        // and three later CLOSED candles. An unfinished live candle never
        // participates in swing confirmation.
        val closed = candles.mapIndexedNotNull { index, candle ->
            if (candle.isClosed) index to candle else null
        }

        for (position in LEFT_BARS until closed.size - RIGHT_BARS) {
            val (index, current) = closed[position]
            val left = closed.subList(position - LEFT_BARS, position).map { it.second }
            val right = closed.subList(position + 1, position + RIGHT_BARS + 1).map { it.second }

            if (left.all { current.high > it.high } &&
                right.all { current.high > it.high }
            ) {
                raw += Step12Swing(index, current.high, true)
            }

            if (left.all { current.low < it.low } &&
                right.all { current.low < it.low }
            ) {
                raw += Step12Swing(index, current.low, false)
            }
        }

        // Enforce an alternating pivot sequence. A repeated same-side pivot
        // replaces the previous one only when it is more extreme.
        val alternating = mutableListOf<Step12Swing>()
        raw.sortedBy { it.index }.forEach { pivot ->
            val previous = alternating.lastOrNull()
            if (previous == null) {
                alternating += pivot
            } else if (previous.high == pivot.high) {
                val isMoreExtreme = if (pivot.high) {
                    pivot.price > previous.price
                } else {
                    pivot.price < previous.price
                }
                if (isMoreExtreme) alternating[alternating.lastIndex] = pivot
            } else {
                alternating += pivot
            }
        }
        return alternating
    }

    private fun empty(message: String) = Step12Analysis(
        trend = "WAITING",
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

class PublicMarketFeed {
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var tickerSocket: WebSocket? = null
    private var candleSocket: WebSocket? = null

    fun connect(
        symbol: String,
        timeframe: String,
        onPrice: (Double) -> Unit,
        onCandle: (Candle) -> Unit,
        onStatus: (String) -> Unit
    ) {
        close()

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
        tickerSocket = null
        candleSocket = null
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
                if (activeFeedKey == feedKey) {
                    candles = mergeCandleLists(candles, listOf(incoming))
                }
            },
            onStatus = { incomingStatus ->
                if (activeFeedKey == feedKey) status = incomingStatus
            }
        )

        onDispose { feed.close() }
    }

    LaunchedEffect(symbol, tf) {
        val requestSymbol = symbol
        val requestTf = tf
        val requestKey = "$requestSymbol|$requestTf"
        activeFeedKey = requestKey
        // Do not show the previous timeframe's candles/analysis while loading.
        candles = emptyList()
        error = null
        status = "Loading $requestTf history…"
        try {
            val history = feed.candles(requestSymbol, requestTf)
            // Ignore a late REST response if the user has already changed
            // symbol or timeframe. Preserve websocket candles received meanwhile.
            if (activeFeedKey == requestKey) {
                candles = mergeCandleLists(history, candles)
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
                                    candles = emptyList()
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
                        listOf("1m", "5m", "15m", "30m", "1h", "4h", "1d").forEach {
                            value ->
                            FilterChip(
                                selected = tf == value,
                                onClick = {
                                    activeFeedKey = "$symbol|$value"
                                    tf = value
                                    candles = emptyList()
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
                        analysis = fullReport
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
                        analysis = fullReport
                    )
                }

                item {
                    TrendPressurePanel(report = fullReport, timeframe = tf)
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

            // Display only the active origin and the immediately previous
            // trend origin. The complete in-memory origin history is retained
            // by the analysis engine, but older levels are not all drawn at
            // once because that creates a cluttered chart.
            // Explicit null check keeps nullable Double? out of TrendOrigin.price.
            val activeOriginPrice: Double? = analysis.trendStartLevel
            val activeOrigin: TrendOrigin? =
                if (activeOriginPrice != null) {
                    TrendOrigin(
                        direction = analysis.trend,
                        candleIndex = analysis.trendStartIndex ?: -1,
                        price = activeOriginPrice
                    )
                } else {
                    null
                }
            // Show only the immediately previous confirmed trend origin plus
            // the active origin. Older origins remain in engine history, but
            // are intentionally not drawn together (prevents line clutter).
            val previousOrigin = analysis.historicalOrigins
                .asSequence()
                .filter { old ->
                    activeOrigin == null ||
                        old.candleIndex != activeOrigin.candleIndex ||
                        old.price != activeOrigin.price
                }
                .lastOrNull()
            val historicalOrigins = listOfNotNull(previousOrigin)

            // Only visible origin levels participate in chart scaling.
            val structuralPrices = listOfNotNull(previousOrigin?.price, activeOrigin?.price)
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

                // Only confirmed trend-origin references are drawn here.
                // Support/resistance remain available to the analysis engine
                // for two-level reversal confirmation, but are not separate
                // chart lines. This prevents duplicate/temporary S/R lines.
                // Previous confirmed origin is muted; active origin is bright.
                // Each level is anchored to the actual swing wick price;
                // when no wick exists, high/low equals the candle body edge.
                historicalOrigins.forEach { oldOrigin ->
                    val oldY = yFor(oldOrigin.price)
                    if (oldY in top..bottom) {
                        drawLine(
                            Color(0xFFFFC16B).copy(alpha = 0.42f),
                            Offset(left, oldY),
                            Offset(right, oldY),
                            1.5.dp.toPx()
                        )
                    }
                }

                activeOrigin?.let { origin ->
                    val levelY = yFor(origin.price)
                    if (levelY in top..bottom) {
                        drawLine(
                            Color(0xFFFFC16B),
                            Offset(left, levelY),
                            Offset(right, levelY),
                            2.dp.toPx()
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
 * It plots confirmed swing pivots and horizontal structure levels; the live close-price trace is intentionally hidden.
 * A pivot is confirmed only after 3 candles to its right have closed.
 */
@Composable
private fun StructureLineChart(
    data: List<Candle>,
    analysis: Step12Analysis
) {
    val background = Color(0xFF0E1726)
    val grid = Color(0xFF344054)
    val swingLine = Color(0xFFB66CFF)
    val highColor = Color(0xFFFFC16B)
    val lowColor = Color(0xFF55D6BE)

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = background)
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("CONFIRMED STRUCTURE + SUPPORT / RESISTANCE", color = Color(0xFFE8EEF8), style = MaterialTheme.typography.labelMedium)
                Text(analysis.trend, color = if (analysis.trend == "UPTREND") lowColor else if (analysis.trend == "DOWNTREND") Color(0xFFFF7185) else Color(0xFFFFC16B), style = MaterialTheme.typography.labelSmall)
            }
            if (data.size < 8) {
                Box(Modifier.fillMaxWidth().height(220.dp), contentAlignment = Alignment.Center) {
                    Text("Waiting for confirmed structure…", color = Color(0xFF9AA9BF))
                }
            } else {
                val visible = data.takeLast(120)
                val startIndex = data.size - visible.size
                // Use the same alternating, 3-right-closed-candle swing stream
                // as the trend engine. This prevents HH-HH or LL-LL plotting
                // without an intervening opposite swing.
                val confirmedPivots = remember(data) {
                    MarketPulseStep12Engine.confirmedSwingsForChart(data)
                        .map { it.index to it.high }
                }
                val visiblePivots = confirmedPivots.filter { it.first >= startIndex }
                val minPrice = visible.minOf { it.low }
                val maxPrice = visible.maxOf { it.high }
                val range = (maxPrice - minPrice).coerceAtLeast(0.0000001)
                Canvas(Modifier.fillMaxWidth().height(250.dp)) {
                    val leftPad = 8.dp.toPx()
                    val rightPad = 8.dp.toPx()
                    val topPad = 12.dp.toPx()
                    val bottomPad = 12.dp.toPx()
                    val plotWidth = (size.width - leftPad - rightPad).coerceAtLeast(1f)
                    val plotHeight = (size.height - topPad - bottomPad).coerceAtLeast(1f)
                    fun xFor(localIndex: Int): Float = leftPad + (localIndex.toFloat() / (visible.size - 1).coerceAtLeast(1)) * plotWidth
                    fun yFor(value: Double): Float = topPad + ((maxPrice - value) / range).toFloat() * plotHeight

                    for (fraction in 0..4) {
                        val y = topPad + plotHeight * fraction / 4f
                        drawLine(grid, Offset(leftPad, y), Offset(size.width - rightPad, y), 1.dp.toPx())
                    }

                    val historicalPath = Path()
                    val activePath = Path()
                    var historicalCount = 0
                    var activeCount = 0
                    visiblePivots.forEach { pivot ->
                        val local = pivot.first - startIndex
                        val candle = data[pivot.first]
                        val point = Offset(
                            xFor(local),
                            yFor(if (pivot.second) candle.high else candle.low)
                        )
                        val isActive = pivot.first in analysis.activeSwingIndices
                        val targetPath = if (isActive) activePath else historicalPath
                        if (isActive) {
                            if (activeCount == 0) targetPath.moveTo(point.x, point.y)
                            else targetPath.lineTo(point.x, point.y)
                            activeCount++
                        } else {
                            if (historicalCount == 0) targetPath.moveTo(point.x, point.y)
                            else targetPath.lineTo(point.x, point.y)
                            historicalCount++
                        }
                        drawCircle(
                            if (pivot.second) highColor else lowColor,
                            radius = if (isActive) 4.5.dp.toPx() else 3.dp.toPx(),
                            center = point,
                            alpha = if (isActive) 1f else 0.48f
                        )
                    }
                    if (historicalCount >= 2) {
                        drawPath(
                            historicalPath,
                            swingLine.copy(alpha = 0.28f),
                            style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.5.dp.toPx())
                        )
                    }
                    if (activeCount >= 2) {
                        drawPath(
                            activePath,
                            swingLine,
                            style = androidx.compose.ui.graphics.drawscope.Stroke(width = 3.dp.toPx())
                        )
                    }

                    analysis.trendStartLevel?.let { origin ->
                        val y = yFor(origin)
                        drawLine(highColor, Offset(leftPad, y), Offset(size.width - rightPad, y), 1.5.dp.toPx())
                    }
                    analysis.resistanceLevel?.let { level ->
                        val y = yFor(level)
                        if (y in topPad..(topPad + plotHeight)) drawLine(highColor.copy(alpha = 0.75f), Offset(leftPad, y), Offset(size.width - rightPad, y), 1.dp.toPx())
                    }
                    analysis.supportLevel?.let { level ->
                        val y = yFor(level)
                        if (y in topPad..(topPad + plotHeight)) drawLine(lowColor.copy(alpha = 0.75f), Offset(leftPad, y), Offset(size.width - rightPad, y), 1.dp.toPx())
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                    Text("Swing High", color = highColor, style = MaterialTheme.typography.labelSmall)
                    Text("Swing Low", color = lowColor, style = MaterialTheme.typography.labelSmall)
                    Text("Historical (faint) • Active Trend (bright)", color = swingLine, style = MaterialTheme.typography.labelSmall)
                }
                Text(
                    "Swings appear only after 3 fully closed candles to the right. This line view uses the same ${data.size} selected-timeframe candles as the candlestick chart.",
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
    timeframe: String
) {
    val accent = Color(0xFF55D6BE)

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF111C2E))
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                "MARKETPULSE AI • STEP 1 & STEP 2 • $timeframe",
                color = accent,
                style = MaterialTheme.typography.titleMedium
            )

            Text("STEP 1 • TREND: ${report.trend}")
            Text(
                report.trendState,
                color = Color(0xFFFFC16B),
                style = MaterialTheme.typography.bodySmall
            )

            // Diagnostic panel is read-only; it does not change trend or pressure logic.
            HorizontalDivider(color = Color(0xFF34445C))
            Text("STEP 1 • STRUCTURE DEBUG", color = accent, style = MaterialTheme.typography.titleSmall)
            Text("Locked Reference High: ${report.debugReferenceHigh}", style = MaterialTheme.typography.bodySmall)
            Text("Locked Reference Low: ${report.debugReferenceLow}", style = MaterialTheme.typography.bodySmall)
            Text("Candidate High: ${report.debugCandidateHigh}", style = MaterialTheme.typography.bodySmall)
            Text("Candidate Low: ${report.debugCandidateLow}", style = MaterialTheme.typography.bodySmall)
            Text("Reversal Status: ${report.debugReversalStatus}", color = Color(0xFFFFC16B), style = MaterialTheme.typography.bodySmall)

            report.trendStartLevel?.let {
                Text(
                    "Trend Origin Level: " +
                        String.format(Locale.US, "%.4f", it)
                )
            } ?: Text(
                "Trend Origin Level: Waiting for confirmed trend",
                color = Color(0xFF9FB0C8),
                style = MaterialTheme.typography.bodySmall
            )

            Text(
                "Resistance: " + (report.resistanceLevel?.let {
                    String.format(Locale.US, "%.4f", it)
                } ?: "Waiting for confirmed swing high"),
                color = Color(0xFFFFC16B)
            )
            Text(
                "Support: " + (report.supportLevel?.let {
                    String.format(Locale.US, "%.4f", it)
                } ?: "Waiting for confirmed swing low"),
                color = Color(0xFF55D6BE)
            )

            HorizontalDivider(color = Color(0xFF34445C))

            Text("STEP 2 • BUYING & SELLING PRESSURE")
            Text(
                "Average Buying Pressure: " +
                    String.format(Locale.US, "%.1f%%", report.buyingPercent)
            )
            Text(
                "Buying Signal: ${report.buyingSignal}",
                color = if (report.buyingSignal == "STRONG") {
                    Color(0xFF55D6BE)
                } else Color(0xFFE8EEF8)
            )

            Text(
                "Average Selling Pressure: " +
                    String.format(Locale.US, "%.1f%%", report.sellingPercent)
            )
            Text(
                "Selling Signal: ${report.sellingSignal}",
                color = if (report.sellingSignal == "STRONG") {
                    Color(0xFFFF7185)
                } else Color(0xFFE8EEF8)
            )

            Text("Dominant Side: ${report.dominantSide}")
            Text("Pressure Signal: ${report.pressure}")
            Text("Trend candles analyzed: ${report.analyzedCandles}")

            Text(
                "Classification: 1–60% WEAK • 61–84% MEDIUM • 85–100% STRONG",
                color = Color(0xFF9FB0C8),
                style = MaterialTheme.typography.bodySmall
            )

            Text(
                report.message,
                color = Color(0xFF9FB0C8),
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}
