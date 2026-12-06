package io.github.aswoo.exchange.sequencer

import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue

/**
 * 여러 스레드의 요청을 큐 하나로 줄 세우고, 스레드 하나가 순서대로 처리한다.
 * 순번은 엔진 스레드가 큐에서 꺼낼 때 붙인다. 제출 스레드에서 붙이면 번호와 큐 순서가 뒤집힐 수 있다.
 * 오더북은 엔진 스레드만 만지므로 오더북에는 락이 없다.
 */
class Engine : AutoCloseable {
    private class Envelope(val request: Request?, val reply: CompletableFuture<Sequenced<Outcome>>)

    private val queue = LinkedBlockingQueue<Envelope>()
    private val processor = Processor()
    private val log = ArrayList<Sequenced<Request>>() // 엔진 스레드만 쓴다. 종료 후 join으로 가시성이 보장된다.

    // 닫힘 확인과 큐 삽입을 한 덩어리로 묶는다. 안 그러면 종료 표시 뒤에 요청이 들어가 영영 처리되지 않는다.
    private val gate = Any()
    private var closed = false

    /** 엔진이 예상 못 한 오류로 멈췄다면 그 원인. 정상이면 null이다. */
    @Volatile
    var failure: Throwable? = null
        private set

    private val thread = Thread(::loop, "engine").apply { start() }

    /** 요청을 줄 세운다. 결과는 순번과 함께 Future로 온다. 닫힌 뒤에는 거부한다. */
    fun submit(request: Request): CompletableFuture<Sequenced<Outcome>> {
        val reply = CompletableFuture<Sequenced<Outcome>>()
        synchronized(gate) {
            check(!closed) { "엔진이 닫혔다" }
            queue.put(Envelope(request, reply))
        }
        return reply
    }

    /** 접수된 요청을 모두 처리한 뒤 루프를 끝낸다. */
    override fun close() {
        synchronized(gate) {
            if (!closed) {
                closed = true
                queue.put(Envelope(null, CompletableFuture())) // 종료 표시. 앞의 요청은 이미 줄에 있어 먼저 처리된다.
            }
        }
        thread.join()
    }

    /** 처리된 요청 로그. 닫은 뒤에 읽는다. 재생([replay])의 입력이다. */
    fun requestLog(): List<Sequenced<Request>> {
        check(!thread.isAlive) { "엔진이 닫힌 뒤에 읽어야 한다" }
        return log.toList()
    }

    private fun loop() {
        var sequence = 0L
        while (true) {
            val envelope = queue.take()
            val request = envelope.request ?: return
            sequence++
            log += Sequenced(sequence, request)
            try {
                envelope.reply.complete(Sequenced(sequence, processor.apply(sequence, request)))
            } catch (t: Throwable) {
                // 예상 못 한 오류는 상태를 믿을 수 없다. 이 요청을 실패 처리하고 루프를 멈춘다.
                failure = t
                envelope.reply.completeExceptionally(t)
                synchronized(gate) { closed = true }
                generateSequence { queue.poll() }.forEach { it.reply.completeExceptionally(t) }
                return
            }
        }
    }
}
