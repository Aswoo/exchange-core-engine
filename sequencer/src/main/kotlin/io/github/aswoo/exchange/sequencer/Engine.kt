package io.github.aswoo.exchange.sequencer

import io.github.aswoo.exchange.journal.CorruptedJournalException
import io.github.aswoo.exchange.journal.FileJournal
import io.github.aswoo.exchange.journal.Journal
import io.github.aswoo.exchange.matching.BookSnapshot
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue

/**
 * 여러 스레드의 요청을 큐 하나로 줄 세우고, 스레드 하나가 순서대로 처리한다.
 * 순번은 엔진 스레드가 큐에서 꺼낼 때 붙인다. 제출 스레드에서 붙이면 번호와 큐 순서가 뒤집힐 수 있다.
 * 오더북은 엔진 스레드만 만지므로 오더북에는 락이 없다.
 *
 * [journal]이 있으면 write-ahead 순서를 따른다: 순번 부여 -> append -> sync -> 오더북 적용 -> 응답.
 * 기록이 실패하면 오더북에 적용하지 않고 엔진을 멈춘다. 로그에서 되살리려면 [recover]를 쓴다.
 */
class Engine private constructor(
    private val journal: Journal?,
    private val processor: Processor,
    initialLog: List<Sequenced<Request>>,
) : AutoCloseable {
    /** 메모리만 쓰는 엔진. */
    constructor() : this(null, Processor(), emptyList())

    /**
     * 빈 로그에 기록하는 엔진. 이미 기록이 있는 로그를 넘기면 첫 요청의 append가 순번 불일치로 실패해 엔진이 멈춘다.
     * 기존 로그에서 시작하려면 [recover]를 쓴다.
     */
    constructor(journal: Journal) : this(journal, Processor(), emptyList())

    private class Envelope(val request: Request?, val reply: CompletableFuture<Sequenced<Outcome>>)

    private val queue = LinkedBlockingQueue<Envelope>()
    private val log = ArrayList(initialLog) // 엔진 스레드만 쓴다. 종료 후 join으로 가시성이 보장된다.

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

    /** 접수된 요청을 모두 처리한 뒤 루프를 끝내고 로그를 닫는다. */
    override fun close() {
        synchronized(gate) {
            if (!closed) {
                closed = true
                queue.put(Envelope(null, CompletableFuture())) // 종료 표시. 앞의 요청은 이미 줄에 있어 먼저 처리된다.
            }
        }
        thread.join()
        journal?.close()
    }

    /** 처리된 요청 로그(복구된 것 포함). 닫은 뒤에 읽는다. 재생([replay])의 입력이다. */
    fun requestLog(): List<Sequenced<Request>> {
        check(!thread.isAlive) { "엔진이 닫힌 뒤에 읽어야 한다" }
        return log.toList()
    }

    /** 닫힌 뒤의 최종 호가창. 멈춘 엔진은 마지막으로 적용에 성공한 상태를 보여 준다. */
    fun finalSnapshot(): BookSnapshot {
        check(!thread.isAlive) { "엔진이 닫힌 뒤에 읽어야 한다" }
        return processor.snapshot()
    }

    /** 닫힌 뒤의 최종 상태 해시(복구된 요청 포함). 호가창과 마지막으로 처리한 순번을 함께 본다. */
    fun finalStateHash(): String {
        check(!thread.isAlive) { "엔진이 닫힌 뒤에 읽어야 한다" }
        return stateHash(log.size.toLong(), processor.snapshot())
    }

    private fun loop() {
        var sequence = log.size.toLong()
        while (true) {
            val envelope = queue.take()
            val request = envelope.request ?: return
            sequence++
            try {
                // write-ahead: 디스크에 내린 뒤에야 오더북에 적용한다. 기록 없는 상태 변화는 없다.
                journal?.let {
                    it.append(sequence, RequestCodec.encode(request))
                    it.sync()
                }
                log += Sequenced(sequence, request)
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

    companion object {
        /**
         * 로그 파일에서 엔진을 되살린다. 로그를 처음부터 재생해 호가창을 복원하고, 마지막 순번 + 1부터 이어서 기록한다.
         * 꼬리가 끊긴 로그는 잘라내고 복구하며, 중간이 훼손된 로그는 [CorruptedJournalException]으로 거부한다.
         */
        fun recover(path: Path): Engine {
            val journal = FileJournal.open(path)
            try {
                val log = journal.recovered.map { record ->
                    val request = try {
                        RequestCodec.decode(record.payload)
                    } catch (e: IllegalArgumentException) {
                        throw CorruptedJournalException("요청을 해석할 수 없다: 순번 ${record.sequence} (${e.message})", -1)
                    }
                    Sequenced(record.sequence, request)
                }
                val processor = Processor()
                log.forEach { processor.apply(it.sequence, it.value) }
                return Engine(journal, processor, log)
            } catch (t: Throwable) {
                journal.close()
                throw t
            }
        }
    }
}
