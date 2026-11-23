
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
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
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
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.min

private const val ADMIN_UID =
    "633wZSCp4rYXP9hcPtn3rAZsoiL2"

private const val COINSWITCH_URL =
    "https://coinswitch.co/pro/signup?code=ZUBQFCc"

data class Candle(
    val time: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double
)

/**
 * MARKETPULSE AI — Step 1 & Step 2 engine.
 * Uses only the selected timeframe's candles supplied by the dashboard.
 * Swing points are confirmed with two candles on both sides (non-repainting
 * after those right-side candles have closed).
 */
data class Step12Analysis(
    val trend: String,
    val trendState: String,
    val trendStartIndex: Int?,
    val trendStartLevel: Double?,
    val buyingPercent: Double,
    val sellingPercent: Double,
    val pressure: String,
    val bsl: Double?,
    val ssl: Double?,
    val analyzedCandles: Int,
    val message: String
)

private data class Step12Swing(
    val index: Int,
    val price: Double,
    val high: Boolean
)

object MarketPulseStep12Engine {
    private const val LEFT_BARS = 2
    private const val RIGHT_BARS = 2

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

        // Track the most recent confirmed direction change through the swing history.
        // Once a trend is confirmed, later higher-lows/lower-highs do not reset its start.
        var confirmedDirection = ""
        var confirmedStartIndex = 0
        var confirmedStartLevel = candles.first().close
        val chronological = swings.sortedBy { it.index }
        val seenHighs = mutableListOf<Step12Swing>()
        val seenLows = mutableListOf<Step12Swing>()
        chronological.forEach { swing ->
            if (swing.high) seenHighs += swing else seenLows += swing
            if (seenHighs.size >= 2 && seenLows.size >= 2) {
                val hh = seenHighs.last().price > seenHighs[seenHighs.lastIndex - 1].price
                val lh = seenHighs.last().price < seenHighs[seenHighs.lastIndex - 1].price
                val hl = seenLows.last().price > seenLows[seenLows.lastIndex - 1].price
                val ll = seenLows.last().price < seenLows[seenLows.lastIndex - 1].price
                val nextDirection = when {
                    hh && hl -> "UPTREND"
                    lh && ll -> "DOWNTREND"
                    else -> ""
                }
                if (nextDirection.isNotEmpty() && nextDirection != confirmedDirection) {
                    confirmedDirection = nextDirection
                    val origin = if (nextDirection == "UPTREND") seenLows.last() else seenHighs.last()
                    confirmedStartIndex = origin.index
                    confirmedStartLevel = origin.price
                }
            }
        }

        val trend: String
        val state: String
        val startIndex: Int
        val startLevel: Double

        when {
            higherHigh && higherLow -> {
                trend = "UPTREND"
                state = "Confirmed"
                startIndex = if (confirmedDirection == "UPTREND") confirmedStartIndex else latestLow.index
                startLevel = if (confirmedDirection == "UPTREND") confirmedStartLevel else latestLow.price
            }
            lowerHigh && lowerLow -> {
                trend = "DOWNTREND"
                state = "Confirmed"
                startIndex = if (confirmedDirection == "DOWNTREND") confirmedStartIndex else latestHigh.index
                startLevel = if (confirmedDirection == "DOWNTREND") confirmedStartLevel else latestHigh.price
            }
            lowerHigh && higherLow -> {
                trend = "UPTREND"
                state = "Bearish pattern signal — waiting for lower low confirmation"
                startIndex = if (confirmedDirection == "UPTREND") confirmedStartIndex else previousLow.index
                startLevel = if (confirmedDirection == "UPTREND") confirmedStartLevel else previousLow.price
            }
            higherLow && !higherHigh && !lowerLow -> {
                trend = "DOWNTREND"
                state = "Bullish pattern signal — waiting for higher high confirmation"
                startIndex = if (confirmedDirection == "DOWNTREND") confirmedStartIndex else previousHigh.index
                startLevel = if (confirmedDirection == "DOWNTREND") confirmedStartLevel else previousHigh.price
            }
            else -> {
                trend = "WAIT / STRUCTURE MIXED"
                state = "No confirmed trend change"
                startIndex = minOf(latestHigh.index, latestLow.index)
                startLevel = candles[startIndex].close
            }
        }

