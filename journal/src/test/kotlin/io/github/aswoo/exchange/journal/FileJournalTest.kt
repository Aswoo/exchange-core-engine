package io.github.aswoo.exchange.journal

import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.CRC32
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 명세 #6: 레코드 형식, 체크섬, 꼬리·중간 손상, 순번 연속성, 복구 후 이어쓰기. */
class FileJournalTest {
    private val created = mutableListOf<Path>()

    @AfterTest
    fun cleanup() = created.forEach { it.deleteIfExists() }

    private fun tmp(): Path = Files.createTempFile("journal-test", ".log").also { created.add(it) }

    /** 구현과 별개로 형식을 다시 쓴다. 이 함수와 구현이 같은 바이트를 내야 형식이 지켜진 것이다. */
    private fun raw(sequence: Long, payload: ByteArray): ByteArray {
        val crc = CRC32()
        crc.update(ByteBuffer.allocate(8).putLong(sequence).array())
        crc.update(payload)
        return ByteBuffer.allocate(16 + payload.size)
            .putInt(payload.size).putInt(crc.value.toInt()).putLong(sequence).put(payload).array()
    }

    private fun payloadOf(seed: Int, size: Int) = ByteArray(size) { (seed * 31 + it).toByte() }

    /** 순번 1..N, 페이로드 크기 [sizes]인 레코드 파일의 바이트. */
    private fun fileBytes(sizes: List<Int>) =
        sizes.mapIndexed { i, size -> raw(i + 1L, payloadOf(i, size)) }.reduce { a, b -> a + b }

    private fun records(sizes: List<Int>) = sizes.mapIndexed { i, size -> JournalRecord(i + 1L, payloadOf(i, size)) }

    // 1. 쓰고 닫은 뒤 읽으면 같다. 파일 바이트가 명세의 형식과 같다
    @Test
    fun `쓰고 다시 열면 같은 레코드가 나오고 파일은 명세의 형식이다`() {
        val sizes = listOf(0, 1, 7, 100_000)
        val path = tmp().also { it.writeBytes(ByteArray(0)) }
        FileJournal.open(path).use { journal ->
            sizes.forEachIndexed { i, size -> journal.append(i + 1L, payloadOf(i, size)) }
            journal.sync()
        }

        assertEquals(fileBytes(sizes).toList(), path.readBytes().toList())
        FileJournal.open(path).use {
            assertEquals(records(sizes), it.recovered)
            assertEquals(0L, it.truncatedBytes)
        }
    }

    // 3. 중간 레코드의 바이트 하나를 뒤집으면 복구를 거부하고 위치를 알려 준다
    @Test
    fun `중간 레코드의 체크섬 순번 페이로드가 훼손되면 위치와 함께 거부한다`() {
        val sizes = List(5) { 10 }
        val recordSize = 26
        for (offset in 4 until recordSize) { // 길이 필드(0..3)를 뺀 모든 바이트
            val bytes = fileBytes(sizes)
            bytes[recordSize + offset] = (bytes[recordSize + offset].toInt() xor 0x5A).toByte()
            val path = tmp().also { it.writeBytes(bytes) }

            val e = assertFailsWith<CorruptedJournalException>("레코드 2의 $offset 번째 바이트") { FileJournal.open(path) }
            assertEquals(recordSize.toLong(), e.offset)
        }
    }

    // 4. 마지막 레코드를 모든 바이트 위치에서 잘라 본다
    @Test
    fun `마지막 레코드를 어느 위치에서 잘라도 앞의 온전한 레코드까지만 복구하고 파일도 줄인다`() {
        val sizes = listOf(5, 0, 12, 9)
        val full = fileBytes(sizes)
        val lastStart = full.size - (16 + sizes.last())

        for (cut in lastStart..full.size) {
            val path = tmp().also { it.writeBytes(full.copyOf(cut)) }
            val expected = if (cut == full.size) records(sizes) else records(sizes.dropLast(1))
            FileJournal.open(path).use {
                assertEquals(expected, it.recovered, "cut=$cut")
                val keep = if (cut == full.size) full.size else lastStart
                assertEquals((cut - keep).toLong(), it.truncatedBytes, "cut=$cut")
            }
            val keep = if (cut == full.size) full.size else lastStart
            assertEquals(keep.toLong(), Files.size(path), "파일이 온전한 곳까지 줄어야 한다 (cut=$cut)")
        }
    }

