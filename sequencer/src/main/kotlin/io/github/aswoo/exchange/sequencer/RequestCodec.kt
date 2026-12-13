package io.github.aswoo.exchange.sequencer

import io.github.aswoo.exchange.common.Price
import io.github.aswoo.exchange.common.Quantity
import io.github.aswoo.exchange.matching.Side
import java.nio.ByteBuffer

/**
 * 요청 <-> 바이트. 모든 필드는 고정 크기이고 big-endian이다. 가변 길이 문자열은 없다.
 *
 * - Submit:   종류(1)=1, id(8), 방향(1: 0 매수, 1 매도), 가격 units(8), 가격 scale(4), 수량 units(8), 수량 scale(4)
 * - Cancel:   종류(1)=2, 주문 id(8)
 * - Snapshot: 종류(1)=3
 */
object RequestCodec {
    private const val SUBMIT: Byte = 1
    private const val CANCEL: Byte = 2
    private const val SNAPSHOT: Byte = 3

    fun encode(request: Request): ByteArray = when (request) {
        is Request.Submit -> ByteBuffer.allocate(34)
            .put(SUBMIT).putLong(request.id).put(if (request.side == Side.BUY) 0 else 1)
            .putLong(request.price.units).putInt(request.price.scale)
            .putLong(request.quantity.units).putInt(request.quantity.scale).array()
        is Request.Cancel -> ByteBuffer.allocate(9).put(CANCEL).putLong(request.orderId).array()
        Request.Snapshot -> byteArrayOf(SNAPSHOT)
    }

    /** 해석할 수 없으면 [IllegalArgumentException]을 던진다. 값 타입의 규칙(가격 > 0 등)도 그대로 적용된다. */
    fun decode(bytes: ByteArray): Request {
        require(bytes.isNotEmpty()) { "빈 페이로드다" }
        val buffer = ByteBuffer.wrap(bytes)
        val request = when (val type = buffer.get()) {
            SUBMIT -> {
                require(bytes.size == 34) { "Submit 길이가 다르다: ${bytes.size}" }
                val id = buffer.getLong()
                val side = when (val s = buffer.get().toInt()) {
                    0 -> Side.BUY
                    1 -> Side.SELL
                    else -> throw IllegalArgumentException("알 수 없는 방향: $s")
                }
                val price = Price(buffer.getLong(), buffer.getInt())
                Request.Submit(id, side, price, Quantity(buffer.getLong(), buffer.getInt()))
            }
            CANCEL -> {
                require(bytes.size == 9) { "Cancel 길이가 다르다: ${bytes.size}" }
                Request.Cancel(buffer.getLong())
            }
            SNAPSHOT -> {
                require(bytes.size == 1) { "Snapshot 길이가 다르다: ${bytes.size}" }
                Request.Snapshot
            }
            else -> throw IllegalArgumentException("알 수 없는 요청 종류: $type")
        }
        return request
    }
}