        val segmentStart = startIndex.coerceIn(0, candles.lastIndex)
        val trendCandles = candles.subList(segmentStart, candles.size)
        val totals = trendCandles.fold(0.0 to 0.0) { acc, candle ->
            val range = (candle.high - candle.low).coerceAtLeast(0.0)
            if (range <= 0.0) acc else {
                val green = candle.close >= candle.open
                val body = kotlin.math.abs(candle.close - candle.open)
                val upperWick = (candle.high - maxOf(candle.open, candle.close)).coerceAtLeast(0.0)
                val lowerWick = (minOf(candle.open, candle.close) - candle.low).coerceAtLeast(0.0)
                val buyers = if (green) body + lowerWick else lowerWick
                val sellers = if (green) upperWick else body + upperWick
                (acc.first + buyers / range * 100.0) to
                    (acc.second + sellers / range * 100.0)
            }
        }
        val validCandles = trendCandles.count { it.high > it.low }
        val buyerAvg = if (validCandles > 0) totals.first / validCandles else 0.0
        val sellerAvg = if (validCandles > 0) totals.second / validCandles else 0.0

        val alignedPercent = when (trend) {
            "UPTREND" -> buyerAvg
            "DOWNTREND" -> sellerAvg
            else -> 0.0
        }
        val pressureSide = when (trend) {
            "UPTREND" -> "Buying"
            "DOWNTREND" -> "Selling"
            else -> "Unclassified"
        }
        val pressureLevel = when {
            alignedPercent >= 90.0 -> "Strong"
            alignedPercent >= 70.0 -> "Medium"
            else -> "Weak"
        }
        val pressureText = if (trend == "WAIT / STRUCTURE MIXED") {
            "Not classified"
        } else "$pressureLevel $pressureSide Pressure"

        val currentPrice = candles.last().close
        val bsl = highs.map { it.price }.filter { it > currentPrice }.minOrNull()
        val ssl = lows.map { it.price }.filter { it < currentPrice }.maxOrNull()