    // 4의 보강. 마지막 레코드가 통째로 있지만 체크섬이 틀리면 쓰다 만 것으로 보고 잘라낸다
    @Test
    fun `마지막 레코드의 체크섬 불일치는 꼬리로 보고 잘라낸다`() {
        val sizes = listOf(6, 6, 6)
        val bytes = fileBytes(sizes)
        bytes[bytes.size - 1] = (bytes.last().toInt() xor 0x11).toByte()
        val path = tmp().also { it.writeBytes(bytes) }

        FileJournal.open(path).use {
            assertEquals(records(sizes.dropLast(1)), it.recovered)
            assertEquals(22L, it.truncatedBytes)
        }
    }

    // 5. 훼손된 길이 필드는 메모리를 잡지 않고 거부된다
    @Test
    fun `범위를 벗어난 길이는 거부한다`() {
        for (badLength in listOf(Int.MAX_VALUE, -1, 2_000_000)) {
            val bytes = fileBytes(List(5) { 10 })
            ByteBuffer.wrap(bytes).putInt(26, badLength) // 레코드 2의 길이
            val path = tmp().also { it.writeBytes(bytes) }

            val e = assertFailsWith<CorruptedJournalException>("길이 $badLength") { FileJournal.open(path) }
            assertEquals(26L, e.offset)
        }
    }

    // 5의 한계 고정. 길이가 상한 안이면서 파일 끝을 넘는 훼손은 꼬리로 보이지만, 잘라낸 양으로 드러난다
    @Test
    fun `길이 훼손이 꼬리처럼 보이면 잘라낸 바이트 수가 레코드 하나보다 커서 드러난다`() {
        val bytes = fileBytes(List(5) { 10 })
        ByteBuffer.wrap(bytes).putInt(78, 60) // 레코드 4의 길이를 60으로: 선언한 끝이 파일 끝을 넘는다
        val path = tmp().also { it.writeBytes(bytes) }

        FileJournal.open(path).use {
            assertEquals(3, it.recovered.size)
            assertTrue(it.truncatedBytes > 26, "정상 레코드가 함께 버려졌음을 호출자가 알 수 있어야 한다: ${it.truncatedBytes}")
        }
    }

    // 6. 순번이 1부터 이어지지 않으면 거부한다
    @Test
    fun `순번에 빈틈이 있거나 1로 시작하지 않으면 거부한다`() {
        val gap = raw(1, byteArrayOf(1)) + raw(2, byteArrayOf(2)) + raw(4, byteArrayOf(4))
        val e = assertFailsWith<CorruptedJournalException> { FileJournal.open(tmp().also { it.writeBytes(gap) }) }
        assertEquals(34L, e.offset)

        val notFromOne = raw(2, byteArrayOf(1))
        assertFailsWith<CorruptedJournalException> { FileJournal.open(tmp().also { it.writeBytes(notFromOne) }) }
    }

    @Test
    fun `쓸 때도 순번이 이어지지 않거나 페이로드가 상한을 넘으면 거부한다`() {
        FileJournal.open(tmp(), maxPayloadBytes = 16).use { journal ->
            assertFailsWith<IllegalArgumentException> { journal.append(2, byteArrayOf(1)) }
            journal.append(1, ByteArray(16))
            assertFailsWith<IllegalArgumentException> { journal.append(2, ByteArray(17)) }
            assertFailsWith<IllegalArgumentException> { journal.append(1, byteArrayOf(1)) }
        }
    }

    // 12. 꼬리를 자르고 복구한 뒤 이어쓴 기록이 다음 복구에서도 정상이다
    @Test
    fun `꼬리를 잘라낸 뒤 이어쓴 기록이 다음 복구에서 정상으로 읽힌다`() {
        val sizes = listOf(8, 8, 8)
        val full = fileBytes(sizes)
        val path = tmp().also { it.writeBytes(full.copyOf(full.size - 5)) } // 마지막 레코드가 끊김

        FileJournal.open(path).use {
            assertEquals(2, it.recovered.size)
            it.append(3, byteArrayOf(9, 9))
            it.sync()
        }

        FileJournal.open(path).use {
            assertEquals(records(sizes.take(2)) + JournalRecord(3, byteArrayOf(9, 9)), it.recovered)
            assertEquals(0L, it.truncatedBytes)
        }
    }
}
