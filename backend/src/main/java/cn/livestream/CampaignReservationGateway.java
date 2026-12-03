package cn.livestream;

import java.time.Instant;

/** Reservation transitions join the caller's transaction; lock the reservation first. */
public interface CampaignReservationGateway {
  record Reservation(
      String reservationId,
      String campaignId,
      String userId,
      long amountFen,
      String currency,
      String entitlementName,
      Instant reserveBy,
      Instant endsAt,
      String state,
      String orderId) {}

  Reservation lock(String id);

  boolean markOrdered(String id, String orderId);

  boolean consume(String id);

  boolean release(String id);
}
