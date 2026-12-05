package io.github.aswoo.exchange.common

/**
 * base 자산의 수량. [units]는 최소 단위 정수이고 [scale]은 소수 자릿수다.
 * 예: scale 8, units 150_000_000 → 1.5
 *
 * 마켓마다 scale이 다르므로 scale을 값에 같이 들고 다닌다. 서로 다른 scale을 섞으면
 * 조용히 틀린 값이 나오기 때문에 더하기·비교는 scale이 다르면 예외를 던진다(ADR-0002 한계 1번).
 */
data class Quantity(val units: Long, val scale: Int) : Comparable<Quantity> {
    init {
        require(scale in 0..MAX_SCALE) { "scale은 0..$MAX_SCALE 이어야 한다: $scale" }
        require(units >= 0) { "수량은 음수일 수 없다: $units" }
    }

    operator fun plus(other: Quantity): Quantity {
        requireSameScale(other)
        return Quantity(Math.addExact(units, other.units), scale)
    }

    /** 결과가 음수가 되면 예외다. */
    operator fun minus(other: Quantity): Quantity {
        requireSameScale(other)
        return Quantity(Math.subtractExact(units, other.units), scale)
    }

    override fun compareTo(other: Quantity): Int {
        requireSameScale(other)
        return units.compareTo(other.units)
    }

    /** 수량 단위(lotSize)의 정수배인지. lot은 0보다 커야 한다. */
    fun isMultipleOf(lot: Quantity): Boolean {
        requireSameScale(lot)
        require(lot.units > 0) { "lotSize는 0보다 커야 한다" }
        return units % lot.units == 0L
    }

    private fun requireSameScale(other: Quantity) =
        require(scale == other.scale) { "scale이 다른 수량을 섞을 수 없다: $scale vs ${other.scale}" }

    companion object {
        /** 10^18 이 Long 범위(약 9.2 × 10^18) 안에 들어오는 최대 scale. */
        const val MAX_SCALE = 18
    }
}
