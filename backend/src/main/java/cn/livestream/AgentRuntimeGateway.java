package cn.livestream;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name="ls.agent.enabled",havingValue="true")
class AgentRuntimeGateway {
  final String base,token; final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build();
  final ObjectMapper json=new ObjectMapper();
  AgentRuntimeGateway(@Value("${ls.agent.runtime-base-url:}") String base,@Value("${ls.agent.runtime-api-token:}") String token){this.base=base;this.token=token;}
  Map<?,?> request(String id,String suffix) throws Exception {
    if(base.isBlank() || token.isBlank())return null;
    java.util.UUID.fromString(id);
    URI root=URI.create(base);
    if (!("http".equals(root.getScheme()) || "https".equals(root.getScheme())) || root.getHost()==null || root.getUserInfo()!=null || root.getQuery()!=null || root.getFragment()!=null || !(root.getPath().isEmpty()||root.getPath().equals("/")))return null;
    var req=HttpRequest.newBuilder(URI.create(base.replaceAll("/+$","")+"/internal/runtime/v1/tasks/"+id+suffix)).timeout(Duration.ofSeconds(3)).header("Authorization","Bearer "+token).GET().build();
    var response=client.send(req,HttpResponse.BodyHandlers.ofString());
    if(response.statusCode()!=200 || response.body().length()>1000000)return null;
    return json.readValue(response.body(),Map.class);
  }
  Object read(String id){
    try {
      Map<?,?> task=request(id,"");if(task==null)return Map.of("available",false);
      Object taskId=task.containsKey("taskId") ? task.get("taskId") : task.get("task_id");
      if (!id.equals(taskId)) return Map.of("available",false);
      return Map.of("available",true,"task",task);
    }catch(Exception e){if(e instanceof InterruptedException) Thread.currentThread().interrupt();return Map.of("available",false);}
  }
  Object events(String id,long after,int limit){
    try {
      Map<?,?> result=request(id,"/events?after="+after+"&limit="+limit);
      if(result==null || !(result.get("items") instanceof List<?> items) || items.size()>limit)return Map.of("available",false,"items",List.of());
      return Map.of("available",true,"items",items);
    }catch(Exception e){if(e instanceof InterruptedException)Thread.currentThread().interrupt();return Map.of("available",false,"items",List.of());}
  }
}
