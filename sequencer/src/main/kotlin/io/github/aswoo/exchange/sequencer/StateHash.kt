package io.github.aswoo.exchange.sequencer

import io.github.aswoo.exchange.matching.BookSnapshot
import io.github.aswoo.exchange.matching.RestingOrderView
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.HexFormat

/**
 * 엔진 상태를 64자리 16진 문자열 하나로 줄인다. 두 엔진이 같은 상태인지 값 하나로 비교하는 데 쓴다.
 *
 * 입력 바이트(big-endian, 고정 크기):
 * `형식 버전(1) + 마지막 순번(8) + 매수 개수(4) + 매수 주문들 + 매도 개수(4) + 매도 주문들`
 * 주문 하나는 32바이트: `id(8) + 가격 units(8) + 가격 scale(4) + 잔량 units(8) + 잔량 scale(4)`.
 *
 * - 목록은 우선순위 순서 그대로다. 같은 가격 레벨 안의 순서도 상태이므로 해시에 반영된다.
 * - 개수를 앞에 두어 매수와 매도의 경계가 모호하지 않게 한다.
 * - scale은 정규화하지 않고 표현 그대로 넣는다(마켓마다 scale은 고정이다).
 * - `hashCode()`, `toString()`, 컬렉션 순회 순서에 기대지 않는다. 실행마다 달라질 수 있기 때문이다.
 * - 형식을 바꾸면 이전 해시와 비교할 수 없다. 그때는 [FORMAT_VERSION]을 올린다.
 */
private const val FORMAT_VERSION: Byte = 1
private const val ORDER_BYTES = 32

fun stateHash(lastSequence: Long, snapshot: BookSnapshot): String {
    val size = 1 + 8 + 4 + ORDER_BYTES * snapshot.bids.size + 4 + ORDER_BYTES * snapshot.asks.size
    val buffer = ByteBuffer.allocate(size)
    buffer.put(FORMAT_VERSION).putLong(lastSequence)
    putSide(buffer, snapshot.bids)
    putSide(buffer, snapshot.asks)
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(buffer.array()))
}

private fun putSide(buffer: ByteBuffer, orders: List<RestingOrderView>) {
    buffer.putInt(orders.size)
    for (order in orders) {
        buffer.putLong(order.id)
            .putLong(order.price.units).putInt(order.price.scale)
            .putLong(order.remaining.units).putInt(order.remaining.scale)
    }
}

/** 순번 붙은 요청 목록을 재생한 최종 상태의 해시. 엔진 없이 로그만으로 계산한다. */
fun hashOfLog(log: List<Sequenced<Request>>): String {
    val (_, snapshot) = replay(log)
    return stateHash(log.size.toLong(), snapshot)
}
