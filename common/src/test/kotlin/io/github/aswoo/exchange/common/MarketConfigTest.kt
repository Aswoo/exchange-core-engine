package io.github.aswoo.exchange.common

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MarketConfigTest {
    // 설명용 가정값: 가격 1,000원 단위, 수량 0.00001 BTC 단위, 최소 주문 1,000원
    private fun btcKrw(
        maxPrice: Price = Price(1_000_000_000, 0),
        maxQty: Quantity = Quantity(1_000_000_000, 8),
        feeBps: Int = 5,
    ) = MarketConfig(
        symbol = "BTC-KRW", priceScale = 0, qtyScale = 8,
        tickSize = Price(1_000, 0), lotSize = Quantity(1_000, 8),
        minQty = Quantity(1_000, 8), maxQty = maxQty, maxPrice = maxPrice,
        minNotional = Money(1_000), feeBps = feeBps,
    )

    private fun rejected(config: MarketConfig, price: Price, quantity: Quantity): RejectReason =
        assertFailsWith<OrderRejectedException> { config.validateOrder(price, quantity) }.reason

    // 합격 기준 3: 설정 로드 시 오버플로 검증
    @Test
    fun `최대 가격 곱하기 최대 수량이 Long을 넘는 설정은 거부된다`() {
        assertFailsWith<IllegalArgumentException> { btcKrw(maxQty = Quantity(1_000_000_000_000, 8)) }
    }

    @Test
    fun `최대 금액 곱하기 수수료율이 Long을 넘는 설정은 거부된다`() {
        // notional은 Long 안인데 notional × feeBps가 넘는 경우: 가격×수량 곱이 9.2e18에 가깝게
        val config = {
            MarketConfig(
                "X", 0, 0, Price(1, 0), Quantity(1, 0), Quantity(1, 0), Quantity(3_000_000_000, 0),
                Price(3_000_000_000, 0), Money(1), 10_000,
            )
        }
        assertFailsWith<IllegalArgumentException> { config() }
    }

    @Test
    fun `설정끼리 scale이 맞지 않으면 거부된다`() {
        assertFailsWith<IllegalArgumentException> {
            MarketConfig("X", 0, 8, Price(1, 2), Quantity(1, 8), Quantity(1, 8), Quantity(10, 8), Price(10, 0), Money(1), 5)
        }
    }

    @Test
    fun `minQty와 maxQty는 lotSize의 배수여야 한다`() {
        assertFailsWith<IllegalArgumentException> {
            MarketConfig("X", 0, 8, Price(1_000, 0), Quantity(1_000, 8), Quantity(1_500, 8), Quantity(10_000, 8), Price(1_000_000, 0), Money(1), 5)
        }
    }

    @Test
    fun `정상 주문은 notional을 돌려준다`() {
        // 5,000만 원 × 0.01 BTC = 50만 원
        assertEquals(Money(500_000), btcKrw().validateOrder(Price(50_000_000, 0), Quantity(1_000_000, 8)))
    }

    // 합격 기준 5
    @Test
    fun `호가단위와 수량단위가 맞지 않으면 거부된다`() {
        val config = btcKrw()
        assertEquals(RejectReason.PRICE_NOT_ON_TICK, rejected(config, Price(50_000_500, 0), Quantity(1_000_000, 8)))
        assertEquals(RejectReason.QTY_NOT_ON_LOT, rejected(config, Price(50_000_000, 0), Quantity(1_000_500, 8)))
    }

    @Test
    fun `최소 수량 미만과 최대값 초과는 거부된다`() {
        val config = btcKrw()
        assertEquals(RejectReason.QTY_BELOW_MIN, rejected(config, Price(50_000_000, 0), Quantity(0, 8)))
        assertEquals(RejectReason.QTY_ABOVE_MAX, rejected(config, Price(50_000_000, 0), Quantity(1_000_001_000, 8)))
        assertEquals(RejectReason.PRICE_ABOVE_MAX, rejected(config, Price(1_000_001_000, 0), Quantity(1_000, 8)))
    }

    // 합격 기준 6: 경계 999 / 1,000 / 1,001
    @Test
    fun `최소 주문 금액 미만이면 거부되고 경계는 통과한다`() {
        // BTC-KRW는 lot이 작아 경계를 만들기 어렵다. scale 0 마켓으로 999 / 1,000 / 1,001 경계를 직접 본다.
        val strict = MarketConfig(
            "X", 0, 0, Price(1, 0), Quantity(1, 0), Quantity(1, 0), Quantity(1_000_000, 0),
            Price(1_000_000, 0), Money(1_000), 5,
        )
        assertEquals(RejectReason.NOTIONAL_BELOW_MIN, rejected(strict, Price(999, 0), Quantity(1, 0)))
        assertEquals(Money(1_000), strict.validateOrder(Price(1_000, 0), Quantity(1, 0)))
        assertEquals(Money(1_001), strict.validateOrder(Price(1_001, 0), Quantity(1, 0)))
        assertEquals(RejectReason.NOTIONAL_BELOW_MIN, rejected(btcKrw(), Price(1_000, 0), Quantity(1_000, 8)))
        assertEquals(Money(1_000), btcKrw().validateOrder(Price(1_000_000, 0), Quantity(100_000, 8)))
    }

    @Test
    fun `scale이 설정과 다른 입력은 거부된다`() {
        assertEquals(RejectReason.SCALE_MISMATCH, rejected(btcKrw(), Price(50_000_000, 2), Quantity(1_000, 8)))
        assertEquals(RejectReason.SCALE_MISMATCH, rejected(btcKrw(), Price(50_000_000, 0), Quantity(1_000, 6)))
    }

    // 합격 기준 4: 거부 후에도 설정은 그대로다
    @Test
    fun `거부되어도 설정은 변하지 않고 다음 정상 주문이 통과한다`() {
        val config = btcKrw()
        rejected(config, Price(50_000_500, 0), Quantity(1_000_000, 8))
        assertEquals(Money(500_000), config.validateOrder(Price(50_000_000, 0), Quantity(1_000_000, 8)))
    }
}
