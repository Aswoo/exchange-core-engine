package io.github.aswoo.exchange.journal

/** 로그 한 줄. [payload]는 요청을 바이트로 바꾼 것이고, 이 모듈은 내용을 해석하지 않는다. */
class JournalRecord(val sequence: Long, val payload: ByteArray) {
    override fun equals(other: Any?) =
        other is JournalRecord && sequence == other.sequence && payload.contentEquals(other.payload)

    override fun hashCode() = 31 * sequence.hashCode() + payload.contentHashCode()
    override fun toString() = "JournalRecord(sequence=$sequence, payload=${payload.size}B)"
}

/** 요청을 디스크에 먼저 남기는 로그. [append]한 것은 [sync] 뒤에야 내구성이 보장된다. */
interface Journal : AutoCloseable {
    /** 순번은 직전 순번 + 1이어야 한다. */
    fun append(sequence: Long, payload: ByteArray)

    /** 지금까지 [append]한 것을 디스크에 내린다. */
    fun sync()
}

/** 복구할 수 없는 손상. [offset]은 손상된 레코드의 시작 위치이고, 알 수 없으면 -1이다. */
class CorruptedJournalException(message: String, val offset: Long) : RuntimeException("$message (offset=$offset)")
