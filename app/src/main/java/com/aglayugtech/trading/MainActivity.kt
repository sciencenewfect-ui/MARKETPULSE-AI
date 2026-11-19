package com.aglayugtech.trading

import android.os.Bundle
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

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
                    } catch (_: Exception) {}
                }

                override fun onFailure(
                    ws: WebSocket,
                    t: Throwable,
                    response: Response?
                ) {
                    onStatus("Feed error: ${t.message ?: "unknown"}")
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
            .url("wss://stream.binance.com:9443/ws/${symbol.lowercase()}@kline_${timeframe}")
            .build()

        candleSocket = client.newWebSocket(
            candle,
            object : WebSocketListener() {
                override fun onMessage(ws: WebSocket, text: String) {
                    try {
                        val k = JSONObject(text).getJSONObject("k")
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
                    } catch (_: Exception) {}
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

    suspend fun candles(symbol: String, tf: String) =
        withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url("https://api.binance.com/api/v3/klines?symbol=$symbol&interval=$tf&limit=200")
                .build()

            client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) throw IOException("HTTP ${r.code}")

                val a = JSONArray(r.body?.string() ?: "[]")

                (0 until a.length()).map { i ->
                    val x = a.getJSONArray(i)
                    Candle(
                        x.getLong(0),
                        x.getString(1).toDouble(),
                        x.getString(2).toDouble(),
                        x.getString(3).toDouble(),
                        x.getString(4).toDouble(),
                        x.getString(5).toDouble()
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
        kotlin.math.abs(it - (candles.lastOrNull()?.close ?: it))
    }

    val nearestSsl = full.ssl.minByOrNull {
        kotlin.math.abs(it - (candles.lastOrNull()?.close ?: it))
    }

    return SetupReport(
        trend = full.trend,
        pressure = full.pressure,
        bsl = nearestBsl,
        ssl = nearestSsl,
        sweep = full.sweep,
        signal = full.signal,
        reason = full.explanation.joinToString(" ").ifBlank {
            "Insufficient candle data for analysis."
        }
    )
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MarketPulseCustomerFlow { App() } }
    }
}

@Composable
fun App() {
    val feed = remember { PublicMarketFeed() }

    var symbol by remember { mutableStateOf("BTCUSDT") }
    var tf by remember { mutableStateOf("1m") }
    var price by remember { mutableStateOf<Double?>(null) }
    var status by remember { mutableStateOf("Connecting…") }
    var candles by remember { mutableStateOf<List<Candle>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }

    val context = LocalContext.current
    val affiliateUrl = "https://coinswitch.co/pro/signup?code=ZUBQFCc"

    val fullReport = remember(candles) {
        MarketAnalysisEngine.analyze(candles)
    }

    DisposableEffect(symbol, tf) {
        feed.connect(
            symbol,
            tf,
            { price = it },
            { incoming ->
                candles = if (candles.lastOrNull()?.time == incoming.time) {
                    candles.dropLast(1) + incoming
                } else {
                    (candles + incoming).takeLast(200)
                }
            },
            { status = it }
        )

        onDispose { feed.close() }
    }

    LaunchedEffect(symbol, tf) {
        try {
            candles = feed.candles(symbol, tf)
            error = null
        } catch (e: Exception) {
            error = e.message
        }
    }

    val dark = darkColorScheme(
        primary = Color(0xFF55D6BE),
        secondary = Color(0xFF7AA7FF),
        background = Color(0xFF0B1220),
        surface = Color(0xFF111C2E),
        onBackground = Color(0xFFE8EEF8),
        onSurface = Color(0xFFE8EEF8)
    )

    MaterialTheme(colorScheme = dark) {
        Scaffold(containerColor = dark.background) { p ->
            LazyColumn(
                Modifier.fillMaxSize().padding(p).padding(16.dp),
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
                }

                item {
                    Text("CRYPTO MARKET", style = MaterialTheme.typography.titleMedium)

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("BTCUSDT", "ETHUSDT", "SOLUSDT", "BNBUSDT").forEach { s ->
                            FilterChip(
                                selected = symbol == s,
                                onClick = {
                                    symbol = s
                                    price = null
                                    candles = emptyList()
                                },
                                label = { Text(s.removeSuffix("USDT")) }
                            )
                        }
                    }

                    Text("Live Price: " + (price?.let {
                        "%,.2f".format(it) + " USDT"
                    } ?: "—"))

                    Text(
                        status,
                        color = if (status.startsWith("LIVE")) dark.primary
                        else Color(0xFFFFC16B)
                    )

                    error?.let {
                        Text("History error: $it", color = Color(0xFFFF7185))
                    }
                }

                item {
                    Text("Timeframe")

                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf("1m", "5m", "15m", "30m", "1h", "4h", "1d").forEach { v ->
                            FilterChip(
                                selected = tf == v,
                                onClick = {
                                    tf = v
                                    candles = emptyList()
                                },
                                label = { Text(v) }
                            )
                        }
                    }
                }

                item {
                    Text(
                        "Live Candlestick Chart",
                        style = MaterialTheme.typography.titleMedium
                    )

                    CandlestickChart(candles, fullReport)

                    Text(
                        "Chart overlays: Original lines • Migrated lines • Potential BSL / SSL",
                        style = MaterialTheme.typography.bodySmall,
                        color = dark.secondary
                    )
                }

                item {
                    HorizontalDivider()
                    Text(
                        "MASTER MARKET ANALYSIS",
                        style = MaterialTheme.typography.titleMedium,
                        color = dark.primary
                    )

                    val fr = fullReport
                    val col = when (fr.signal) {
                        "BUY SETUP WATCH" -> dark.primary
                        "SELL SETUP WATCH" -> Color(0xFFFF7185)
                        else -> Color(0xFFFFC16B)
                    }

                    Text(fr.signal, style = MaterialTheme.typography.headlineSmall, color = col)
                    Text("Structure: ${fr.trend}")
                    Text("Candle pressure: ${fr.pressure}")
                    Text("Trendline scenario: ${fr.scenario} • ${fr.gapState}")
                    Text("Liquidity: ${fr.sweep}")

                    Text("Potential BSL: ${
                        fr.bsl.take(3).joinToString { "%.2f".format(it) }
                            .ifEmpty { "Not detected" }
                    }")

                    Text("Potential SSL: ${
                        fr.ssl.take(3).joinToString { "%.2f".format(it) }
                            .ifEmpty { "Not detected" }
                    }")

                    Text(
                        if (fr.signal == "WAIT") {
                            "No confirmed setup. Entry, stop and target are hidden until the conditions align."
                        } else {
                            "Entry: ${fr.entry?.let { "%.2f".format(it) } ?: "—"} • " +
                            "Stop: ${fr.stop?.let { "%.2f".format(it) } ?: "—"} • " +
                            "Target: ${fr.target?.let { "%.2f".format(it) } ?: "—"}"
                        }
                    )

                    Text(
                        "Research heuristic only; not a validated trading strategy.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFFFC16B)
                    )
                }

                item {
                    HorizontalDivider()
                    Text("INDIAN MARKET", style = MaterialTheme.typography.titleMedium)
                    Text("Planned watchlists: NIFTY 50 • NIFTY F&O • AI & Technology stocks • eligible stock F&O")
                    Text("Indian live data is not connected in this build. Exchange-authorized data source and licensing are required.")
                }

                item {
                    HorizontalDivider()
                    Text("CoinSwitch Affiliate")
                    Button(
                        onClick = {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(affiliateUrl))
                            )
                        }
                    ) {
                        Text("Continue to CoinSwitch")
                    }
                    Text("Affiliate link: ZUBQFCc", style = MaterialTheme.typography.bodySmall)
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
fun CandlestickChart(
    data: List<Candle>,
    analysis: FullAnalysis
) {
    val up = Color(0xFF089981)
    val down = Color(0xFFF23645)
    val grid = Color(0xFFE6E8EB)
    val bg = Color.White

    var xZoom by remember { mutableFloatStateOf(1f) }
    var yZoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }

    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            TextButton(
                onClick = {
                    xZoom = 1f
                    yZoom = 1f
                    pan = Offset.Zero
                }
            ) {
                Text("Reset chart")
            }
        }

        Canvas(
            Modifier
                .fillMaxWidth()
                .height(465.dp)
                .clip(RoundedCornerShape(12.dp))
                .pointerInput(data, analysis) {
                    detectTransformGestures { _, panChange, zoomChange, _ ->
                        pan = Offset(
                            (pan.x + panChange.x).coerceIn(-size.width * 4f, size.width * 4f),
                            (pan.y + panChange.y).coerceIn(-size.height * 4f, size.height * 4f)
                        )
                    }
                }
        ) {
            drawRect(bg, size = size)

            val left = 8.dp.toPx()
            val right = size.width - 8.dp.toPx()
            val top = 10.dp.toPx()
            val bottom = size.height * 0.73f
            val volTop = size.height * 0.80f

            for (i in 0..4) {
                val yy = top + (bottom - top) * i / 4f
                drawLine(grid, Offset(left, yy), Offset(right, yy), 0.8.dp.toPx())
            }

            drawLine(
                grid,
                Offset(left, volTop),
                Offset(right, volTop),
                0.8.dp.toPx()
            )

            val cs = data.takeLast(60)
            if (cs.isEmpty()) return@Canvas

            val rawMin = cs.minOf { it.low }
            val rawMax = cs.maxOf { it.high }
            val rawRange = (rawMax - rawMin).takeIf { it > 0.0 } ?: 1.0

            val nearby = (analysis.bsl + analysis.ssl).filter {
                it.isFinite() &&
                it in (rawMin - rawRange * 0.08)..(rawMax + rawRange * 0.08)
            }

            val minPrice = minOf(rawMin, nearby.minOrNull() ?: rawMin)
            val maxPrice = maxOf(rawMax, nearby.maxOrNull() ?: rawMax)
            val range = (maxPrice - minPrice).takeIf { it > 0.0 } ?: 1.0

            val maxVol = cs.maxOf { it.volume }.coerceAtLeast(1.0)
            val slot = (right - left) / cs.size
            val candleWidth = (slot * 0.72f).coerceIn(3.dp.toPx(), 14.dp.toPx())

            fun baseY(price: Double): Float {
                return bottom - (((price - minPrice) / range).toFloat() * (bottom - top))
            }

            fun dataX(index: Int): Float = left + slot * (index + 0.5f)

            // Candles and volume share the same Canvas and background.
            drawContext.canvas.save()
            drawContext.canvas.clipRect(left, top, right, size.height - 2.dp.toPx())

            drawContext.transform.translate(pan.x, pan.y)
            drawContext.transform.scale(xZoom, yZoom, Offset(left, bottom))

            cs.forEachIndexed { i, c ->
                val x = dataX(i)
                val color = if (c.close >= c.open) up else down

                drawLine(
                    color,
                    Offset(x, baseY(c.high)),
                    Offset(x, baseY(c.low)),
                    1.8.dp.toPx()
                )

                val bodyTop = baseY(maxOf(c.open, c.close))
                val bodyBottom = baseY(minOf(c.open, c.close))

                drawRect(
                    color,
                    Offset(x - candleWidth / 2, bodyTop),
                    Size(candleWidth, (bodyBottom - bodyTop).coerceAtLeast(2.5f))
                )

                val vh = (c.volume / maxVol).toFloat() *
                    (size.height - volTop - 8.dp.toPx())

                drawRect(
                    color.copy(alpha = 0.32f),
                    Offset(x - candleWidth / 2, size.height - vh - 4.dp.toPx()),
                    Size(candleWidth, vh.coerceAtLeast(1f))
                )
            }

            val engineWindow = minOf(data.size, 180)
            val indexOffset = maxOf(0, engineWindow - minOf(data.size, 60))

            fun drawTrend(
                line: TrendLine?,
                color: Color,
                dashed: Boolean = false
            ) {
                if (line == null) return

                val from = maxOf(line.start.index, indexOffset)
                val to = minOf(line.end.index, indexOffset + cs.lastIndex)
                if (from >= to) return

                val a = from - indexOffset
                val b = to - indexOffset

                val effect = if (dashed) {
                    androidx.compose.ui.graphics.PathEffect.dashPathEffect(
                        floatArrayOf(7.dp.toPx(), 5.dp.toPx())
                    )
                } else null

                drawLine(
                    color,
                    Offset(dataX(a), baseY(line.at(from))),
                    Offset(dataX(b), baseY(line.at(to))),
                    2.dp.toPx(),
                    pathEffect = effect
                )
            }

            drawTrend(analysis.originalSupport, Color(0xFF2962FF).copy(alpha = 0.65f), true)
            drawTrend(analysis.originalResistance, Color(0xFFFF9800).copy(alpha = 0.65f), true)
            drawTrend(analysis.supportLine, up)
            drawTrend(analysis.resistanceLine, down)

            val current = cs.last().close
            val above = analysis.bsl.filter { it > current }.sorted().take(2)
            val below = analysis.ssl.filter { it < current }.sortedDescending().take(2)

            (
                above.map { it to Color(0xFFFF9800) } +
                below.map { it to Color(0xFF2962FF) }
            ).forEach { (level, color) ->
                if (level in minPrice..maxPrice) {
                    val yy = baseY(level)
                    drawLine(
                        color.copy(alpha = 0.75f),
                        Offset(left, yy),
                        Offset(right, yy),
                        1.2.dp.toPx(),
                        pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(
                            floatArrayOf(5.dp.toPx(), 5.dp.toPx())
                        )
                    )
                }
            }

            drawContext.canvas.restore()
        }

        // Independent X-axis zoom handle
        Box(
            Modifier
                .fillMaxWidth()
                .height(42.dp)
                .pointerInput(Unit) {
                    detectDragGestures { change, drag ->
                        change.consume()
                        xZoom = (xZoom + drag.x / size.width * 2.5f)
                            .coerceIn(0.65f, 8f)
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Text(
                "↔ TIME SCALE • drag left / right",
                color = Color(0xFF2962FF),
                style = MaterialTheme.typography.labelMedium
            )
        }

        // Independent Y-axis zoom handle
        Box(
            Modifier
                .fillMaxWidth()
                .height(42.dp)
                .pointerInput(Unit) {
                    detectDragGestures { change, drag ->
                        change.consume()
                        yZoom = (yZoom - drag.y / size.height * 2.5f)
                            .coerceIn(0.65f, 8f)
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Text(
                "↕ PRICE SCALE • drag up / down",
                color = Color(0xFF089981),
                style = MaterialTheme.typography.labelMedium
            )
        }

        Text(
            "Chart: one-finger drag to pan • use separate TIME and PRICE controls for independent X/Y zoom",
            style = MaterialTheme.typography.bodySmall,
            color = Color(0xFF7AA7FF)
        )
    }
}


/**
 * Customer journey preview for MARKETPULSE AI.
 * This is a UI-only demonstration: it does not collect money, verify a payment,
 * activate a paid entitlement, or confirm a CoinSwitch account connection.
 */
private enum class CustomerFlowStep {
    MEMBERSHIP,
    PAYMENT,
    PAYMENT_DEMO_SUCCESS,
    COINSWITCH,
    DASHBOARD
}

@Composable
private fun MarketPulseCustomerFlow(
    openDashboard: @Composable () -> Unit
) {
    var step by remember { mutableStateOf(CustomerFlowStep.MEMBERSHIP) }
    var selectedPlan by remember { mutableStateOf(0) }
    var selectedPayment by remember { mutableStateOf("Google Pay") }

    val plans = listOf(
        Triple("Monthly", "₹3,500", "30 days"),
        Triple("6 Months", "₹15,000", "180 days"),
        Triple("Yearly", "₹25,000", "365 days"),
        Triple("Lifetime", "₹45,000", "One-time")
    )

    val colors = darkColorScheme(
        primary = Color(0xFF55D6BE),
        secondary = Color(0xFF7AA7FF),
        background = Color(0xFF0B1220),
        surface = Color(0xFF111C2E),
        onBackground = Color(0xFFE8EEF8),
        onSurface = Color(0xFFE8EEF8)
    )

    val plan = plans[selectedPlan]
    val affiliateUrl = "https://coinswitch.co/pro/signup?code=ZUBQFCc"
    val context = LocalContext.current

    MaterialTheme(colorScheme = colors) {
        when (step) {
            CustomerFlowStep.DASHBOARD -> openDashboard()

            CustomerFlowStep.MEMBERSHIP -> Scaffold(
                containerColor = colors.background
            ) { padding ->
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(padding).padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(13.dp)
                ) {
                    item {
                        Text(
                            "MARKETPULSE AI",
                            style = MaterialTheme.typography.headlineMedium,
                            color = colors.primary
                        )
                        Text(
                            "MEMBERSHIP ACCESS",
                            style = MaterialTheme.typography.titleLarge
                        )
                        Text(
                            "Choose a plan to explore the customer experience.",
                            color = colors.secondary
                        )
                    }

                    items(plans.size) { index ->
                        val item = plans[index]
                        Card(
                            onClick = { selectedPlan = index },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(15.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = if (selectedPlan == index)
                                    Color(0xFF173B43) else colors.surface
                            ),
                            border = if (selectedPlan == index)
                                androidx.compose.foundation.BorderStroke(1.dp, colors.primary)
                            else null
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        item.first,
                                        style = MaterialTheme.typography.titleMedium
                                    )
                                    Text(item.third, color = colors.secondary)
                                }
                                Text(
                                    item.second,
                                    color = colors.primary,
                                    style = MaterialTheme.typography.titleLarge
                                )
                            }
                        }
                    }

                    item {
                        Button(
                            onClick = { step = CustomerFlowStep.PAYMENT },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Continue • ${plan.second}")
                        }
                        Text(
                            "Preview only — no payment is collected on this screen.",
                            color = Color(0xFFFFC16B),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            CustomerFlowStep.PAYMENT -> Scaffold(
                containerColor = colors.background
            ) { padding ->
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(padding).padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(13.dp)
                ) {
                    item {
                        Text(
                            "PAYMENT METHOD",
                            style = MaterialTheme.typography.headlineSmall
                        )
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = colors.surface
                            )
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(16.dp),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column {
                                    Text("${plan.first} Membership")
                                    Text(plan.third, color = colors.secondary)
                                }
                                Text(
                                    plan.second,
                                    color = colors.primary,
                                    style = MaterialTheme.typography.titleLarge
                                )
                            }
                        }
                        Text("Choose UPI app", color = colors.secondary)
                    }

                    items(listOf("Google Pay", "PhonePe", "Paytm", "Other UPI").size) { index ->
                        val methods = listOf(
                            "Google Pay",
                            "PhonePe",
                            "Paytm",
                            "Other UPI"
                        )
                        val method = methods[index]

                        Card(
                            onClick = { selectedPayment = method },
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(
                                containerColor = if (selectedPayment == method)
                                    Color(0xFF173B43) else colors.surface
                            ),
                            border = if (selectedPayment == method)
                                androidx.compose.foundation.BorderStroke(1.dp, colors.primary)
                            else null
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = selectedPayment == method,
                                    onClick = { selectedPayment = method }
                                )
                                Text(method)
                            }
                        }
                    }

                    item {
                        Button(
                            onClick = {
                                step = CustomerFlowStep.PAYMENT_DEMO_SUCCESS
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Preview $selectedPayment payment")
                        }

                        Text(
                            "Demo navigation only. No UPI app is launched and no money is charged.",
                            color = Color(0xFFFFC16B),
                            style = MaterialTheme.typography.bodySmall
                        )

                        OutlinedButton(
                            onClick = { step = CustomerFlowStep.MEMBERSHIP },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Back")
                        }
                    }
                }
            }

            CustomerFlowStep.PAYMENT_DEMO_SUCCESS -> Scaffold(
                containerColor = colors.background
            ) { padding ->
                Column(
                    Modifier.fillMaxSize().padding(padding).padding(22.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Text(
                        "PAYMENT SUCCESSFUL",
                        color = colors.primary,
                        style = MaterialTheme.typography.headlineSmall
                    )

                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = Color(0xFF17352F)
                        )
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(7.dp)
                        ) {
                            Text(
                                "✓ Demo payment confirmation",
                                color = colors.primary
                            )
                            Text("${plan.first} • ${plan.second}")
                            Text(
                                "This is a simulated screen only. No payment was made and membership is not activated.",
                                color = Color(0xFFFFD28A),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }

                    Button(
                        onClick = { step = CustomerFlowStep.COINSWITCH },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Continue to CoinSwitch screen")
                    }

                    OutlinedButton(
                        onClick = { step = CustomerFlowStep.PAYMENT },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Back to payment")
                    }
                }
            }

            CustomerFlowStep.COINSWITCH -> Scaffold(
                containerColor = colors.background
            ) { padding ->
                Column(
                    Modifier.fillMaxSize().padding(padding).padding(22.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Text(
                        "COINSWITCH ONBOARDING",
                        color = colors.primary,
                        style = MaterialTheme.typography.headlineSmall
                    )

                    Text(
                        "Continue using the CoinSwitch referral link. Account creation and connection are completed on CoinSwitch, not verified by this preview."
                    )

                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = colors.surface
                        )
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                "CoinSwitch",
                                style = MaterialTheme.typography.titleLarge
                            )
                            Text(
                                "Crypto exchange • Referral onboarding",
                                color = colors.secondary
                            )
                            Button(
                                onClick = {
                                    context.startActivity(
                                        Intent(
                                            Intent.ACTION_VIEW,
                                            Uri.parse(affiliateUrl)
                                        )
                                    )
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Open CoinSwitch")
                            }
                        }
                    }

                    Button(
                        onClick = { step = CustomerFlowStep.DASHBOARD },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Open Trading Dashboard (Preview)")
                    }

                    OutlinedButton(
                        onClick = { step = CustomerFlowStep.MEMBERSHIP },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Restart customer journey")
                    }
                }
            }
        }
    }
}
