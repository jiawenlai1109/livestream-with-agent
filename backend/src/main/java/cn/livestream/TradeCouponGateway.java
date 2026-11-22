package cn.livestream;

/** Coupon implementations must join the caller's JDBC transaction. */
public interface TradeCouponGateway {
  record Quote(long discountFen, long payableFen, long creditedCoins) {}

  Quote reserve(String userId, String couponId, long originalFen, String orderId);

  void redeem(String userId, String couponId, String orderId);
}
