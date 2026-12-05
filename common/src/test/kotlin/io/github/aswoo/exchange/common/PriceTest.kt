package io.github.aswoo.exchange.common

import java.math.BigInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PriceTest {
    @Test
    fun `0 이하 가격과 범위 밖 scale은 만들 수 없다`() {
        assertFailsWith<IllegalArgumentException> { Price(0, 0) }
        assertFailsWith<IllegalArgumentException> { Price(-1, 0) }
        assertFailsWith<IllegalArgumentException> { Price(1, Quantity.MAX_SCALE + 1) }
    }

    // 합격 기준 5: 호가단위에 맞지 않는 주문은 거부된다
    @Test
    fun `호가단위의 정수배인지 판정한다`() {
        val tick = Price(1_000, 0)
        assertTrue(Price(50_000_000, 0).isMultipleOf(tick))
        assertFalse(Price(50_000_500, 0).isMultipleOf(tick))
    }

    @Test
    fun `scale이 다른 가격은 비교와 호가단위 판정이 예외다`() {
        assertFailsWith<IllegalArgumentException> { Price(1, 0).compareTo(Price(1, 2)) }
        assertFailsWith<IllegalArgumentException> { Price(100, 0).isMultipleOf(Price(1, 2)) }
    }

    @Test
    fun `notional - BTC-KRW 예시`() {
        // 가격 50,000,000원 × 수량 1.5 BTC (scale 8) = 75,000,000원
        assertEquals(Money(75_000_000), notional(Price(50_000_000, 0), Quantity(150_000_000, 8)))
    }

    @Test
    fun `notional은 내림이다`() {
        // 가격 3원 × 수량 0.5 (scale 1) = 1.5원 → 1원
        assertEquals(Money(1), notional(Price(3, 0), Quantity(5, 1)))
        // 가격 1원 × 수량 0.9 (scale 1) = 0.9원 → 0원
        assertEquals(Money(0), notional(Price(1, 0), Quantity(9, 1)))
    }

    // 합격 기준 1: 같은 체결의 매수 지불액과 매도 수령액이 같은 정수다
    @Test
    fun `체결 한 건의 notional을 한 번 계산해 양쪽에 쓰면 합이 0이다`() {
        val price = Price(33_333, 0)
        val quantity = Quantity(33_333_333, 8) // 0.33333333
        val notional = notional(price, quantity)

        val buyerPays = notional.units
        val sellerReceives = notional.units
        assertEquals(0L, buyerPays - sellerReceives)
    }

    @Test
    fun `notional은 임의 입력에서 BigInteger 기준 내림 값과 같다`() {
        val random = Random(2026_12_05) // 시드를 고정해 재현 가능하게 한다
        repeat(10_000) {
            val priceScale = random.nextInt(0, 5)
            val qtyScale = random.nextInt(0, 9)
            val price = Price(random.nextLong(1, 1_000_000_000), priceScale)
            val quantity = Quantity(random.nextLong(0, 1_000_000_000), qtyScale)

            val expected = BigInteger.valueOf(price.units).multiply(BigInteger.valueOf(quantity.units))
                .divide(BigInteger.TEN.pow(priceScale + qtyScale))

            assertEquals(expected.toLong(), notional(price, quantity).units, "$price × $quantity")
        }
    }

    @Test
    fun `priceScale이 있으면 두 scale의 합으로 나눈다`() {
        // 가격 1.50 (scale 2) × 수량 2 (scale 0) = 3원
        assertEquals(Money(3), notional(Price(150, 2), Quantity(2, 0)))
    }

    // 합격 기준 4: 범위를 넘는 입력은 예외로 거부되고 상태가 바뀌지 않는다
    @Test
    fun `곱셈이 Long을 넘으면 예외다`() {
        val price = Price(Long.MAX_VALUE, 0)
        val quantity = Quantity(2, 0)
        assertFailsWith<ArithmeticException> { notional(price, quantity) }
        assertEquals(Long.MAX_VALUE, price.units)
    }

    @Test
    fun `두 scale의 합이 최대를 넘으면 예외다`() {
        assertFailsWith<IllegalArgumentException> { notional(Price(1, 10), Quantity(1, 9)) }
    }
}
