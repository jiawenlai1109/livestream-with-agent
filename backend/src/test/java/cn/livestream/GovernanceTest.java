package cn.livestream;

import static org.junit.jupiter.api.Assertions.*;

import jakarta.servlet.http.Cookie;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@SpringBootTest
class GovernanceTest {
  private static final String PASSWORD = "test-local-password";
  @Autowired State state;
  @Autowired Api api;
  @Autowired GovernanceApi governance;
  @Autowired ChatReportProof proof;
  @Autowired TradeService trade;

  private record Identity(State.User user, MockHttpServletRequest request, String token) {}

  private Identity account(String role) {
    String userId = state.id(), username = userId.replace("-", "");
    state.db.update("insert into accounts values (?,?,?,?)", userId, username, state.hash(PASSWORD), role);
    var user = new State.User(userId, username, role);
    String token = state.id();
    state.remember(token, user, Instant.now().plusSeconds(120));
    var request = new MockHttpServletRequest();
    request.setCookies(new Cookie("LS_SESSION", token));
    return new Identity(user, request, token);
  }

  private String room(Identity host) {
    String room = state.id();
    state.db.update("insert into rooms values (?,?,?,null,'OFFLINE',null)", room, host.user.userId(), "Governance test room");
    api.start(room, Map.of(), host.request);
    return room;
  }

  @Test
  void adminChangesRolesAndBlocksLoginRevokingOldSessions() {
    var admin = account("ADMIN");
    var operator = account("OPERATOR");
    var viewer = account("VIEWER");
    var update = Map.<String, Object>of("role", "HOST", "status", "DISABLED", "expectedRole", "VIEWER",
        "expectedStatus", "ACTIVE", "reason", "Account review");
    String target = viewer.user.userId();
    assertEquals("FORBIDDEN", assertThrows(ApiError.class, () -> governance.accounts(operator.request, "", "", "", 0)).code);
    assertEquals("CANNOT_CHANGE_OWN_ACCOUNT", assertThrows(ApiError.class,
        () -> governance.changeAccount(admin.request, admin.user.userId(), update)).code);
    var disabled = (Map<?, ?>) governance.changeAccount(admin.request, target, update);
    assertEquals("DISABLED", disabled.get("status"));
    assertNull(state.token(viewer.token));
    var credentials = Map.<String, Object>of("username", viewer.user.username(), "password", PASSWORD);
    assertEquals("ACCOUNT_DISABLED", assertThrows(ApiError.class,
        () -> api.auth(credentials, new MockHttpServletResponse())).code);
    assertEquals("ACCOUNT_CHANGED", assertThrows(ApiError.class,
        () -> governance.changeAccount(admin.request, target, update)).code);
    var listed = (Map<?, ?>) governance.accounts(admin.request, viewer.user.username(), "HOST", "DISABLED", 0);
    assertEquals(List.of(disabled), listed.get("items"));
    assertFalse(disabled.containsKey("password_hash"));
    governance.changeAccount(admin.request, target, Map.of("role", "HOST", "status", "ACTIVE", "expectedRole", "HOST",
        "expectedStatus", "DISABLED", "reason", "Review completed"));
    assertEquals(List.of("VIEWER", "HOST"), ((Map<?, ?>) api.auth(credentials, new MockHttpServletResponse())).get("roles"));
    assertNull(state.token(viewer.token));
  }

