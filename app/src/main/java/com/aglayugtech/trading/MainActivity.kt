
package com.aglayugtech.trading

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
                    "?symbol=$symbol&interval=$tf&limit=200"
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
                    (candles + incoming).takeLast(200)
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
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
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
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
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
                        data = candles,
                        analysis = fullReport,
                        livePrice = price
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
    analysis: FullAnalysis,
    livePrice: Double? = data.lastOrNull()?.close
) {

    var xZoom by remember {
        mutableFloatStateOf(1f)
    }

    var yZoom by remember {
        mutableFloatStateOf(1f)
    }

    var panX by remember {
        mutableFloatStateOf(0f)
    }

    var panY by remember {
        mutableFloatStateOf(0f)
    }

    var selectedIndex by remember {
        mutableIntStateOf(-1)
    }

    val up = Color(0xFF089981)
    val down = Color(0xFFF23645)
    val grid = Color(0xFF303846)
    val background = Color(0xFF111C2E)

    val visibleCount = 60f
    val displayed = data.takeLast(60)
    val offsetIndex = data.size - displayed.size

    val minPrice = displayed.minOfOrNull { it.low } ?: 0.0
    val maxPrice = displayed.maxOfOrNull { it.high } ?: 1.0
    val range = (maxPrice - minPrice).coerceAtLeast(0.000001)

    val currentPrice = livePrice ?: displayed.lastOrNull()?.close

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .height(470.dp)
    ) {

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                if (selectedIndex in data.indices) {
                    "Selected candle: ${selectedIndex + 1}"
                } else {
                    "Tap a candle to select"
                },
                color = Color.White,
                style = MaterialTheme.typography.labelMedium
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

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            ) {

                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clip(RoundedCornerShape(6.dp))
                        .pointerInput(data, selectedIndex) {
                            detectTransformGestures {
                                    centroid,
                                    pan,
                                    zoomChange,
                                    _ ->

                                val oldXZoom = xZoom
                                val newXZoom =
                                    (oldXZoom * zoomChange)
                                        .coerceIn(0.5f, 6f)

                                if (selectedIndex in data.indices) {
                                    val slot =
                                        size.width / visibleCount

                                    val localIndex =
                                        selectedIndex - offsetIndex

                                    val selectedBaseX =
                                        size.width -
                                            (displayed.lastIndex -
                                                localIndex + 0.5f) *
                                            slot * newXZoom

                                    panX =
                                        size.width / 2f -
                                            selectedBaseX
                                } else {
                                    panX =
                                        centroid.x -
                                            (centroid.x - panX) *
                                            (newXZoom / oldXZoom) +
                                            pan.x
                                }

                                xZoom = newXZoom

                                val newYZoom =
                                    (yZoom * zoomChange)
                                        .coerceIn(0.5f, 6f)

                                panY =
                                    centroid.y -
                                        (centroid.y - panY) *
                                        (newYZoom / yZoom) +
                                        pan.y

                                yZoom = newYZoom
                            }
                        }
                        .pointerInput(data, xZoom, panX) {
                            detectTapGestures { tap ->

                                if (displayed.isNotEmpty()) {
                                    val slot =
                                        size.width /
                                            visibleCount * xZoom

                                    val localIndex =
                                        (
                                            (
                                                size.width +
                                                    panX -
                                                    tap.x
                                                ) / slot
                                            ).toInt()

                                    if (localIndex in displayed.indices) {
                                        selectedIndex =
                                            offsetIndex + localIndex

                                        val selectedBaseX =
                                            size.width -
                                                (
                                                    displayed.lastIndex -
                                                        localIndex + 0.5f
                                                    ) *
                                                (
                                                    size.width /
                                                        visibleCount
                                                    ) *
                                                xZoom

                                        panX =
                                            size.width / 2f -
                                                selectedBaseX
                                    }
                                }
                            }
                        }
                ) {

                    drawRect(background, size = size)

                    if (displayed.isEmpty()) {
                        return@Canvas
                    }

                    val width = size.width
                    val height = size.height
                    val slot = width / visibleCount
                    val candleWidth =
                        (slot * 0.68f * xZoom).coerceIn(2f, 18f)

                    fun xPosition(index: Int): Float {
                        return width -
                            (displayed.lastIndex - index + 0.5f) *
                            slot * xZoom +
                            panX
                    }

                    fun yPosition(value: Double): Float {
                        val base =
                            height -
                                (
                                    (value - minPrice) / range
                                    ).toFloat() * height

                        return height / 2f +
                            (base - height / 2f) * yZoom +
                            panY
                    }

                    for (i in 0..5) {
                        val y = height * i / 5f
                        drawLine(
                            grid,
                            Offset(0f, y),
                            Offset(width, y),
                            1f
                        )
                    }

                    displayed.forEachIndexed { index, candle ->

                        val x = xPosition(index)

                        if (x < -candleWidth || x > width + candleWidth) {
                            return@forEachIndexed
                        }

                        val candleColor =
                            if (candle.close >= candle.open) up else down

                        drawLine(
                            candleColor,
                            Offset(x, yPosition(candle.high)),
                            Offset(x, yPosition(candle.low)),
                            1.5f
                        )

                        val top = yPosition(
                            maxOf(candle.open, candle.close)
                        )

                        val bottom = yPosition(
                            minOf(candle.open, candle.close)
                        )

                        drawRect(
                            candleColor,
                            Offset(
                                x - candleWidth / 2f,
                                minOf(top, bottom)
                            ),
                            Size(
                                candleWidth,
                                (bottom - top).let {
                                    kotlin.math.abs(it).coerceAtLeast(2f)
                                }
                            )
                        )

                        if (offsetIndex + index == selectedIndex) {
                            drawLine(
                                Color.Yellow,
                                Offset(x, 0f),
                                Offset(x, height),
                                1.5f
                            )
                        }
                    }

                    fun drawTrend(
                        line: TrendLine?,
                        color: Color
                    ) {
                        if (line == null) return

                        val startIndex =
                            line.start.index - offsetIndex

                        val endIndex =
                            line.end.index - offsetIndex

                        if (
                            startIndex !in displayed.indices ||
                            endIndex !in displayed.indices
                        ) return

                        drawLine(
                            color,
                            Offset(
                                xPosition(startIndex),
                                yPosition(line.at(line.start.index))
                            ),
                            Offset(
                                xPosition(endIndex),
                                yPosition(line.at(line.end.index))
                            ),
                            2f
                        )
                    }

                    drawTrend(
                        analysis.originalSupport,
                        Color(0xFF2962FF)
                    )

                    drawTrend(
                        analysis.originalResistance,
                        Color(0xFFFF9800)
                    )

                    drawTrend(
                        analysis.supportLine,
                        up
                    )

                    drawTrend(
                        analysis.resistanceLine,
                        down
                    )

                    val current = currentPrice

                    if (current != null && current > 0.0) {
                        val y = yPosition(current)

                        drawLine(
                            Color(0xFFFFD54F),
                            Offset(0f, y),
                            Offset(width, y),
                            1.5f
                        )
                    }

                    val bslLevels = analysis.bsl
                        .filter { it > 0.0 }
                        .take(3)

                    val sslLevels = analysis.ssl
                        .filter { it > 0.0 }
                        .take(3)

                    (bslLevels.map {
                        it to Color(0xFFFF9800)
                    } + sslLevels.map {
                        it to Color(0xFF2962FF)
                    }).forEach { (level, color) ->

                        if (level in minPrice..maxPrice) {
                            val y = yPosition(level)

                            drawLine(
                                color.copy(alpha = 0.7f),
                                Offset(0f, y),
                                Offset(width, y),
                                1f
                            )
                        }
                    }
                }

                // Fixed-height volume panel.
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(78.dp)
                ) {

                    drawRect(background, size = size)

                    if (displayed.isEmpty()) {
                        return@Canvas
                    }

                    val width = size.width
                    val height = size.height
                    val slot = width / visibleCount
                    val maxVolume =
                        displayed.maxOfOrNull { it.volume }
                            ?.coerceAtLeast(0.000001) ?: 1.0

                    val candleWidth =
                        (slot * 0.68f * xZoom).coerceIn(2f, 18f)

                    drawLine(
                        grid,
                        Offset(0f, 0f),
                        Offset(width, 0f),
                        1f
                    )

                    displayed.forEachIndexed { index, candle ->

                        val x =
                            width -
                                (displayed.lastIndex - index + 0.5f) *
                                slot * xZoom +
                                panX

                        if (x < -candleWidth || x > width + candleWidth) {
                            return@forEachIndexed
                        }

                        val barHeight =
                            (
                                candle.volume / maxVolume
                                ).toFloat() * height * 0.85f

                        val color =
                            if (candle.close >= candle.open) up else down

                        drawRect(
                            color.copy(alpha = 0.75f),
                            Offset(
                                x - candleWidth / 2f,
                                height - barHeight
                            ),
                            Size(
                                candleWidth,
                                barHeight.coerceAtLeast(1f)
                            )
                        )
                    }
                }
            }

            // Right-side price scale.
            Canvas(
                modifier = Modifier
                    .width(78.dp)
                    .fillMaxHeight()
            ) {

                drawRect(background, size = size)

                if (displayed.isEmpty()) {
                    return@Canvas
                }

                val height = size.height
                val pricePaint = android.graphics.Paint().apply {
                    color = android.graphics.Color.LTGRAY
                    textSize = 25f
                    isAntiAlias = true
                    textAlign = android.graphics.Paint.Align.CENTER
                }

                fun yPosition(value: Double): Float {
                    val base =
                        height -
                            (
                                (value - minPrice) / range
                                ).toFloat() * height

                    return height / 2f +
                        (base - height / 2f) * yZoom +
                        panY
                }

                for (i in 0..6) {
                    val value =
                        maxPrice - range * i / 6.0

                    val y = yPosition(value)

                    if (y > 12f && y < height - 12f) {
                        drawContext.canvas.nativeCanvas.drawText(
                            "%.2f".format(value),
                            size.width / 2f,
                            y,
                            pricePaint
                        )
                    }
                }

                currentPrice?.let { current ->

                    if (current > 0.0) {
                        val y = yPosition(current)

                        drawRect(
                            Color(0xFFFFD54F),
                            Offset(
                                1f,
                                y - 16f
                            ),
                            Size(
                                size.width - 2f,
                                32f
                            )
                        )

                        val currentPaint =
                            android.graphics.Paint().apply {
                                color =
                                    android.graphics.Color.BLACK
                                textSize = 22f
                                isAntiAlias = true
                                textAlign =
                                    android.graphics.Paint.Align.CENTER
                                typeface =
                                    android.graphics.Typeface.DEFAULT_BOLD
                            }

                        drawContext.canvas.nativeCanvas.drawText(
                            "%.2f".format(current),
                            size.width / 2f,
                            y + 7f,
                            currentPaint
                        )
                    }
                }
            }
        }

        Text(
            "Pinch to zoom • Tap candle to focus • Volume stays aligned",
            color = Color(0xFF7AA7FF),
            style = MaterialTheme.typography.bodySmall
        )
    }
}
