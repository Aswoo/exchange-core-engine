package io.github.aswoo.exchange.sequencer

import io.github.aswoo.exchange.common.Price
import io.github.aswoo.exchange.common.Quantity
import io.github.aswoo.exchange.matching.BookSnapshot
import io.github.aswoo.exchange.matching.CancelResult
import io.github.aswoo.exchange.matching.Order
import io.github.aswoo.exchange.matching.OrderBook
import io.github.aswoo.exchange.matching.Side
import io.github.aswoo.exchange.matching.TradeEvent

/** 엔진에 들어오는 요청. 순번은 요청에 없다. 시퀀서가 붙인다. */
sealed interface Request {
    data class Submit(val id: Long, val side: Side, val price: Price, val quantity: Quantity) : Request
    data class Cancel(val orderId: Long) : Request
    data object Snapshot : Request
}

/** 요청 처리 결과. */
sealed interface Outcome {
    data class Trades(val events: List<TradeEvent>) : Outcome
    data class Canceled(val result: CancelResult) : Outcome
    data class Book(val snapshot: BookSnapshot) : Outcome

    /** 도메인 규칙 위반. 상태는 바뀌지 않았고 순번은 소비됐다. */
    data class Rejected(val reason: String) : Outcome
}

/** 순번이 붙은 값. 순번이 곧 논리 시각이다. */
data class Sequenced<out T>(val sequence: Long, val value: T)

/**
 * 요청 하나를 오더북에 적용한다. 엔진 루프와 재생이 이 클래스를 똑같이 쓰므로 두 경로가 갈라지지 않는다.
 * 스레드 안전하지 않다. 한 스레드만 호출해야 한다.
 */
class Processor {
    private val book = OrderBook()
    private var lastSequence = 0L

    /** 순번은 1씩 이어져야 한다. 어긋나면 순서가 뒤집힌 것이라 거부가 아니라 오류다(엔진이 멈춘다). */
    fun apply(sequence: Long, request: Request): Outcome {
        check(sequence == lastSequence + 1) { "순번이 이어지지 않는다: 직전 $lastSequence, 이번 $sequence" }
        lastSequence = sequence
        return applyToBook(sequence, request)
    }

    private fun applyToBook(sequence: Long, request: Request): Outcome = try {
        when (request) {
            is Request.Submit ->
                Outcome.Trades(book.submit(Order(request.id, request.side, request.price, request.quantity, sequence)))
            is Request.Cancel -> Outcome.Canceled(book.cancel(request.orderId))
            Request.Snapshot -> Outcome.Book(book.snapshot())
        }
    } catch (e: IllegalArgumentException) {
        // 도메인 규칙 위반(중복 id, 0 수량 등)은 값으로 돌려준다. 재생해도 똑같이 거부된다.
        Outcome.Rejected(e.message ?: "거부됨")
    }

    fun snapshot(): BookSnapshot = book.snapshot()
}

/** 순번 붙은 요청 목록을 새 오더북에 순서대로 먹여 결과와 최종 상태를 얻는다. 순번은 1부터 빈틈이 없어야 한다. */
fun replay(log: List<Sequenced<Request>>): Pair<List<Sequenced<Outcome>>, BookSnapshot> {
    val processor = Processor()
    val outcomes = log.mapIndexed { index, entry ->
        require(entry.sequence == index + 1L) { "순번이 1부터 이어지지 않는다: 위치 $index, 순번 ${entry.sequence}" }
        Sequenced(entry.sequence, processor.apply(entry.sequence, entry.value))
    }
    return outcomes to processor.snapshot()
}
