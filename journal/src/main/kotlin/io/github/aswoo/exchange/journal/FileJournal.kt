package io.github.aswoo.exchange.journal

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.util.zip.CRC32

/**
 * 파일 하나짜리 로그. 레코드 형식(big-endian):
 * `길이(Int32, 페이로드 바이트 수) + 체크섬(Int32, 순번+페이로드의 CRC32) + 순번(Int64) + 페이로드`.
 *
 * [open]이 기존 파일을 처음부터 읽어 검증하고 [recovered]로 돌려준다. 이어서 쓸 수 있는 상태로 열린다.
 * 스레드 안전하지 않다. 엔진 스레드 하나만 쓴다.
 */
class FileJournal private constructor(
    private val channel: FileChannel,
    private val maxPayloadBytes: Int,
    /** 복구된 온전한 레코드. 순번은 1부터 이어진다. */
    val recovered: List<JournalRecord>,
    /** 꼬리에서 잘라낸 바이트 수. 0이면 깨끗하게 끝난 파일이다. */
    val truncatedBytes: Long,
) : Journal {
    private var lastSequence = recovered.size.toLong()

    override fun append(sequence: Long, payload: ByteArray) {
        require(sequence == lastSequence + 1) { "순번이 이어지지 않는다: 직전 $lastSequence, 이번 $sequence" }
        require(payload.size <= maxPayloadBytes) { "페이로드가 상한을 넘는다: ${payload.size} > $maxPayloadBytes" }
        val buffer = ByteBuffer.allocate(HEADER_BYTES + payload.size)
        buffer.putInt(payload.size).putInt(checksum(sequence, payload)).putLong(sequence).put(payload).flip()
        while (buffer.hasRemaining()) channel.write(buffer)
        lastSequence = sequence
    }

    // 내용만 내려도 읽을 수 있다(파일 길이는 내용을 읽는 데 필요해서 함께 내려간다고 본다).
    // [미확인] 실제 전원 차단에서의 내구성은 이 repo에서 검증하지 않았다.
    override fun sync() = channel.force(false)

    override fun close() = channel.close()

    companion object {
        const val HEADER_BYTES = 16
        const val DEFAULT_MAX_PAYLOAD_BYTES = 1 shl 20

        fun open(path: Path, maxPayloadBytes: Int = DEFAULT_MAX_PAYLOAD_BYTES): FileJournal {
            val channel = FileChannel.open(path, CREATE, READ, WRITE)
            try {
                val bytes = Files.readAllBytes(path)
                val (records, validEnd) = scan(bytes, maxPayloadBytes)
                val truncated = (bytes.size - validEnd).toLong()
                if (truncated > 0) channel.truncate(validEnd.toLong())
                channel.position(validEnd.toLong())
                return FileJournal(channel, maxPayloadBytes, records, truncated)
            } catch (e: Throwable) {
                channel.close()
                throw e
            }
        }

        /** 온전한 레코드 목록과, 그 끝 위치(이후는 잘라낼 꼬리)를 돌려준다. */
        private fun scan(bytes: ByteArray, maxPayloadBytes: Int): Pair<List<JournalRecord>, Int> {
            val buffer = ByteBuffer.wrap(bytes)
            val records = ArrayList<JournalRecord>()
            var pos = 0
            while (pos < bytes.size) {
                val remaining = bytes.size - pos
                // 꼬리 손상(쓰다 끊긴 마지막 레코드)이면 거기부터 잘라낸다. 한계: 중간 레코드의 길이 필드가 훼손되어
                // "선언한 길이만큼 남지 않음"으로 보이면 뒤의 정상 레코드가 꼬리로 오인되어 버려질 수 있다.
                // 버려지는 양은 레코드 하나의 최대 크기(헤더 + 상한) 미만이고, 호출자는 [truncatedBytes]로 알 수 있다.
                // 헤더도 다 못 쓴 채 끊긴 꼬리
                if (remaining < HEADER_BYTES) return records to pos

                val length = buffer.getInt(pos)
                val crc = buffer.getInt(pos + 4)
                val sequence = buffer.getLong(pos + 8)
                // 쓰는 쪽은 이런 길이를 쓰지 않는다. 끊긴 꼬리가 아니라 훼손이다. 길이를 믿고 메모리를 잡지 않는다.
                if (length < 0 || length > maxPayloadBytes) {
                    throw CorruptedJournalException("레코드 길이가 범위를 벗어났다: $length", pos.toLong())
                }
                val end = pos + HEADER_BYTES + length
                // 선언한 길이만큼 남아 있지 않다: 쓰다 끊긴 꼬리
                if (end > bytes.size) return records to pos

                val payload = bytes.copyOfRange(pos + HEADER_BYTES, end)
                if (checksum(sequence, payload) != crc) {
                    // 마지막 레코드의 체크섬 불일치는 쓰다 만 것일 수 있다. 뒤에 더 있으면 중간 훼손이다.
                    if (end == bytes.size) return records to pos
                    throw CorruptedJournalException("체크섬이 맞지 않는다: 순번 $sequence", pos.toLong())
                }
                if (sequence != records.size + 1L) {
                    throw CorruptedJournalException("순번이 이어지지 않는다: 기대 ${records.size + 1}, 실제 $sequence", pos.toLong())
                }
                records += JournalRecord(sequence, payload)
                pos = end
            }
            return records to pos
        }

        internal fun checksum(sequence: Long, payload: ByteArray): Int {
            val crc = CRC32()
            crc.update(ByteBuffer.allocate(8).putLong(sequence).array())
            crc.update(payload)
            return crc.value.toInt()
        }
    }
}
