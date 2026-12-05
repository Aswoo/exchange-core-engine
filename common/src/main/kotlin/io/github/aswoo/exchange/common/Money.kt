package io.github.aswoo.exchange.common

/**
 * quote 통화의 금액. 값은 quote의 최소 단위 정수다(KRW면 1원).
 *
 * 음수는 허용하지 않는다. 원장의 음수 entry는 이 타입이 아니라 원장 쪽에서 부호를 붙여 다룬다.
 * 모든 산술은 오버플로 시 예외를 던지고, 객체는 불변이라 예외가 나도 상태가 바뀌지 않는다(ADR-0002 결정 5).
 */
@JvmInline
value class Money(val units: Long) : Comparable<Money> {
    init {
        require(units >= 0) { "금액은 음수일 수 없다: $units" }
    }

    operator fun plus(other: Money): Money = Money(Math.addExact(units, other.units))

    /** 결과가 음수가 되면 예외다. */
    operator fun minus(other: Money): Money = Money(Math.subtractExact(units, other.units))

    override fun compareTo(other: Money): Int = units.compareTo(other.units)

    /**
     * 수수료 = ceilDiv(금액 × feeBps, 10_000). 올림이므로 금액 > 0, feeBps > 0이면 항상 1 이상이다(ADR-0002 결정 4).
     * 반올림은 체결 한 건마다 한다. 호출하는 쪽이 건별로 부른다.
     */
    fun fee(feeBps: Int): Money {
        require(feeBps in 0..BPS_DENOMINATOR) { "feeBps는 0..$BPS_DENOMINATOR 이어야 한다: $feeBps" }
        val scaled = Math.multiplyExact(units, feeBps.toLong())
        return Money(Math.ceilDiv(scaled, BPS_DENOMINATOR.toLong()))
    }

    override fun toString(): String = "Money($units)"

    companion object {
        /** 1bps = 0.01% 이므로 100% = 10_000bps. */
        const val BPS_DENOMINATOR = 10_000
        val ZERO = Money(0)
    }
}
