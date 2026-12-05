package io.github.aswoo.exchange.matching

import io.github.aswoo.exchange.common.Price
import io.github.aswoo.exchange.common.Quantity
import io.github.aswoo.exchange.common.notional

/**
 * 기준 구현. 일부러 느리고 단순하게 만든다: 주문을 리스트 하나에 담고, 체결할 때마다 전체를 정렬한다.
 * TreeMap이나 큐 같은 구조를 쓰지 않으므로 [OrderBook]과 같은 실수를 같이 하기 어렵다.
 */
class ReferenceBook {
    private class Resting(val id: Long, val side: Side, val price: Price, var remaining: Quantity, val sequence: Long)

    private val resting = ArrayList<Resting>()

    fun submit(order: Order): List<TradeEvent> {
        val trades = ArrayList<TradeEvent>()
        var remaining = order.quantity

        while (remaining.units > 0) {
            val maker = bestCrossing(order) ?: break
            val fill = if (remaining < maker.remaining) remaining else maker.remaining
            trades += TradeEvent(order.id, maker.id, maker.price, fill, notional(maker.price, fill))
            remaining -= fill
            maker.remaining -= fill
            if (maker.remaining.units == 0L) resting.remove(maker)
        }
        if (remaining.units > 0) resting += Resting(order.id, order.side, order.price, remaining, order.sequence)
        return trades
    }

    fun cancel(orderId: Long): CancelResult {
        val order = resting.find { it.id == orderId } ?: return CancelResult.NotFound
        resting.remove(order)
        return CancelResult.Cancelled(orderId, order.remaining)
    }

    fun snapshot(): BookSnapshot = BookSnapshot(side(Side.BUY), side(Side.SELL))

    // 가격 우선, 같은 가격은 sequence가 작은 순. 매수는 비싼 가격이, 매도는 싼 가격이 먼저다.
    private fun sorted(side: Side): List<Resting> {
        val ofSide = resting.filter { it.side == side }
        return if (side == Side.BUY) ofSide.sortedWith(compareByDescending<Resting> { it.price }.thenBy { it.sequence })
        else ofSide.sortedWith(compareBy<Resting> { it.price }.thenBy { it.sequence })
    }

    private fun bestCrossing(taker: Order): Resting? {
        val opposite = if (taker.side == Side.BUY) Side.SELL else Side.BUY
        val best = sorted(opposite).firstOrNull() ?: return null
        val crosses = if (taker.side == Side.BUY) taker.price >= best.price else taker.price <= best.price
        return if (crosses) best else null
    }

    private fun side(side: Side): List<RestingOrderView> = sorted(side).map { RestingOrderView(it.id, it.price, it.remaining) }
}
