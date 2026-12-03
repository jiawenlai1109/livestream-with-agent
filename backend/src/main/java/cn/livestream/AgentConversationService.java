package cn.livestream;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Service
@ConditionalOnProperty(name = "ls.agent.enabled", havingValue = "true")
class AgentConversationService {
  private static final int PAGE_SIZE = 20;
  private static final Set<String> ORDER_KINDS = Set.of("gift", "recharge", "seckill");
  private static final Pattern ORDER_ID = Pattern.compile("[A-Za-z0-9_-]{1,36}");

  record OrderScope(String kind, String orderId) {
    Map<String, Object> filters() {
      return Map.of("kind", kind, "orderId", orderId);
    }
  }

  record Turn(long turnNumber, String taskId, String prompt, String createdAt) {}

  record Conversation(String conversationId, String anchorTaskId, String orderKind, String orderId,
                      List<Turn> turns, Long olderBefore) {}

  private record ConversationRow(String id, String anchorTaskId, OrderScope scope) {}

  private final JdbcTemplate db;
  private final AgentControlService tasks;

  AgentConversationService(JdbcTemplate db, AgentControlService tasks) {
    this.db = db;
    this.tasks = tasks;
  }

  static OrderScope exactOrder(Map<?, ?> filters) {
    if (!(filters.get("kind") instanceof String kind) || !ORDER_KINDS.contains(kind)) return null;

    Object value = null;
    if (filters.keySet().equals(Set.of("kind", "orderId"))) {
      value = filters.get("orderId");
    } else if (filters.keySet().equals(Set.of("kind", "orderIds"))
        && filters.get("orderIds") instanceof List<?> ids && ids.size() == 1) {
      value = ids.getFirst();
    }
    return value instanceof String id && ORDER_ID.matcher(id).matches() ? new OrderScope(kind, id) : null;
  }

  static OrderScope linkedOrder(JdbcTemplate db, String taskId) {
    return db.query("""
        select c.order_kind, c.order_id
        from agent_conversation_turns t join agent_conversations c on c.id = t.conversation_id
        where t.task_id = ?
        """, (rs, number) -> new OrderScope(rs.getString(1), rs.getString(2)), taskId)
        .stream().findFirst().orElse(null);
  }

  private OrderScope anchorScope(Map<String, Object> task) {
    String domain = tasks.effectiveDomain(task);
    Map<String, Object> filters = tasks.effectiveFilters(task);
    if (!tasks.domains(domain, filters).contains("ORDER")) return null;
    if (filters.get("domains") instanceof List<?> branches) {
      for (Object element : branches) {
        if (element instanceof Map<?, ?> branch && "ORDER".equals(branch.get("domain"))
            && branch.get("filters") instanceof Map<?, ?> orderFilters) {
          return exactOrder(orderFilters);
        }
      }
      return null;
    }
    return exactOrder(filters);
  }

  @Transactional(readOnly = true)
  public Conversation byTask(State.User actor, String taskId) {
    tasks.owned(taskId, actor, false);
    String conversation = linkedId(taskId);
    return conversation == null ? null : page(owned(actor, conversation, false), null);
  }

  @Transactional
  public Conversation start(State.User actor, String taskId) {
    // Both a scope amendment and a conversation attachment lock this task first.
    Map<String, Object> task = tasks.owned(taskId, actor, true);
    String existing = linkedId(taskId);
    if (existing != null) return page(owned(actor, existing, false), null);

    OrderScope scope = anchorScope(task);
    if (scope == null) throw new ApiError(400, "INVALID_REQUEST");
    String conversation = UUID.randomUUID().toString();
    db.update("""
        insert into agent_conversations(id, owner_id, anchor_task_id, order_kind, order_id)
        values (?, ?, ?, ?, ?)
        """, conversation, actor.userId(), taskId, scope.kind(), scope.orderId());
    db.update("""
        insert into agent_conversation_turns(conversation_id, turn_number, task_id)
        values (?, 1, ?)
        """, conversation, taskId);
    return page(new ConversationRow(conversation, taskId, scope), null);
  }

  @Transactional(readOnly = true)
  public Conversation read(State.User actor, String conversationId, Long before) {
    return page(owned(actor, conversationId, false), before);
  }

