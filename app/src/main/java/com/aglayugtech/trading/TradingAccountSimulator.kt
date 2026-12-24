package com.aglayugtech.trading

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Local BTCUSD 1-lot paper-trading account.
 *
 * The account is a simulator only: it does not send orders to an exchange or broker.
 * Equity is always calculated as settled balance + the current open position P&L,
 * so live price updates never get added repeatedly to the settled balance.
 */
internal class TradingAccountSimulator(context: Context) {
    enum class Side { BUY, SELL }

    data class OpenPosition(
        val side: Side,
        val entryPriceUsd: Double,
        val openedAtMillis: Long
    )

    data class ClosedTrade(
        val side: Side,
        val entryPriceUsd: Double,
        val exitPriceUsd: Double,
        val profitLossUsd: Double,
        val profitLossInr: Double,
        val openedAtMillis: Long,
        val closedAtMillis: Long
    )

    data class Snapshot(
        val settledFundInr: Double,
        val openProfitLossUsd: Double,
        val openProfitLossInr: Double,
        val liveFundInr: Double,
        val openPosition: OpenPosition?,
        val history: List<ClosedTrade>
    )

    sealed class TradeActionResult {
        data class Opened(val position: OpenPosition) : TradeActionResult()
        data class Closed(val trade: ClosedTrade, val snapshot: Snapshot) : TradeActionResult()
        data object AlreadyOpen : TradeActionResult()
        data object NoOpenPosition : TradeActionResult()
        data object InvalidPrice : TradeActionResult()
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private var settledFundInr: Double = prefs.getFloat(KEY_SETTLED_FUND, INITIAL_FUND_INR.toFloat()).toDouble()
    private var openPosition: OpenPosition? = readOpenPosition()
    private val history = readHistory().toMutableList()

    @Synchronized
    fun snapshot(currentBtcPriceUsd: Double?, usdInrRate: Double): Snapshot {
        val position = openPosition
        val validRate = usdInrRate.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val pnlUsd = if (position != null && currentBtcPriceUsd != null &&
            currentBtcPriceUsd.isFinite() && currentBtcPriceUsd > 0.0
        ) {
            val movement = currentBtcPriceUsd - position.entryPriceUsd
            movement * if (position.side == Side.BUY) 1.0 else -1.0
        } else 0.0
        val pnlInr = pnlUsd * validRate
        return Snapshot(
            settledFundInr = settledFundInr,
            openProfitLossUsd = pnlUsd,
            openProfitLossInr = pnlInr,
            liveFundInr = settledFundInr + pnlInr,
            openPosition = position,
            history = history.toList()
        )
    }

    @Synchronized
    fun open(side: Side, currentBtcPriceUsd: Double, nowMillis: Long = System.currentTimeMillis()): TradeActionResult {
        if (!currentBtcPriceUsd.isFinite() || currentBtcPriceUsd <= 0.0) return TradeActionResult.InvalidPrice
        if (openPosition != null) return TradeActionResult.AlreadyOpen
        val position = OpenPosition(side, currentBtcPriceUsd, nowMillis)
        openPosition = position
        persist()
        return TradeActionResult.Opened(position)
    }

    @Synchronized
    fun close(currentBtcPriceUsd: Double, usdInrRate: Double, nowMillis: Long = System.currentTimeMillis()): TradeActionResult {
        val position = openPosition ?: return TradeActionResult.NoOpenPosition
        if (!currentBtcPriceUsd.isFinite() || currentBtcPriceUsd <= 0.0 ||
            !usdInrRate.isFinite() || usdInrRate <= 0.0
        ) return TradeActionResult.InvalidPrice

        // 1 lot is modelled as 1 BTC, using the agreed BTCUSD reference contract size.
        val movementUsd = currentBtcPriceUsd - position.entryPriceUsd
        val pnlUsd = movementUsd * if (position.side == Side.BUY) 1.0 else -1.0
        val pnlInr = pnlUsd * usdInrRate
        val trade = ClosedTrade(
            side = position.side,
            entryPriceUsd = position.entryPriceUsd,
            exitPriceUsd = currentBtcPriceUsd,
            profitLossUsd = pnlUsd,
            profitLossInr = pnlInr,
            openedAtMillis = position.openedAtMillis,
            closedAtMillis = nowMillis
        )

        // Settle the result exactly once, then remove the floating position.
        settledFundInr += pnlInr
        history.add(0, trade)
        if (history.size > MAX_HISTORY_ITEMS) history.removeAt(history.lastIndex)
        openPosition = null
        persist()
        return TradeActionResult.Closed(trade, snapshot(null, usdInrRate))
    }

    @Synchronized
    fun hasOpenPosition(): Boolean = openPosition != null

    @Synchronized
    private fun persist() {
        val editor = prefs.edit()
            .putFloat(KEY_SETTLED_FUND, settledFundInr.toFloat())
            .putString(KEY_HISTORY, encodeHistory(history))
        val position = openPosition
        if (position == null) {
            editor.remove(KEY_OPEN_POSITION)
        } else {
            editor.putString(KEY_OPEN_POSITION, JSONObject().apply {
                put("side", position.side.name)
                put("entryPriceUsd", position.entryPriceUsd)
                put("openedAtMillis", position.openedAtMillis)
            }.toString())
        }
        editor.apply()
    }

    private fun readOpenPosition(): OpenPosition? = runCatching {
        val json = prefs.getString(KEY_OPEN_POSITION, null) ?: return null
        val obj = JSONObject(json)
        OpenPosition(
            side = Side.valueOf(obj.getString("side")),
            entryPriceUsd = obj.getDouble("entryPriceUsd"),
            openedAtMillis = obj.getLong("openedAtMillis")
        ).takeIf { it.entryPriceUsd.isFinite() && it.entryPriceUsd > 0.0 }
    }.getOrNull()

    private fun readHistory(): List<ClosedTrade> = runCatching {
        val json = prefs.getString(KEY_HISTORY, null) ?: return emptyList()
        val array = JSONArray(json)
        buildList {
            for (index in 0 until array.length()) {
                val obj = array.getJSONObject(index)
                add(
                    ClosedTrade(
                        side = Side.valueOf(obj.getString("side")),
                        entryPriceUsd = obj.getDouble("entryPriceUsd"),
                        exitPriceUsd = obj.getDouble("exitPriceUsd"),
                        profitLossUsd = obj.getDouble("profitLossUsd"),
                        profitLossInr = obj.getDouble("profitLossInr"),
                        openedAtMillis = obj.getLong("openedAtMillis"),
                        closedAtMillis = obj.getLong("closedAtMillis")
                    )
                )
            }
        }
    }.getOrDefault(emptyList())

    private fun encodeHistory(trades: List<ClosedTrade>): String = JSONArray().apply {
        trades.forEach { trade ->
            put(JSONObject().apply {
                put("side", trade.side.name)
                put("entryPriceUsd", trade.entryPriceUsd)
                put("exitPriceUsd", trade.exitPriceUsd)
                put("profitLossUsd", trade.profitLossUsd)
                put("profitLossInr", trade.profitLossInr)
                put("openedAtMillis", trade.openedAtMillis)
                put("closedAtMillis", trade.closedAtMillis)
            })
        }
    }.toString()

    companion object {
        private const val PREFS_NAME = "marketpulse_trading_account_v1"
        private const val KEY_SETTLED_FUND = "settled_fund_inr"
        private const val KEY_OPEN_POSITION = "open_position"
        private const val KEY_HISTORY = "trade_history"
        private const val MAX_HISTORY_ITEMS = 500
        const val INITIAL_FUND_INR = 1_000_000.0
    }
}
