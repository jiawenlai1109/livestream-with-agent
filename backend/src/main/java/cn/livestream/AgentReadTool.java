package cn.livestream;

import java.util.Map;

/** A named, bounded business read; authorization is enforced by the gateway. */
public interface AgentReadTool {
  String toolId();
  Map<String, Object> query(Map<String, Object> filters, int pageSize, String cursor);
}