  @Transactional
  public Map<String, Object> append(State.User actor, String conversationId, String clientRequestId, String prompt) {
    ConversationRow conversation = owned(actor, conversationId, true);
    String requestKey = TradeService.keyHash(clientRequestId);
    List<String> existing = db.queryForList("""
        select task_id from agent_conversation_turns where conversation_id = ? and request_key = ?
        """, String.class, conversationId, requestKey);
    if (!existing.isEmpty()) {
      Map<String, Object> task = tasks.owned(existing.getFirst(), actor, false);
      if (!prompt.equals(task.get("prompt"))) throw new ApiError(409, "CONFLICT");
      return tasks.view(task);
    }

    Long previous = db.queryForObject("""
        select max(turn_number) from agent_conversation_turns where conversation_id = ?
        """, Long.class, conversationId);
    if (previous == null) throw new IllegalStateException("Conversation missing its anchor turn");
    // A private deduplication key keeps this write independent of public standalone task keys.
    Map<String, Object> task = tasks.create(actor, Map.of(
        "clientRequestId", "conversation:" + UUID.randomUUID(),
        "prompt", prompt, "domain", "ORDER", "filters", conversation.scope().filters()));
    db.update("""
        insert into agent_conversation_turns(conversation_id, turn_number, task_id, request_key)
        values (?, ?, ?, ?)
        """, conversationId, previous + 1, task.get("taskId"), requestKey);
    return task;
  }

  private String linkedId(String taskId) {
    return db.queryForList("""
        select conversation_id from agent_conversation_turns where task_id = ?
        """, String.class, taskId).stream().findFirst().orElse(null);
  }

  private ConversationRow owned(State.User actor, String id, boolean lock) {
    String statement = """
        select id, anchor_task_id, order_kind, order_id
        from agent_conversations where id = ? and owner_id = ?
        """;
    return db.query(statement + (lock ? " for update" : ""), (rs, number) ->
        new ConversationRow(rs.getString("id"), rs.getString("anchor_task_id"),
            new OrderScope(rs.getString("order_kind"), rs.getString("order_id"))),
        id, actor.userId()).stream().findFirst().orElseThrow(() -> new ApiError(404, "NOT_FOUND"));
  }

  private Conversation page(ConversationRow conversation, Long before) {
    String statement = """
        select t.turn_number, t.task_id, a.prompt, a.created_at
        from agent_conversation_turns t join agent_tasks a on a.id = t.task_id
        where t.conversation_id = ?
        """;
    List<Object> args = new ArrayList<>();
    args.add(conversation.id());
    if (before != null) {
      statement += " and t.turn_number < ? ";
      args.add(before);
    }
    statement += " order by t.turn_number desc limit ?";
    args.add(PAGE_SIZE + 1);
    List<Turn> rows = db.query(statement, (rs, number) ->
        new Turn(rs.getLong("turn_number"), rs.getString("task_id"), rs.getString("prompt"),
            rs.getTimestamp("created_at").toInstant().toString()), args.toArray());
    List<Turn> turns = new ArrayList<>(rows.subList(0, Math.min(PAGE_SIZE, rows.size())));
    Long olderBefore = rows.size() > PAGE_SIZE ? turns.getLast().turnNumber() : null;
    Collections.reverse(turns);
    return new Conversation(conversation.id(), conversation.anchorTaskId(), conversation.scope().kind(),
        conversation.scope().orderId(), List.copyOf(turns), olderBefore);
  }
}

@RestController
@RequestMapping("/api/v1/ops/agent/conversations")
@ConditionalOnProperty(name = "ls.agent.enabled", havingValue = "true")
class AgentConversationApi {
  private final State state;
  private final AgentConversationService service;

  AgentConversationApi(State state, AgentConversationService service) {
    this.state = state;
    this.service = service;
  }

  private State.User actor(HttpServletRequest request) {
    State.User user = state.require(request);
    state.operator(user);
    return user;
  }

  @GetMapping
  Map<String, AgentConversationService.Conversation> byTask(HttpServletRequest request, @RequestParam String taskId) {
    State.User user = actor(request);
    return Collections.singletonMap("conversation", service.byTask(user, AgentControlService.required(taskId, 36)));
  }

  @PostMapping
  AgentConversationService.Conversation start(HttpServletRequest request, @RequestBody Map<String, Object> body) {
    State.User user = actor(request);
    AgentControlService.keys(body, "taskId");
    return service.start(user, AgentControlService.required(body.get("taskId"), 36));
  }

  @GetMapping("/{conversationId}")
  AgentConversationService.Conversation read(HttpServletRequest request, @PathVariable String conversationId,
                                             @RequestParam(required = false) String before) {
    State.User user = actor(request);
    Long cursor = null;
    if (before != null) {
      try {
        cursor = Long.parseLong(before);
        if (cursor < 1) throw new NumberFormatException();
      } catch (NumberFormatException badCursor) {
        throw new ApiError(400, "INVALID_REQUEST");
      }
    }
    return service.read(user, conversationId, cursor);
  }

  @PostMapping("/{conversationId}/turns")
  ResponseEntity<Map<String, Object>> append(HttpServletRequest request, @PathVariable String conversationId,
                                            @RequestBody Map<String, Object> body) {
    State.User user = actor(request);
    AgentControlService.keys(body, "clientRequestId", "prompt");
    String key = AgentControlService.required(body.get("clientRequestId"), 128);
    String prompt = AgentControlService.required(body.get("prompt"), 4000);
    return ResponseEntity.accepted().body(service.append(user, conversationId, key, prompt));
  }
}
