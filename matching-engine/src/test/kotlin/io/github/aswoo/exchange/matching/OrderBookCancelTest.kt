package io.github.aswoo.exchange.matching

import io.github.aswoo.exchange.common.Price
import io.github.aswoo.exchange.common.Quantity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** 명세 #4: 취소 후 사라짐, 부분체결 후 취소, 실패 취소(상태 불변), 중복 id 거부. */
class OrderBookCancelTest {
    private fun price(units: Long) = Price(units, 0)
    private fun qty(units: Long) = Quantity(units, 0)
    private fun order(id: Long, side: Side, price: Long, quantity: Long, sequence: Long = id) =
        Order(id, side, price(price), qty(quantity), sequence)

    private fun OrderBook.askIds() = snapshot().asks.map { it.id }
    private fun OrderBook.bidIds() = snapshot().bids.map { it.id }

    // 1. 취소한 주문은 북에서 사라지고 최우선 호가가 갱신된다
    @Test
    fun `최우선 매도 주문을 취소하면 사라지고 다음 호가가 최우선이 된다`() {
        val book = OrderBook()
        book.submit(order(1, Side.SELL, 100, 3))
        book.submit(order(2, Side.SELL, 101, 2))

        val result = book.cancel(1)

        assertEquals(CancelResult.Cancelled(1, qty(3)), result)
        assertEquals(listOf(2L), book.askIds())
        assertEquals(price(101), book.bestAsk())
    }

    @Test
    fun `최우선 매수 주문을 취소하면 사라지고 다음 호가가 최우선이 된다`() {
        val book = OrderBook()
        book.submit(order(1, Side.BUY, 99, 4))
        book.submit(order(2, Side.BUY, 98, 1))

        val result = book.cancel(1)

        assertEquals(CancelResult.Cancelled(1, qty(4)), result)
        assertEquals(listOf(2L), book.bidIds())
        assertEquals(price(98), book.bestBid())
    }

    // 2. 취소된 주문은 이후에 체결되지 않는다
    @Test
    fun `취소된 주문은 이후 주문과 체결되지 않는다`() {
        val book = OrderBook()
        book.submit(order(1, Side.SELL, 100, 1))
        book.submit(order(2, Side.SELL, 101, 1))
        book.cancel(1)

        val trades = book.submit(order(10, Side.BUY, 105, 1))

        assertEquals(listOf(2L), trades.map { it.makerOrderId }) // 1번 대신 101원의 2번이 체결된다
        assertEquals(price(101), trades.single().price)
    }

    // 3. 같은 가격 줄의 중간 주문을 취소해도 나머지 순서는 유지된다
    @Test
    fun `같은 가격의 중간 주문을 취소해도 나머지 순서는 그대로다`() {
        val book = OrderBook()
        book.submit(order(1, Side.SELL, 100, 1))
        book.submit(order(2, Side.SELL, 100, 1))
        book.submit(order(3, Side.SELL, 100, 1))

        book.cancel(2)

        assertEquals(listOf(1L, 3L), book.askIds())
        val trades = book.submit(order(10, Side.BUY, 100, 2))
        assertEquals(listOf(1L, 3L), trades.map { it.makerOrderId })
    }

    // 4. 가격 레벨의 마지막 주문을 취소하면 레벨이 사라진다
    @Test
    fun `레벨의 마지막 주문을 취소하면 그 가격 레벨이 사라진다`() {
        val book = OrderBook()
        book.submit(order(1, Side.BUY, 99, 1))
        book.submit(order(2, Side.BUY, 98, 1))

        book.cancel(1)
        assertEquals(price(98), book.bestBid()) // 99원 레벨이 사라졌다

        book.cancel(2)
        assertNull(book.bestBid()) // 북이 비었다
    }

    @Test
    fun `같은 가격의 주문이 여러 개면 하나를 취소해도 레벨은 남는다`() {
        val book = OrderBook()
        book.submit(order(1, Side.BUY, 99, 1))
        book.submit(order(2, Side.BUY, 99, 1))

        book.cancel(1)

        assertEquals(price(99), book.bestBid())
        assertEquals(listOf(2L), book.bidIds())
    }

    // 5. 부분체결된 주문을 취소하면 남은 잔량만 취소되고, 이미 발생한 체결은 그대로다
    @Test
    fun `부분체결된 주문을 취소하면 남은 잔량만 취소된다`() {
        val book = OrderBook()
        book.submit(order(1, Side.SELL, 100, 5))
        val trades = book.submit(order(10, Side.BUY, 100, 2)) // 1번이 2개 체결되고 3개가 남는다

        val result = book.cancel(1)

        assertEquals(CancelResult.Cancelled(1, qty(3)), result)
        assertEquals(qty(2), trades.single().quantity) // 이미 일어난 체결은 그대로다
        assertEquals(emptyList(), book.snapshot().asks)
    }

    // 6~8. 실패 취소는 결과로 표현하고 상태를 바꾸지 않는다
    @Test
    fun `이미 완전체결된 주문을 취소하면 실패 결과이고 상태가 바뀌지 않는다`() {
        val book = OrderBook()
        book.submit(order(1, Side.SELL, 100, 2))
        book.submit(order(2, Side.SELL, 101, 1))
        book.submit(order(10, Side.BUY, 100, 2)) // 1번이 모두 체결된다
        val before = book.snapshot()

        assertEquals(CancelResult.NotFound, book.cancel(1))
        assertEquals(before, book.snapshot())
    }

    @Test
    fun `존재하지 않는 id를 취소하면 실패 결과이고 상태가 바뀌지 않는다`() {
        val book = OrderBook()
        book.submit(order(1, Side.SELL, 100, 2))
        val before = book.snapshot()

        assertEquals(CancelResult.NotFound, book.cancel(999))
        assertEquals(before, book.snapshot())
    }

    @Test
    fun `같은 주문을 두 번 취소하면 두 번째는 실패 결과다`() {
        val book = OrderBook()
        book.submit(order(1, Side.SELL, 100, 2))
        book.submit(order(2, Side.SELL, 101, 1))

        assertEquals(CancelResult.Cancelled(1, qty(2)), book.cancel(1))
        val afterFirst = book.snapshot()

        assertEquals(CancelResult.NotFound, book.cancel(1))
        assertEquals(afterFirst, book.snapshot())
    }

    // 9. 북에 이미 있는 id로 접수하면 거부되고 상태가 바뀌지 않는다
    @Test
    fun `북에 이미 있는 id로 접수하면 거부되고 상태가 바뀌지 않는다`() {
        val book = OrderBook()
        book.submit(order(1, Side.SELL, 100, 2))
        val before = book.snapshot()

        // 가격이 교차하는 주문이어도, 거부는 체결이 일어나기 전에 일어나야 한다.
        assertFailsWith<IllegalArgumentException> { book.submit(order(1, Side.BUY, 105, 1)) }

        assertEquals(before, book.snapshot())
    }

    @Test
    fun `취소나 체결로 북에서 사라진 id는 다시 쓸 수 있다`() {
        // 정책: 엔진은 북 안에서의 id 충돌만 막는다. 전체 기간의 id 유일성은 시퀀서·게이트웨이가 보장한다고 가정한다.
        val book = OrderBook()
        book.submit(order(1, Side.SELL, 100, 2))
        book.cancel(1)

        book.submit(order(1, Side.SELL, 101, 1))

        assertEquals(listOf(1L), book.snapshot().asks.map { it.id })
        assertEquals(price(101), book.bestAsk())
    }
}
