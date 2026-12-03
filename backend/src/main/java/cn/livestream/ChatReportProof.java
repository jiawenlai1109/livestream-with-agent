package cn.livestream;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class ChatReportProof {
  private final JdbcTemplate db;
  private volatile SecretKeySpec signingKey;

  record Message(String id, String room, String session, String sender, String text, String sentAt) {}

  ChatReportProof(JdbcTemplate db) {
    this.db = db;
  }

  String sign(Message message) {
    var data = String.join("\n", "chat-report-v1", message.id(), message.room(), message.session(),
        message.sender(), message.sentAt(), message.text());
    try {
      var mac = Mac.getInstance("HmacSHA256");
      mac.init(key());
      return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
    } catch (GeneralSecurityException failure) {
      throw new IllegalStateException("Cannot authenticate chat report evidence", failure);
    }
  }

  Instant verify(Message message, String proof) {
    Instant sentAt;
    try {
      sentAt = Instant.parse(message.sentAt());
    } catch (java.time.format.DateTimeParseException failure) {
      throw new ApiError(400, "INVALID_REPORT_PROOF");
    }
    if (!MessageDigest.isEqual(sign(message).getBytes(StandardCharsets.US_ASCII), proof.getBytes(StandardCharsets.UTF_8)))
      throw new ApiError(400, "INVALID_REPORT_PROOF");
    Instant now = Instant.now();
    if (sentAt.isAfter(now.plusSeconds(30)) || !sentAt.plusSeconds(86400).isAfter(now))
      throw new ApiError(409, "REPORT_EXPIRED");
    return sentAt;
  }

  private SecretKeySpec key() {
    var current = signingKey;
    if (current != null) return current;
    synchronized (this) {
      if (signingKey != null) return signingKey;
      var found = db.queryForList("select secret from chat_report_keys where key_id=1", String.class);
      if (found.isEmpty()) {
        var bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        try {
          db.update("insert into chat_report_keys(key_id,secret) values (1,?)",
              Base64.getEncoder().encodeToString(bytes));
        } catch (DuplicateKeyException alreadyCreated) {
          // A peer generated the shared key while this node was starting.
        }
        found = db.queryForList("select secret from chat_report_keys where key_id=1", String.class);
      }
      signingKey = new SecretKeySpec(Base64.getDecoder().decode(found.getFirst()), "HmacSHA256");
      return signingKey;
    }
  }
}
