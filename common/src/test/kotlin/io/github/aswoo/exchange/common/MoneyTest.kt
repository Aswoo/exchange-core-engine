package io.github.aswoo.exchange.common

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MoneyTest {
    @Test
    fun `음수 금액은 만들 수 없다`() {
        assertFailsWith<IllegalArgumentException> { Money(-1) }
    }

    @Test
    fun `더하기와 빼기`() {
        assertEquals(Money(1_300), Money(1_000) + Money(300))
        assertEquals(Money(700), Money(1_000) - Money(300))
    }

    @Test
    fun `빼서 음수가 되면 예외다`() {
        assertFailsWith<IllegalArgumentException> { Money(100) - Money(101) }
    }

    @Test
    fun `더하기가 Long 범위를 넘으면 예외이고 원래 값은 그대로다`() {
        val max = Money(Long.MAX_VALUE)
        assertFailsWith<ArithmeticException> { max + Money(1) }
        assertEquals(Long.MAX_VALUE, max.units)
    }

    @Test
    fun `금액 비교로 최소 주문 금액을 검사할 수 있다`() {
        val minNotional = Money(1_000)
        assertTrue(Money(999) < minNotional)
        assertTrue(Money(1_000) >= minNotional)
        assertTrue(Money(1_001) >= minNotional)
    }

    // 합격 기준 2: notional > 0, feeBps > 0 이면 수수료는 항상 1 이상
    @Test
    fun `수수료는 올림이라 작은 금액에서도 1 이상이다`() {
        for (units in listOf(1L, 9L, 10L, 19L, 1_000L)) {
            assertTrue(Money(units).fee(1).units >= 1, "units=$units")
        }
    }

    @Test
    fun `수수료 올림 경계`() {
        // 0.05% = 5bps. 10_000원 → 정확히 5원
        assertEquals(Money(5), Money(10_000).fee(5))
        // 10_001원 → 5.0005 → 6원
        assertEquals(Money(6), Money(10_001).fee(5))
        // 1원 → 0.0005 → 1원
        assertEquals(Money(1), Money(1).fee(5))
    }

    @Test
    fun `금액 0이나 요율 0이면 수수료는 0이다`() {
        assertEquals(Money.ZERO, Money(0).fee(5))
        assertEquals(Money.ZERO, Money(10_000).fee(0))
    }

    @Test
    fun `요율 100퍼센트는 금액 그대로다`() {
        assertEquals(Money(12_345), Money(12_345).fee(10_000))
    }

    @Test
    fun `요율 범위를 벗어나면 거부한다`() {
        assertFailsWith<IllegalArgumentException> { Money(100).fee(-1) }
        assertFailsWith<IllegalArgumentException> { Money(100).fee(10_001) }
    }

    // 합격 기준 4: 범위를 넘는 입력은 예외로 거부되고 상태가 바뀌지 않는다
    @Test
    fun `금액 곱하기 요율이 Long 범위를 넘으면 예외다`() {
        val huge = Money(Long.MAX_VALUE / 2)
        assertFailsWith<ArithmeticException> { huge.fee(10_000) }
        assertEquals(Long.MAX_VALUE / 2, huge.units)
    }
}