        return Step12Analysis(
            trend = trend,
            trendState = state,
            trendStartIndex = startIndex,
            trendStartLevel = startLevel,
            buyingPercent = buyerAvg,
            sellingPercent = sellerAvg,
            pressure = pressureText,
            bsl = bsl,
            ssl = ssl,
            analyzedCandles = validCandles,
            message = "Average uses candles from the identified trend start to the latest candle on the selected timeframe."
        )
    }

    private fun confirmedSwings(candles: List<Candle>): List<Step12Swing> {
        val result = mutableListOf<Step12Swing>()
        for (i in LEFT_BARS until candles.size - RIGHT_BARS) {
            val current = candles[i]
            val left = candles.subList(i - LEFT_BARS, i)
            val right = candles.subList(i + 1, i + RIGHT_BARS + 1)
            if (left.all { current.high > it.high } && right.all { current.high > it.high }) {
                result += Step12Swing(i, current.high, true)
            }
            if (left.all { current.low < it.low } && right.all { current.low < it.low }) {
                result += Step12Swing(i, current.low, false)
            }
        }
        return result.sortedBy { it.index }
    }

    private fun empty(message: String) = Step12Analysis(
        trend = "WAITING",
        trendState = "Not enough confirmed structure",
        trendStartIndex = null,
        trendStartLevel = null,
        buyingPercent = 0.0,
        sellingPercent = 0.0,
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
            .url(
                "wss://stream.binance.com:9443/ws/" +
                    "${symbol.lowercase()}@ticker"
            )
            .build()

        tickerSocket = client.newWebSocket(
            ticker,
            object : WebSocketListener() {

                override fun onOpen(
                    ws: WebSocket,
                    response: Response
                ) {
                    onStatus("Connected • receiving ticker")
                }

                override fun onMessage(
                    ws: WebSocket,
                    text: String
                ) {
                    try {
                        onPrice(
                            JSONObject(text)
                                .getString("c")
                                .toDouble()
                        )
                        onStatus("LIVE • Binance public market feed")
                    } catch (_: Exception) {
                    }
                }

                override fun onFailure(
                    ws: WebSocket,
                    t: Throwable,
                    response: Response?
                ) {
                    onStatus(
                        "Feed error: ${t.message ?: "unknown"}"
                    )
                }

                override fun onClosed(
                    ws: WebSocket,
                    code: Int,
                    reason: String
                ) {
                    onStatus("Disconnected")
                }
            }
        )

        val candle = Request.Builder()
            .url(
                "wss://stream.binance.com:9443/ws/" +
                    "${symbol.lowercase()}@kline_${timeframe}"
            )
            .build()

        candleSocket = client.newWebSocket(
            candle,
            object : WebSocketListener() {

                override fun onMessage(
                    ws: WebSocket,
                    text: String
                ) {
                    try {
                        val k = JSONObject(text)
                            .getJSONObject("k")

                        onCandle(
                            Candle(
                                k.getLong("t"),
                                k.getString("o").toDouble(),
                                k.getString("h").toDouble(),
                                k.getString("l").toDouble(),
                                k.getString("c").toDouble(),
                                k.getString("v").toDouble()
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
                    onStatus(
                        "Candle stream error: " +
                            (t.message ?: "unknown")
                    )
                }
            }
        )
    }

    suspend fun candles(
        symbol: String,
        tf: String
    ): List<Candle> = withContext(Dispatchers.IO) {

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

            val array = JSONArray(
                response.body?.string() ?: "[]"
            )

            (0 until array.length()).map { index ->

                val item = array.getJSONArray(index)

                Candle(
                    item.getLong(0),
                    item.getString(1).toDouble(),
                    item.getString(2).toDouble(),
                    item.getString(3).toDouble(),
                    item.getString(4).toDouble(),
                    item.getString(5).toDouble()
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

    val nearestBsl = full.bsl.minByOrNull {
        abs(it - (candles.lastOrNull()?.close ?: it))
    }

    val nearestSsl = full.ssl.minByOrNull {
        abs(it - (candles.lastOrNull()?.close ?: it))
    }

    return SetupReport(
        trend = full.trend,
        pressure = full.pressure,
        bsl = nearestBsl,
        ssl = nearestSsl,
        sweep = full.sweep,
        signal = full.signal,
        reason = full.explanation.joinToString(" ")
            .ifBlank {
                "Insufficient candle data for analysis."
            }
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

    var showCoinSwitch by remember {
        mutableStateOf(false)
    }

    if (showCoinSwitch) {
        CoinSwitchScreen(
            onBack = {
                showCoinSwitch = false
            }
        )
    } else {
        TradingDashboard(
            onOpenCoinSwitch = {
                showCoinSwitch = true
            }
        )
    }
}

@Composable
fun TradingDashboard(
    onOpenCoinSwitch: () -> Unit
) {

    val feed = remember {
        PublicMarketFeed()
    }

    var symbol by remember {
        mutableStateOf("BTCUSDT")
    }

    var tf by remember {
        mutableStateOf("1m")
    }

    var price by remember {
        mutableStateOf<Double?>(null)
    }

    var status by remember {
        mutableStateOf("Connecting…")
    }

    var candles by remember {
        mutableStateOf<List<Candle>>(emptyList())
    }

    var error by remember {
        mutableStateOf<String?>(null)
    }

    val dark = darkColorScheme(
        primary = Color(0xFF55D6BE),
        secondary = Color(0xFF7AA7FF),
        background = Color(0xFF0B1220),
        surface = Color(0xFF111C2E),
        onBackground = Color(0xFFE8EEF8),
        onSurface = Color(0xFFE8EEF8)
    )

    val fullReport = remember(candles, tf) {
        MarketPulseStep12Engine.analyze(candles)
    }


    DisposableEffect(symbol, tf) {

        feed.connect(
            symbol = symbol,
            timeframe = tf,
            onPrice = { price = it },
            onCandle = { incoming ->

                candles = if (
                    candles.lastOrNull()?.time == incoming.time
                ) {
                    candles.dropLast(1) + incoming
                } else {
                    (candles + incoming).takeLast(1000)
                }
            },
            onStatus = { status = it }
        )

        onDispose {
            feed.close()
        }
    }

    LaunchedEffect(symbol, tf) {
        try {
            candles = feed.candles(symbol, tf)
            error = null
        } catch (exception: Exception) {
            error = exception.message
        }
    }

    MaterialTheme(colorScheme = dark) {

        Scaffold(
            containerColor = dark.background
        ) { padding ->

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

                    Text(
                        "CRYPTO MARKET",
                        style = MaterialTheme.typography.titleMedium
                    )

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(
                            "BTCUSDT",
                            "ETHUSDT",
                            "SOLUSDT",
                            "BNBUSDT"
                        ).forEach { selectedSymbol ->

                            FilterChip(
                                selected = symbol == selectedSymbol,
                                onClick = {
                                    symbol = selectedSymbol
                                    price = null
                                    candles = emptyList()
                                },
                                label = {
                                    Text(selectedSymbol.removeSuffix("USDT"))
                                }
                            )
                        }
                    }

                    Text(
                        "Live Price: " +
                            (
                                price?.let {
                                    "%,.2f".format(it) + " USDT"
                                } ?: "—"
                            )
                    )

                    Text(
                        status,
                        color = if (status.startsWith("LIVE")) {
                            dark.primary
                        } else {
                            Color(0xFFFFC16B)
                        }
                    )

                    error?.let {
                        Text(
                            "History error: $it",
                            color = Color(0xFFFF7185)
                        )
                    }
                }

                item {

                    Text("Timeframe")

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        listOf(
                            "1m", "5m", "15m", "30m",
                            "1h", "4h", "1d"
                        ).forEach { value ->

                            FilterChip(
                                selected = tf == value,
                                onClick = {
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
                        "Live Candlestick Chart",
                        style = MaterialTheme.typography.titleMedium
                    )

                    CandlestickChart(
                        data = candles,
                        livePrice = price,
                        analysis = fullReport
                    )
                }

                item {
                    TrendPressurePanel(report = fullReport)
                }

                item {

                    HorizontalDivider()

                    Text(
                        "MEMBERSHIP",
                        style = MaterialTheme.typography.titleMedium
                    )

                    Text(
                        "Your membership is active.",
                        color = dark.primary
                    )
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
fun CoinSwitchScreen(
    onBack: () -> Unit
) {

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
                            Intent(
                                Intent.ACTION_VIEW,
                                Uri.parse(COINSWITCH_URL)
                            )
                        )
                    } catch (_: Exception) {
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Continue to CoinSwitch")
            }

            Text(
                "Referral code: ZUBQFCc",
                style = MaterialTheme.typography.bodySmall
            )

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
                } else {
                    "Tap a candle to select"
                },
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
                Modifier
                    .fillMaxWidth()
                    .height(420.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "Waiting for live candles…",
                    color = Color(0xFF9AA9BF)
                )
            }

        } else {

            val visibleCount = 180f
            val displayCount = (visibleCount / xZoom)
                .toInt()
                .coerceIn(30, 1000)

            val candles = data.takeLast(displayCount)

            val rawMin = candles.minOf { it.low }
            val rawMax = candles.maxOf { it.high }
            val rawRange = (rawMax - rawMin).coerceAtLeast(1.0)

            val minPrice = rawMin - rawRange * 0.05
            val maxPrice = rawMax + rawRange * 0.05
            val range = (maxPrice - minPrice).coerceAtLeast(1.0)

            val maxVolume = candles.maxOf { it.volume }
                .coerceAtLeast(1.0)

            // Independent horizontal zoom control.
            Text(
                "Horizontal Zoom",
                color = Color(0xFF7AA7FF),
                style = MaterialTheme.typography.labelMedium
            )

            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = {
                        xZoom = (xZoom / 1.2f).coerceIn(0.25f, 8f)
                    }
                ) {
                    Text("−")
                }

                Slider(
                    value = xZoom,
                    onValueChange = {
                        xZoom = it.coerceIn(0.25f, 8f)
                    },
                    valueRange = 0.25f..8f,
                    modifier = Modifier.weight(1f)
                )

                TextButton(
                    onClick = {
                        xZoom = (xZoom * 1.2f).coerceIn(0.25f, 8f)
                    }
                ) {
                    Text("+")
                }
            }

            // Independent vertical zoom control.
            Text(
                "Vertical Zoom",
                color = Color(0xFF7AA7FF),
                style = MaterialTheme.typography.labelMedium
            )

            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = {
                        yZoom = (yZoom / 1.2f).coerceIn(0.35f, 8f)
                    }
                ) {
                    Text("−")
                }

                Slider(
                    value = yZoom,
                    onValueChange = {
                        yZoom = it.coerceIn(0.35f, 8f)
                    },
                    valueRange = 0.35f..8f,
                    modifier = Modifier.weight(1f)
                )

                TextButton(
                    onClick = {
                        yZoom = (yZoom * 1.2f).coerceIn(0.35f, 8f)
                    }
                ) {
                    Text("+")
                }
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

                            awaitFirstDown(
                                requireUnconsumed = false
                            )

                            do {
                                val event = awaitPointerEvent()
                                val pressed = event.changes
                                    .filter { it.pressed }

                                if (pressed.size >= 2) {

                                    val a = pressed[0]
                                    val b = pressed[1]

                                    val oldDx = abs(
                                        a.previousPosition.x -
                                            b.previousPosition.x
                                    )

                                    val newDx = abs(
                                        a.position.x -
                                            b.position.x
                                    )

                                    val oldDy = abs(
                                        a.previousPosition.y -
                                            b.previousPosition.y
                                    )

                                    val newDy = abs(
                                        a.position.y -
                                            b.position.y
                                    )

                                    val oldCx =
                                        (
                                            a.previousPosition.x +
                                                b.previousPosition.x
                                            ) / 2f

                                    val newCx =
                                        (
                                            a.position.x +
                                                b.position.x
                                            ) / 2f

                                    val oldCy =
                                        (
                                            a.previousPosition.y +
                                                b.previousPosition.y
                                            ) / 2f

                                    val newCy =
                                        (
                                            a.position.y +
                                                b.position.y
                                            ) / 2f

                                    // Horizontal pinch changes X zoom only.
                                    if (oldDx > 24f && newDx > 0f) {

                                        val factor =
                                            (newDx / oldDx)
                                                .coerceIn(0.90f, 1.10f)

                                        val oldZoom = latestXZoom
                                        val nextZoom =
                                            (oldZoom * factor)
                                                .coerceIn(0.25f, 8f)

                                        val anchor = oldCx - panX

                                        panX =
                                            newCx -
                                                anchor * (nextZoom / oldZoom)

                                        xZoom = nextZoom
                                    }

                                    // Vertical pinch changes Y zoom only.
                                    if (oldDy > 24f && newDy > 0f) {

                                        val factor =
                                            (newDy / oldDy)
                                                .coerceIn(0.90f, 1.10f)

                                        val oldZoom = latestYZoom
                                        val nextZoom =
                                            (oldZoom * factor)
                                                .coerceIn(0.35f, 8f)

                                        val anchor = oldCy - panY

                                        panY =
                                            newCy -
                                                anchor * (nextZoom / oldZoom)

                                        yZoom = nextZoom
                                    }

                                    pressed.forEach {
                                        it.consume()
                                    }

                                } else if (pressed.size == 1) {

                                    val change = pressed[0]

                                    panX +=
                                        change.position.x -
                                            change.previousPosition.x

                                    panY +=
                                        change.position.y -
                                            change.previousPosition.y

                                    change.consume()
                                }

                            } while (
                                event.changes.any { it.pressed }
                            )
                        }
                    }
                    .pointerInput(data.size, xZoom, panX) {

                        detectTapGestures { point ->

                            val left = 8.dp.toPx()
                            val right =
                                size.width - 76.dp.toPx() - 8.dp.toPx()

                            val plotWidth = right - left
                            val slot = plotWidth / visibleCount

                            val index =
                                (
                                    (point.x - left - panX) /
                                        (slot * xZoom)
                                    ).toInt()

                            selectedIndex =
                                index.coerceIn(0, data.lastIndex)
                        }
                    }
            ) {

                drawRect(bg, size = size)

                val scaleWidth = 76.dp.toPx()
                val left = 8.dp.toPx()
                val right =
                    size.width - scaleWidth - 8.dp.toPx()

                val top = 12.dp.toPx()
                val volumeTop = size.height * 0.78f
                val bottom = volumeTop - 10.dp.toPx()
                val volumeBottom = size.height - 8.dp.toPx()

                val plotWidth = right - left
                val slot = plotWidth / visibleCount

                val candleWidth =
                    (slot * 0.68f * xZoom).coerceIn(
                        1.5.dp.toPx(),
                        22.dp.toPx()
                    )

                fun baseY(value: Double): Float =
                    bottom - (
                        ((value - minPrice) / range).toFloat() *
                            (bottom - top)
                        )

                fun yFor(value: Double): Float =
                    bottom -
                        (bottom - baseY(value)) * yZoom +
                        panY

                fun xFor(index: Int): Float =
                    left +
                        (index + 0.5f) * slot * xZoom +
                        panX

                for (i in 0..5) {

                    val y = top + (bottom - top) * i / 5f

                    drawLine(
                        grid,
                        Offset(left, y),
                        Offset(right, y),
                        0.8.dp.toPx()
                    )
                }

                drawLine(
                    grid,
                    Offset(left, volumeTop),
                    Offset(right, volumeTop),
                    0.8.dp.toPx()
                )

                drawContext.canvas.save()

                drawContext.canvas.clipRect(
                    left,
                    top,
                    right,
                    volumeBottom
                )

                candles.forEachIndexed { index, candle ->

                    val x = xFor(index)

                    val candleColor =
                        if (candle.close >= candle.open) up else down

                    val highY = yFor(candle.high)
                    val lowY = yFor(candle.low)

                    drawLine(
                        candleColor,
                        Offset(x, highY),
                        Offset(x, lowY),
                        1.4.dp.toPx()
                    )

                    val bodyTop =
                        yFor(maxOf(candle.open, candle.close))

                    val bodyBottom =
                        yFor(minOf(candle.open, candle.close))

                    drawRect(
                        candleColor,
                        Offset(
                            x - candleWidth / 2,
                            bodyTop
                        ),
                        Size(
                            candleWidth,
                            (bodyBottom - bodyTop)
                                .coerceAtLeast(2.dp.toPx())
                        )
                    )

                    if (
                        selectedIndex >= 0 &&
                        index == selectedIndex - (data.size - candles.size)
                    ) {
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
                        (slot * 0.68f * xZoom)
                            .coerceAtLeast(1.dp.toPx())

                    drawRect(
                        candleColor.copy(alpha = 0.55f),
                        Offset(
                            x - volumeWidth / 2,
                            volumeBottom - volumeHeight
                        ),
                        Size(
                            volumeWidth,
                            volumeHeight.coerceAtLeast(1f)
                        )
                    )
                }

                // Old four-step setup drawings removed. Keep the live price line,
                // candles, volume, zoom, drag and candle selection unchanged.

                // Step 1: confirmed trend-start horizontal level.
                analysis.trendStartLevel?.let { level ->
                    val levelY = yFor(level)
                    if (levelY in top..bottom) {
                        drawLine(
                            Color(0xFFFFC16B),
                            Offset(left, levelY),
                            Offset(right, levelY),
                            1.5.dp.toPx()
                        )
                    }
                }
                // Step 2: nearest confirmed liquidity levels above/below price.
                analysis.bsl?.let { level ->
                    val levelY = yFor(level)
                    if (levelY in top..bottom) {
                        drawLine(
                            Color(0xFFE879F9),
                            Offset(left, levelY),
                            Offset(right, levelY),
                            1.dp.toPx()
                        )
                    }
                }
                analysis.ssl?.let { level ->
                    val levelY = yFor(level)
                    if (levelY in top..bottom) {
                        drawLine(
                            Color(0xFF60A5FA),
                            Offset(left, levelY),
                            Offset(right, levelY),
                            1.dp.toPx()
                        )
                    }
                }

                val current =
                    livePrice ?: candles.last().close

                val currentY = yFor(current)

                if (currentY in top..bottom) {
                    drawLine(
                        Color(0xFF55D6BE),
                        Offset(left, currentY),
                        Offset(right, currentY),
                        1.4.dp.toPx()
                    )
                }

                drawContext.canvas.restore()

                val paint = android.graphics.Paint().apply {
                    color = android.graphics.Color.LTGRAY
                    textSize = 10.dp.toPx()
                    isAntiAlias = true
                }

                // Right-side price scale.
                for (i in 0..6) {

                    val y = top + (bottom - top) * i / 6f

                    val value =
                        minPrice +
                            (
                                (
                                    (bottom - (y - panY)) /
                                        (bottom - top)
                                    ) / yZoom * range
                                )

                    drawContext.canvas.nativeCanvas.drawText(
                        String.format(
                            java.util.Locale.US,
                            "%,.2f",
                            value
                        ),
                        right + 5.dp.toPx(),
                        y + paint.textSize / 3f,
                        paint
                    )
                }

                if (currentY in top..bottom) {

                    val labelPaint =
                        android.graphics.Paint(paint).apply {
                            color = android.graphics.Color.rgb(
                                255, 193, 75
                            )
                            textSize = 10.dp.toPx()
                            isFakeBoldText = true
                        }

                    drawContext.canvas.nativeCanvas.drawText(
                        String.format(
                            java.util.Locale.US,
                            "%.2f",
                            current
                        ),
                        right + 4.dp.toPx(),
                        currentY.coerceIn(
                            12.dp.toPx(),
                            size.height - 4.dp.toPx()
                        ),
                        labelPaint
                    )
                }
            }

            Text(
                "Pinch horizontally: X zoom • Pinch vertically: Y zoom • Drag: move chart • Tap: select candle",
                color = Color(0xFF7AA7FF),
                style = MaterialTheme.typography.labelSmall
            )
        }
    }
}


@Composable
private fun TrendPressurePanel(report: Step12Analysis) {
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
                "MARKETPULSE AI • STEP 1 & STEP 2",
                color = accent,
                style = MaterialTheme.typography.titleMedium
            )
            Text("STEP 1 • TREND: ${report.trend}")
            Text(
                report.trendState,
                color = Color(0xFFFFC16B),
                style = MaterialTheme.typography.bodySmall
            )
            report.trendStartLevel?.let {
                Text("Trend start level: ${"%.4f".format(it)}")
            }
            HorizontalDivider(color = Color(0xFF34445C))
            Text("STEP 2 • ${report.pressure}")
            Text("Average Buyers: ${"%.1f".format(report.buyingPercent)}%")
            Text("Average Sellers: ${"%.1f".format(report.sellingPercent)}%")
            Text("Trend candles analyzed: ${report.analyzedCandles}")
            Text("Liquidity above (BSL): ${report.bsl?.let { "%.4f".format(it) } ?: "—"}")
            Text("Liquidity below (SSL): ${report.ssl?.let { "%.4f".format(it) } ?: "—"}")
            Text(
                report.message,
                color = Color(0xFF9FB0C8),
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}
