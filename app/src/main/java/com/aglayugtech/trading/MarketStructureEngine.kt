
package com.aglayugtech.trading

/**
 * MARKETPULSE AI
 * Market Structure Engine
 *
 * Potential Swing -> Opposite Swing Structure -> Confirmed Swing
 *
 * This module is independent of the existing UI and Firebase code.
 */
data class MarketCandle(
    val time: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double
)

enum class SwingType {
    HIGH, LOW
}

data class StructureSwingPoint(
    val index: Int,
    val time: Long,
    val price: Double,
    val type: SwingType,
    val confirmed: Boolean
)

enum class TrendDirection {
    UPTREND,
    DOWNTREND,
    UNKNOWN
}

enum class TrendStatus {
    ACTIVE,
    POSSIBLE_CHANGE,
    CHANGE_CONFIRMED
}

data class TrendResult(
    val direction: TrendDirection,
    val status: TrendStatus,
    val startLevel: Double?,
    val message: String
)

data class MarketStructureResult(
    val potentialSwings: List<StructureSwingPoint>,
    val confirmedSwings: List<StructureSwingPoint>,
    val trend: TrendResult
)

class MarketStructureEngine(
    private val leftBars: Int = 2,
    private val rightBars: Int = 2
) {

    init {
        require(leftBars >= 1)
        require(rightBars >= 1)
    }

    fun analyze(candles: List<MarketCandle>): MarketStructureResult {

        if (candles.size < leftBars + rightBars + 1) {
            return emptyResult()
        }

        val potential = detectPotentialSwings(candles)
        val confirmed = confirmUsingNextSwingStructure(potential)
        val trend = identifyTrend(confirmed)

        return MarketStructureResult(
            potentialSwings = potential,
            confirmedSwings = confirmed,
            trend = trend
        )
    }

    private fun detectPotentialSwings(
        candles: List<MarketCandle>
    ): List<StructureSwingPoint> {

        val result = mutableListOf<StructureSwingPoint>()

        for (i in leftBars until candles.size - rightBars) {

            val current = candles[i]

            val left = candles.subList(i - leftBars, i)
            val right = candles.subList(i + 1, i + rightBars + 1)

            val isSwingHigh =
                left.all { current.high > it.high } &&
                right.all { current.high > it.high }

            val isSwingLow =
                left.all { current.low < it.low } &&
                right.all { current.low < it.low }

            if (isSwingHigh) {
                result.add(
                    StructureSwingPoint(
                        index = i,
                        time = current.time,
                        price = current.high,
                        type = SwingType.HIGH,
                        confirmed = false
                    )
                )
            }

            if (isSwingLow) {
                result.add(
                    StructureSwingPoint(
                        index = i,
                        time = current.time,
                        price = current.low,
                        type = SwingType.LOW,
                        confirmed = false
                    )
                )
            }
        }

        return result.sortedBy { it.index }
    }

    /**
     * A potential swing becomes confirmed only after
     * an opposite swing structure appears after it.
     *
     * This avoids confirming a swing from one opposite candle.
     */
    private fun confirmUsingNextSwingStructure(
        potential: List<StructureSwingPoint>
    ): List<StructureSwingPoint> {

        if (potential.size < 2) return emptyList()

        val confirmed = mutableListOf<StructureSwingPoint>()

        for (i in 0 until potential.lastIndex) {

            val current = potential[i]
            val next = potential[i + 1]

            if (current.type != next.type) {
                confirmed.add(
                    current.copy(confirmed = true)
                )
            }
        }

        return confirmed
    }

    /**
     * User-defined initial trend rules:
     *
     * Support -> Resistance -> New Support
     * New Support above previous Support = Uptrend
     *
     * Resistance -> Support -> New Resistance
     * New Resistance below previous Resistance = Downtrend
     */
    private fun identifyTrend(
        swings: List<StructureSwingPoint>
    ): TrendResult {

        if (swings.size < 3) {
            return unknownTrend("Waiting for confirmed swing structure")
        }

        val recent = swings.takeLast(3)

        val first = recent[0]
        val second = recent[1]
        val third = recent[2]

        // Support -> Resistance -> Higher Support
        if (
            first.type == SwingType.LOW &&
            second.type == SwingType.HIGH &&
            third.type == SwingType.LOW
        ) {
            return if (third.price > first.price) {
                TrendResult(
                    direction = TrendDirection.UPTREND,
                    status = TrendStatus.ACTIVE,
                    startLevel = first.price,
                    message = "UPTREND START"
                )
            } else {
                unknownTrend("Higher support not confirmed")
            }
        }

        // Resistance -> Support -> Lower Resistance
        if (
            first.type == SwingType.HIGH &&
            second.type == SwingType.LOW &&
            third.type == SwingType.HIGH
        ) {
            return if (third.price < first.price) {
                TrendResult(
                    direction = TrendDirection.DOWNTREND,
                    status = TrendStatus.ACTIVE,
                    startLevel = first.price,
                    message = "DOWNTREND START"
                )
            } else {
                unknownTrend("Lower resistance not confirmed")
            }
        }

        return unknownTrend("Waiting for valid trend structure")
    }

    private fun emptyResult() = MarketStructureResult(
        potentialSwings = emptyList(),
        confirmedSwings = emptyList(),
        trend = unknownTrend("Not enough candle data")
    )

    private fun unknownTrend(message: String) = TrendResult(
        direction = TrendDirection.UNKNOWN,
        status = TrendStatus.ACTIVE,
        startLevel = null,
        message = message
    )
}
