package io.github.aswoo.exchange.matching

import io.github.aswoo.exchange.common.Money
import io.github.aswoo.exchange.common.Price
import io.github.aswoo.exchange.common.Quantity
import io.github.aswoo.exchange.common.notional
import java.util.TreeMap

enum class Side { BUY, SELL }

/** [sequence]는 호출자가 붙이는 논리 시각이다. 작을수록 먼저 접수된 주문이다. 엔진은 벽시계를 쓰지 않는다. */
data class Order(val id: Long, val side: Side, val price: Price, val quantity: Quantity, val sequence: Long)

/** 체결 한 건. [price]는 북에 있던 주문(maker)의 가격이고, [notional]은 한 번만 계산한 금액이다. */
data class TradeEvent(
    val takerOrderId: Long,
    val makerOrderId: Long,
    val price: Price,
    val quantity: Quantity,
    val notional: Money,
)

/** 북에 쌓인 주문 하나를 밖에서 볼 수 있게 복사한 값. */
data class RestingOrderView(val id: Long, val price: Price, val remaining: Quantity)

/** 호가창 전체의 복사본. 각 목록은 체결 우선순위 순서다(가격 우선, 같은 가격은 먼저 접수된 순). */
data class BookSnapshot(val bids: List<RestingOrderView>, val asks: List<RestingOrderView>)

/** 북에 쌓인 주문. 체결되면 [remaining]이 줄어든다. */
private class RestingOrder(val id: Long, var remaining: Quantity)

/**
 * 마켓 하나의 오더북. 지정가 주문만 다룬다.
 * 우선순위는 가격 우선, 같은 가격이면 접수 순서(= sequence 순서)다.
 * 주문은 sequence 오름차순으로 접수된다고 가정한다(시퀀서의 책임, #5). 같은 가격 레벨은 FIFO 큐다.
 */
class OrderBook {
    // 매수는 비싼 가격이, 매도는 싼 가격이 앞에 오도록 정렬한다.
    private val bids = TreeMap<Price, ArrayDeque<RestingOrder>>(compareByDescending { it })
    private val asks = TreeMap<Price, ArrayDeque<RestingOrder>>()

    /** 주문을 접수한다. 교차하는 동안 체결하고, 남은 수량은 북에 쌓는다. */
    fun submit(order: Order): List<TradeEvent> {
        require(order.quantity.units > 0) { "수량은 0보다 커야 한다" }
        val opposite = if (order.side == Side.BUY) asks else bids
        val trades = ArrayList<TradeEvent>()
        var remaining = order.quantity

        while (remaining.units > 0) {
            val level = opposite.firstEntry() ?: break
            if (!crosses(order, level.key)) break

            val queue = level.value
            val maker = queue.first()
            val fill = if (remaining < maker.remaining) remaining else maker.remaining

            // 체결 가격은 maker 가격이고, 금액은 체결 한 건에서 한 번만 계산한다.
            trades += TradeEvent(order.id, maker.id, level.key, fill, notional(level.key, fill))

            remaining -= fill
            maker.remaining -= fill
            if (maker.remaining.units == 0L) queue.removeFirst()
            if (queue.isEmpty()) opposite.remove(level.key)
        }

        if (remaining.units > 0) {
            val own = if (order.side == Side.BUY) bids else asks
            own.getOrPut(order.price) { ArrayDeque() }.addLast(RestingOrder(order.id, remaining))
        }
        return trades
    }

    /** 호가창의 현재 상태를 우선순위 순서로 복사해 돌려준다. 테스트와 상태 해시(#7)용이다. */
    fun snapshot(): BookSnapshot = BookSnapshot(view(bids), view(asks))

    private fun view(side: TreeMap<Price, ArrayDeque<RestingOrder>>): List<RestingOrderView> =
        side.flatMap { (price, queue) -> queue.map { RestingOrderView(it.id, price, it.remaining) } }

    fun bestBid(): Price? = if (bids.isEmpty()) null else bids.firstKey()

    fun bestAsk(): Price? = if (asks.isEmpty()) null else asks.firstKey()

    // 같은 가격도 체결된다(경계 포함).
    private fun crosses(order: Order, makerPrice: Price): Boolean =
        if (order.side == Side.BUY) order.price >= makerPrice else order.price <= makerPrice
}
