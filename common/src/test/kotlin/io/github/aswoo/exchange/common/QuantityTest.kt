package io.github.aswoo.exchange.common

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class QuantityTest {
    @Test
    fun `음수 수량과 범위 밖 scale은 만들 수 없다`() {
        assertFailsWith<IllegalArgumentException> { Quantity(-1, 8) }
        assertFailsWith<IllegalArgumentException> { Quantity(1, -1) }
        assertFailsWith<IllegalArgumentException> { Quantity(1, Quantity.MAX_SCALE + 1) }
    }

    @Test
    fun `같은 scale끼리 더하고 뺀다`() {
        assertEquals(Quantity(150_000_000, 8), Quantity(100_000_000, 8) + Quantity(50_000_000, 8))
        assertEquals(Quantity(50_000_000, 8), Quantity(100_000_000, 8) - Quantity(50_000_000, 8))
    }

    @Test
    fun `scale이 다르면 더하기 빼기 비교 모두 예외다`() {
        val a = Quantity(1, 8)
        val b = Quantity(1, 6)
        assertFailsWith<IllegalArgumentException> { a + b }
        assertFailsWith<IllegalArgumentException> { a - b }
        assertFailsWith<IllegalArgumentException> { a.compareTo(b) }
    }

    @Test
    fun `빼서 음수가 되면 예외다`() {
        assertFailsWith<IllegalArgumentException> { Quantity(1, 8) - Quantity(2, 8) }
    }

    @Test
    fun `더하기가 Long 범위를 넘으면 예외이고 원래 값은 그대로다`() {
        val max = Quantity(Long.MAX_VALUE, 0)
        assertFailsWith<ArithmeticException> { max + Quantity(1, 0) }
        assertEquals(Long.MAX_VALUE, max.units)
    }

    // 합격 기준 5: 수량 단위에 맞지 않는 주문은 거부된다
    @Test
    fun `수량 단위의 정수배인지 판정한다`() {
        val lot = Quantity(1_000, 8)
        assertTrue(Quantity(5_000, 8).isMultipleOf(lot))
        assertTrue(Quantity(0, 8).isMultipleOf(lot))
        assertFalse(Quantity(5_001, 8).isMultipleOf(lot))
    }

    @Test
    fun `lot이 0이거나 scale이 다르면 예외다`() {
        assertFailsWith<IllegalArgumentException> { Quantity(10, 8).isMultipleOf(Quantity(0, 8)) }
        assertFailsWith<IllegalArgumentException> { Quantity(10, 8).isMultipleOf(Quantity(1, 6)) }
    }

    @Test
    fun `최소 수량 비교`() {
        val minQty = Quantity(10_000, 8)
        assertTrue(Quantity(9_999, 8) < minQty)
        assertTrue(Quantity(10_000, 8) >= minQty)
    }
}
