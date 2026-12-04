import kotlin.test.Test
import kotlin.test.assertEquals

// 빌드·테스트 파이프라인이 도는지만 확인하는 자리표시 테스트. 실제 테스트가 생기면 지운다.
class SmokeTest {
    @Test
    fun buildRuns() = assertEquals(2, 1 + 1)
}
