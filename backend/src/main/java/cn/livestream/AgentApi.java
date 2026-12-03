package cn.livestream;

import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnProperty(name="ls.agent.enabled", havingValue="true")
class AgentApi {
  final State state; final AgentControlService service; final AgentRuntimeGateway gateway;
  AgentApi(State state,AgentControlService service, AgentRuntimeGateway gateway){this.state=state;this.service=service;this.gateway=gateway;}
  State.User operator(HttpServletRequest req){var user=state.require(req);state.operator(user);return user;}
  @PostMapping("/api/v1/ops/agent/tasks")
  Object create(HttpServletRequest req,@RequestBody Map<String,Object> body){return ResponseEntity.accepted().body(service.create(operator(req),body));}
  @GetMapping("/api/v1/ops/agent/tasks")
  Object list(HttpServletRequest req){var u=operator(req); return Map.of("items",service.listOwned(u));}
  @GetMapping("/api/v1/ops/agent/tasks/{id}")
  Object get(HttpServletRequest req,@PathVariable String id){var result=new LinkedHashMap<>(service.view(service.owned(id,operator(req),false))); result.put("runtime",gateway.read(id)); return result;}
  @GetMapping("/api/v1/ops/agent/tasks/{id}/events")
  Object events(HttpServletRequest req,@PathVariable String id,@RequestParam(defaultValue="0") long after,@RequestParam(defaultValue="50") int limit){
    service.owned(id,operator(req),false);if(after<0||limit<1||limit>100)throw new ApiError(400,"INVALID_REQUEST");return gateway.events(id,after,limit);
  }
  @PostMapping("/api/v1/ops/agent/tasks/{id}/{action:input|claim|cancel|reauthorize}")
  Object control(HttpServletRequest req,@PathVariable String id,@PathVariable String action,@RequestBody Map<String,Object> body){return service.control(id,operator(req),action,body);}
  @GetMapping("/internal/agent/v1/tasks/{id}/context")
  Object context(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String id){service.runtime(auth); return service.context(service.authorized(id,true));}
  @PostMapping("/internal/agent/v1/tasks/{id}/queries/{tool}")
  Object query(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String id,@PathVariable String tool,@RequestBody Map<String,Object> body){service.runtime(auth);return service.query(id,tool,body);}
}
