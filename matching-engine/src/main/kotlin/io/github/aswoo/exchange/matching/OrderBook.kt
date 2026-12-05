package io.github.aswoo.exchange.matching

import io.github.aswoo.exchange.common.Money
import io.github.aswoo.exchange.common.Price
import io.github.aswoo.exchange.common.Quantity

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

class OrderBook {
    fun submit(order: Order): List<TradeEvent> = TODO("테스트를 먼저 통과시킬 구현")

    fun bestBid(): Price? = TODO()

    fun bestAsk(): Price? = TODO()
}