  @Test
  void verifiedReportsAreGroupedAndReviewedOnceWithoutShorteningAnExistingMute() {
    var sender = account("HOST");
    var reporter = account("VIEWER");
    var otherReporter = account("VIEWER");
    var operator = account("OPERATOR");
    String room = room(sender), session = state.room(room).sessionId();
    var message = new ChatReportProof.Message(state.id(), room, session, sender.user.userId(), "sample", Instant.now().toString());
    var body = Map.<String, Object>of("messageId", message.id(), "sessionId", session, "senderId", message.sender(),
        "text", message.text(), "sentAt", message.sentAt(), "proof", new ChatReportProof(state.db).sign(message),
        "category", "SPAM", "detail", "Repeated advert");
    var modified = new HashMap<>(body);
    modified.put("text", "different");
    assertEquals("INVALID_REPORT_PROOF", assertThrows(ApiError.class, () -> governance.report(reporter.request, room, modified)).code);
    governance.report(reporter.request, room, body);
    governance.report(reporter.request, room, body);
    governance.report(otherReporter.request, room, body);
    var details = (Map<?, ?>) governance.reportDetails(operator.request, message.id(), 0);
    assertEquals(2, ((Number) ((Map<?, ?>) details.get("case")).get("report_count")).intValue());
    assertEquals(2, ((List<?>) ((Map<?, ?>) details.get("reports")).get("items")).size());
    assertEquals("FORBIDDEN", assertThrows(ApiError.class, () -> governance.reportDetails(reporter.request, message.id(), 0)).code);

    Instant previous = Instant.now().truncatedTo(ChronoUnit.SECONDS).plusSeconds(1800);
    api.mute(room, Map.of("userId", sender.user.userId(), "reason", "Existing sanction", "until", previous.toString()), operator.request);
    var action = Map.<String, Object>of("action", "MUTE", "reason", "Confirmed advertising", "durationMinutes", 15);
    var reviewed = (Map<?, ?>) governance.review(operator.request, message.id(), action);
    assertEquals("MUTED", reviewed.get("status"));
    assertEquals(previous, state.db.queryForObject("select until_at from mutes where room_id=? and user_id=?", Timestamp.class,
        room, sender.user.userId()).toInstant());
    assertEquals("REPORT_ALREADY_REVIEWED", assertThrows(ApiError.class, () -> governance.review(operator.request, message.id(), action)).code);
    assertEquals("MUTED", ((Map<?, ?>) governance.report(otherReporter.request, room, body)).get("status"));
  }

  @Test
  void repricingAndDelistingProtectExistingOrdersAndRejectOldVersions() {
    var host = account("HOST");
    var viewer = account("VIEWER");
    var operator = account("OPERATOR");
    String room = room(host), session = state.room(room).sessionId();
    var newGift = Map.<String, Object>of("name", "Test lantern", "unitCoins", 80, "reason", "New item");
    assertEquals("FORBIDDEN", assertThrows(ApiError.class, () -> governance.createGift(viewer.request, newGift)).code);
    var draft = (Map<?, ?>) governance.createGift(operator.request, newGift);
    String gift = (String) draft.get("id"), first = (String) draft.get("price_version");
    assertEquals(false, draft.get("available"));
    var live = (Map<?, ?>) governance.changeGift(operator.request, gift, giftEdit(first, 80, true));
    String liveVersion = (String) live.get("price_version"), owner = viewer.user.userId();
    trade.tx.executeWithoutResult(ignored -> {
      trade.lock(owner);
      trade.change(owner, 300, "RECHARGE", state.id(), Instant.now());
    });
    var order = trade.createGift(owner, "catalog-price-test", room, session, gift, 1, liveVersion);
    var changed = (Map<?, ?>) governance.changeGift(operator.request, gift, giftEdit(liveVersion, 100, true));
    assertEquals("GIFT_VERSION_CHANGED", assertThrows(ApiError.class,
        () -> governance.changeGift(operator.request, gift, giftEdit(liveVersion, 83, true))).code);
    assertEquals("PRICE_CHANGED", assertThrows(ApiError.class,
        () -> trade.createGift(owner, "another-key", room, session, gift, 1, liveVersion)).code);
    assertEquals(order, trade.createGift(owner, "catalog-price-test", room, session, gift, 1, liveVersion));
    String changedVersion = (String) changed.get("price_version");
    governance.changeGift(operator.request, gift, giftEdit(changedVersion, 100, false));
    assertEquals("GIFT_UNAVAILABLE", assertThrows(ApiError.class,
        () -> trade.createGift(owner, "after-delisting", room, session, gift, 1, changedVersion)).code);
    assertEquals(220, trade.wallet(owner));
  }

  private Map<String, Object> giftEdit(String version, int coins, boolean available) {
    return Map.of("name", "Test lantern", "unitCoins", coins, "available", available,
        "expectedVersion", version, "reason", "Catalog change");
  }
}
