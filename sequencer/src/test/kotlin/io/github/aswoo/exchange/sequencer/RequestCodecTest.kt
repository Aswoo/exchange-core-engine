package io.github.aswoo.exchange.sequencer

import io.github.aswoo.exchange.common.Price
import io.github.aswoo.exchange.common.Quantity
import io.github.aswoo.exchange.matching.Side
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** 명세 #6 2번: 모든 요청 종류가 바이트로 갔다 돌아오면 같다. 깨진 바이트는 해석을 거부한다. */
class RequestCodecTest {
    private val requests = listOf(
        Request.Submit(1, Side.BUY, Price(1, 0), Quantity(1, 0)),
        Request.Submit(Long.MAX_VALUE, Side.SELL, Price(Long.MAX_VALUE, 18), Quantity(0, 18)),
        Request.Submit(Long.MIN_VALUE, Side.BUY, Price(50_000_000, 0), Quantity(Long.MAX_VALUE, 8)),
        Request.Cancel(0),
        Request.Cancel(Long.MIN_VALUE),
        Request.Snapshot,
    )

    @Test
    fun `모든 요청이 바이트로 갔다 돌아오면 같다`() {
        requests.forEach { assertEquals(it, RequestCodec.decode(RequestCodec.encode(it)), "$it") }
    }

    @Test
    fun `요청 종류마다 크기가 고정이다`() {
        assertEquals(34, RequestCodec.encode(requests[0]).size)
        assertEquals(9, RequestCodec.encode(requests[3]).size)
        assertEquals(1, RequestCodec.encode(Request.Snapshot).size)
    }

    @Test
    fun `깨진 바이트는 해석을 거부한다`() {
        val submit = RequestCodec.encode(requests[0])
        val badSide = submit.copyOf().also { it[9] = 7 }
        val zeroPrice = submit.copyOf().also { for (i in 10..17) it[i] = 0 } // 가격 > 0 규칙이 그대로 적용된다

        listOf(
            ByteArray(0),
            byteArrayOf(99),
            submit.copyOf(33),
            submit + byteArrayOf(0),
            RequestCodec.encode(Request.Cancel(1)) + byteArrayOf(0),
            byteArrayOf(3, 0),
            badSide,
            zeroPrice,
        ).forEach { bytes -> assertFailsWith<IllegalArgumentException>(bytes.toList().toString()) { RequestCodec.decode(bytes) } }
    }
}
