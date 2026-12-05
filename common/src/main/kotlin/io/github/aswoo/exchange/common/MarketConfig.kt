package io.github.aswoo.exchange.common

/** 주문이 거부된 이유. 접수 시점에 한 가지만 알려 준다(검사 순서는 [MarketConfig.validateOrder] 참고). */
enum class RejectReason { SCALE_MISMATCH, PRICE_ABOVE_MAX, PRICE_NOT_ON_TICK, QTY_BELOW_MIN, QTY_ABOVE_MAX, QTY_NOT_ON_LOT, NOTIONAL_BELOW_MIN }

class OrderRejectedException(val reason: RejectReason, message: String) : RuntimeException(message)

/**
 * 마켓 하나의 값 표현·호가단위·수수료 설정(ADR-0002).
 *
 * 생성(=설정 로드) 시점에 모든 정합성을 검사한다. 잘못된 설정이면 예외이므로 기동을 거부할 수 있다.
 * 특히 허용 최대 가격 × 최대 수량이 Long을 넘지 않음을 여기서 보증한다(합격 기준 3).
 * 그러면 범위 안의 주문은 런타임 곱셈에서 오버플로하지 않는다.
 */
class MarketConfig(
    val symbol: String,
    val priceScale: Int,
    val qtyScale: Int,
    val tickSize: Price,
    val lotSize: Quantity,
    val minQty: Quantity,
    val maxQty: Quantity,
    val maxPrice: Price,
    val minNotional: Money,
    val feeBps: Int,
) {
    init {
        require(tickSize.scale == priceScale && maxPrice.scale == priceScale) { "가격 설정의 scale이 priceScale($priceScale)과 다르다" }
        require(lotSize.scale == qtyScale && minQty.scale == qtyScale && maxQty.scale == qtyScale) { "수량 설정의 scale이 qtyScale($qtyScale)과 다르다" }
        require(lotSize.units > 0) { "lotSize는 0보다 커야 한다" }
        require(minQty.units > 0 && minQty.isMultipleOf(lotSize)) { "minQty는 0보다 크고 lotSize의 배수여야 한다" }
        require(maxQty >= minQty && maxQty.isMultipleOf(lotSize)) { "maxQty는 minQty 이상이고 lotSize의 배수여야 한다" }
        require(maxPrice.isMultipleOf(tickSize)) { "maxPrice는 tickSize의 배수여야 한다" }
        require(feeBps in 0..Money.BPS_DENOMINATOR) { "feeBps 범위 오류: $feeBps" }

        // 합격 기준 3: 최대값 조합이 Long을 넘으면 설정 자체를 거부한다. 수수료 곱셈도 같이 본다.
        val maxNotional = try {
            notional(maxPrice, maxQty)
        } catch (e: ArithmeticException) {
            throw IllegalArgumentException("maxPrice × maxQty가 Long 범위를 넘는다", e)
        }
        try {
            maxNotional.fee(feeBps)
        } catch (e: ArithmeticException) {
            throw IllegalArgumentException("최대 금액 × feeBps가 Long 범위를 넘는다", e)
        }
    }

    /**
     * 지정가 주문 접수 검사. 통과하면 체결 금액 기준이 되는 notional을 돌려준다.
     * 최소 주문 금액은 접수 시점에만 검사하고 체결에는 다시 적용하지 않는다(ADR-0002 결정 6).
     * 거부되어도 아무 상태도 바꾸지 않는다.
     */
    fun validateOrder(price: Price, quantity: Quantity): Money {
        if (price.scale != priceScale || quantity.scale != qtyScale) reject(RejectReason.SCALE_MISMATCH, "scale이 마켓 설정과 다르다")
        if (price > maxPrice) reject(RejectReason.PRICE_ABOVE_MAX, "가격이 최대값을 넘는다")
        if (!price.isMultipleOf(tickSize)) reject(RejectReason.PRICE_NOT_ON_TICK, "호가단위에 맞지 않는다")
        if (quantity < minQty) reject(RejectReason.QTY_BELOW_MIN, "수량이 최소 수량 미만이다")
        if (quantity > maxQty) reject(RejectReason.QTY_ABOVE_MAX, "수량이 최대값을 넘는다")
        if (!quantity.isMultipleOf(lotSize)) reject(RejectReason.QTY_NOT_ON_LOT, "수량 단위에 맞지 않는다")
        val amount = notional(price, quantity)
        if (amount < minNotional) reject(RejectReason.NOTIONAL_BELOW_MIN, "주문 금액이 최소 주문 금액 미만이다")
        return amount
    }

    private fun reject(reason: RejectReason, message: String): Nothing = throw OrderRejectedException(reason, message)
}
