package cn.livestream;

import java.time.Instant;

/** Implementations join the caller's transaction and follow account, order, coupon lock order. */
public interface TradeCouponGateway {
  record Quote(long discountFen, long payableFen, long creditedCoins, Instant expiresAt) {}

  Quote quote(String userId, String couponId, long originalFen);

  Quote reserve(String userId, String couponId, long originalFen, String orderId);

  void redeem(String userId, String couponId, String orderId, Instant decidedAt);

  void release(String userId, String couponId, String orderId);

  Instant now();
}
