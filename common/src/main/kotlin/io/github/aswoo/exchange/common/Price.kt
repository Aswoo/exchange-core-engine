package io.github.aswoo.exchange.common

/**
 * 가격. [units]는 최소 단위 정수이고 [scale]은 소수 자릿수다.
 * quote 최소 단위(KRW면 1원)를 10^-scale 로 쪼갠 단위다. 예: BTC-KRW는 scale 0이라 가격 1 = 1원.
 *
 * 0 이하 가격은 만들 수 없다. 서로 다른 scale을 섞으면 예외다([Quantity]와 같은 이유).
 */
data class Price(val units: Long, val scale: Int) : Comparable<Price> {
    init {
        require(scale in 0..Quantity.MAX_SCALE) { "scale은 0..${Quantity.MAX_SCALE} 이어야 한다: $scale" }
        require(units > 0) { "가격은 0보다 커야 한다: $units" }
    }

    override fun compareTo(other: Price): Int {
        requireSameScale(other)
        return units.compareTo(other.units)
    }

    /** 호가단위(tick)의 정수배인지. tick은 0보다 커야 한다. */
    fun isMultipleOf(tick: Price): Boolean {
        requireSameScale(tick)
        return units % tick.units == 0L
    }

    private fun requireSameScale(other: Price) =
        require(scale == other.scale) { "scale이 다른 가격을 섞을 수 없다: $scale vs ${other.scale}" }
}

/**
 * 체결 금액(notional) = floor(가격 × 수량 / 10^(priceScale + qtyScale)).
 *
 * 체결 한 건에서 **이 값을 한 번만 계산해** 매수 지불액과 매도 수령액에 똑같이 쓴다(ADR-0002 결정 2).
 * 한쪽은 올리고 한쪽은 내리면 체결마다 1단위가 새서 합 0이 깨진다.
 * priceScale이 0이면 ADR의 식 `price × qty / 10^qtyScale`과 같다.
 *
 * 곱셈이 Long을 넘으면 예외이고, 두 scale의 합이 18을 넘으면 10^n이 Long에 안 들어가므로 거부한다.
 */
fun notional(price: Price, quantity: Quantity): Money {
    val totalScale = price.scale + quantity.scale
    require(totalScale <= Quantity.MAX_SCALE) { "priceScale + qtyScale은 ${Quantity.MAX_SCALE} 이하여야 한다: $totalScale" }
    val product = Math.multiplyExact(price.units, quantity.units)
    return Money(product / POW10[totalScale])
}

private val POW10: LongArray = LongArray(Quantity.MAX_SCALE + 1).also { table ->
    table[0] = 1
    for (i in 1 until table.size) table[i] = table[i - 1] * 10
}
