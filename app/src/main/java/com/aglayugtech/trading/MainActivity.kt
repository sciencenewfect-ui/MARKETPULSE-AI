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
        kotlin.math.abs(
            it - (candles.lastOrNull()?.close ?: it)
        )
    }

    val nearestSsl = full.ssl.minByOrNull {
        kotlin.math.abs(
            it - (candles.lastOrNull()?.close ?: it)
        )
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

                    status.equals(
                        "active",
                        ignoreCase = true
                    ) -> {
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

    val fullReport = remember(candles) {
        MarketAnalysisEngine.analyze(candles)
    }

    DisposableEffect(symbol, tf) {

        feed.connect(
            symbol = symbol,
            timeframe = tf,

            onPrice = {
                price = it
            },

            onCandle = { incoming ->

                candles = if (
                    candles.lastOrNull()?.time == incoming.time
                ) {
                    candles.dropLast(1) + incoming
                } else {
                    (candles + incoming).takeLast(1000)
                }
            },

            onStatus = {
                status = it
            }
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

                verticalArrangement =
                    Arrangement.spacedBy(12.dp)
            ) {

                item {

                    Text(
                        "MARKETPULSE AI",
                        style = MaterialTheme.typography
                            .headlineMedium,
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
                        horizontalArrangement =
                            Arrangement.spacedBy(6.dp)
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
                                    Text(
                                        selectedSymbol.removeSuffix(
                                            "USDT"
                                        )
                                    )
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
                        color = if (
                            status.startsWith("LIVE")
                        ) {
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
                        horizontalArrangement =
                            Arrangement.spacedBy(4.dp)
                    ) {

                        listOf(
                            "1m",
                            "5m",
                            "15m",
                            "30m",
                            "1h",
                            "4h",
                            "1d"
                        ).forEach { value ->

                            FilterChip(
                                selected = tf == value,

                                onClick = {
                                    tf = value
                                    candles = emptyList()
                                },

                                label = {
                                    Text(value)
                                }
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
                        candles,
                        fullReport,
                        price
                    )

                    Text(
                        "Chart overlays: Original lines • Migrated lines • Potential BSL / SSL",
                        style = MaterialTheme.typography.bodySmall,
                        color = dark.secondary
                    )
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

            verticalArrangement =
                Arrangement.spacedBy(18.dp)
        ) {

            TextButton(onClick = onBack) {
                Text("← Back to Dashboard")
            }

            Text(
                "COINSWITCH",
                style = MaterialTheme.typography.headlineMedium,
                color = Color(0xFF55D6BE)
            )

            Text(
                "Crypto Exchange Registration"
            )

            Text(
                "Continue using the CoinSwitch referral link."
            )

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
    analysis: FullAnalysis,
    livePrice: Double?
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

    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                if (selectedIndex >= 0 && selectedIndex < data.size)
                    "Candle ${selectedIndex + 1} selected"
                else "Tap a candle to select",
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
                Text(
                    "Waiting for live candles…",
                    color = Color(0xFF9AA9BF)
                )
            }
        } else {
            val visibleCount = 180f
            val displayCount =
                (visibleCount / xZoom).toInt().coerceIn(30, 1000)

            val candles = data.takeLast(displayCount)
            val rawMin = candles.minOf { it.low }
            val rawMax = candles.maxOf { it.high }
            val rawRange = (rawMax - rawMin).coerceAtLeast(1.0)

            val nearby = (analysis.bsl + analysis.ssl).filter {
                it.isFinite() &&
                    it in (rawMin - rawRange * 0.08)..(rawMax + rawRange * 0.08)
            }

            val minPrice =
                minOf(rawMin, nearby.minOrNull() ?: rawMin) - rawRange * 0.03

            val maxPrice =
                maxOf(rawMax, nearby.maxOrNull() ?: rawMax) + rawRange * 0.03

            val range = (maxPrice - minPrice).coerceAtLeast(1.0)
            val maxVolume = candles.maxOf { it.volume }.coerceAtLeast(1.0)

            Canvas(
                Modifier
                    .fillMaxWidth()
                    .height(500.dp)
                    .pointerInput(candles) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)

                            do {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }

                                if (pressed.size >= 2) {
                                    val a = pressed[0]
                                    val b = pressed[1]

                                    val oldDx = kotlin.math.abs(
                                        a.previousPosition.x - b.previousPosition.x
                                    )
                                    val newDx = kotlin.math.abs(
                                        a.position.x - b.position.x
                                    )

                                    val oldDy = kotlin.math.abs(
                                        a.previousPosition.y - b.previousPosition.y
                                    )
                                    val newDy = kotlin.math.abs(
                                        a.position.y - b.position.y
                                    )

                                    val oldCx =
                                        (a.previousPosition.x + b.previousPosition.x) / 2f
                                    val newCx =
                                        (a.position.x + b.position.x) / 2f

                                    val oldCy =
                                        (a.previousPosition.y + b.previousPosition.y) / 2f
                                    val newCy =
                                        (a.position.y + b.position.y) / 2f

                                    if (oldDx > 24f && newDx > 0f) {
                                        val factor =
                                            (newDx / oldDx).coerceIn(0.75f, 1.35f)

                                        val next =
                                            (xZoom * factor).coerceIn(0.25f, 8f)

                                        panX =
                                            newCx - (oldCx - panX) * (next / xZoom)

                                        xZoom = next
                                    } else {
                                        panX += newCx - oldCx
                                    }

                                    if (oldDy > 24f && newDy > 0f) {
                                        val factor =
                                            (newDy / oldDy).coerceIn(0.75f, 1.35f)

                                        val next =
                                            (yZoom * factor).coerceIn(0.35f, 8f)

                                        panY =
                                            newCy - (oldCy - panY) * (next / yZoom)

                                        yZoom = next
                                    } else {
                                        panY += newCy - oldCy
                                    }

                                    pressed.forEach { it.consume() }

                                } else if (pressed.size == 1) {
                                    val c = pressed[0]

                                    panX +=
                                        c.position.x - c.previousPosition.x

                                    panY +=
                                        c.position.y - c.previousPosition.y

                                    c.consume()
                                }

                            } while (event.changes.any { it.pressed })
                        }
                    }
                    .pointerInput(candles, xZoom, panX) {
                        detectTapGestures { point ->
                            val left = 8.dp.toPx()
                            val right =
                                size.width - 76.dp.toPx() - 8.dp.toPx()

                            val plotWidth = right - left
                            val slot = plotWidth / visibleCount

                            val index =
                                ((point.x - left - panX) / (slot * xZoom)).toInt()

                            selectedIndex =
                                index.coerceIn(0, candles.lastIndex)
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
                    bottom - (bottom - baseY(value)) * yZoom + panY

                fun xFor(index: Int): Float =
                    left + (index + 0.5f) * slot * xZoom + panX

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
                        Offset(x - candleWidth / 2, bodyTop),
                        Size(
                            candleWidth,
                            (bodyBottom - bodyTop).coerceAtLeast(2.dp.toPx())
                        )
                    )

                    if (index == selectedIndex) {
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

                val engineWindow = minOf(data.size, 180)

                fun drawTrend(
                    line: TrendLine?,
                    color: Color,
                    dashed: Boolean = false
                ) {
                    if (line == null) return

                    val from = maxOf(line.start.index, 0)
                    val to = minOf(line.end.index, engineWindow - 1)

                    if (from >= to) return

                    val effect =
                        if (dashed) {
                            androidx.compose.ui.graphics.PathEffect.dashPathEffect(
                                floatArrayOf(7.dp.toPx(), 5.dp.toPx())
                            )
                        } else null

                    drawLine(
                        color,
                        Offset(xFor(from), yFor(line.at(from))),
                        Offset(xFor(to), yFor(line.at(to))),
                        1.8.dp.toPx(),
                        pathEffect = effect
                    )
                }

                drawTrend(
                    analysis.originalSupport,
                    Color(0xFF2962FF).copy(alpha = 0.7f),
                    true
                )

                drawTrend(
                    analysis.originalResistance,
                    Color(0xFFFF9800).copy(alpha = 0.7f),
                    true
                )

                drawTrend(analysis.supportLine, up)
                drawTrend(analysis.resistanceLine, down)

                val current = livePrice ?: candles.last().close
                val currentY = yFor(current)

                if (currentY in top..bottom) {
                    drawLine(
                        Color(0xFF55D6BE),
                        Offset(left, currentY),
                        Offset(right, currentY),
                        1.4.dp.toPx()
                    )
                }

                val above =
                    analysis.bsl.filter { it > current }.sorted().take(3)

                val below =
                    analysis.ssl.filter { it < current }.sortedDescending().take(3)

                (
                    above.map { it to Color(0xFFFF9800) } +
                        below.map { it to Color(0xFF7AA7FF) }
                ).forEach { (level, color) ->
                    val y = yFor(level)

                    if (y in top..bottom) {
                        drawLine(
                            color.copy(alpha = 0.75f),
                            Offset(left, y),
                            Offset(right, y),
                            1.dp.toPx(),
                            pathEffect =
                                androidx.compose.ui.graphics.PathEffect.dashPathEffect(
                                    floatArrayOf(5.dp.toPx(), 5.dp.toPx())
                                )
                        )
                    }
                }

                drawContext.canvas.restore()

                val paint = android.graphics.Paint().apply {
                    color = android.graphics.Color.LTGRAY
                    textSize = 10.dp.toPx()
                    isAntiAlias = true
                }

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
                    val labelPaint = android.graphics.Paint(paint).apply {
                        color = android.graphics.Color.rgb(255, 193, 75)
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
                "Pinch horizontally: candle width • Pinch vertically: price scale • Tap candle to focus • Volume stays aligned",
                color = Color(0xFF7AA7FF),
                style = MaterialTheme.typography.labelSmall
            )
        }
    }
}
