package cn.livestream;

import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** Only public views are cached. A concurrent stale fill can survive for at most one second. */
@Component
class CampaignPublicReader {
  private static final Logger log = LoggerFactory.getLogger(CampaignPublicReader.class);
  private final CampaignService service;
  private final CampaignPublicCache cache;
  private final ObjectMapper json = new ObjectMapper();
  private long lastWarning;

  @Autowired
  CampaignPublicReader(CampaignService service, ObjectProvider<CampaignPublicCache> cache) {
    this(service, cache.getIfAvailable());
  }

  CampaignPublicReader(CampaignService service, CampaignPublicCache cache) {
    this.service = service;
    this.cache = cache;
  }

  Object list() {
    if (cache != null) {
      try {
        String value = cache.get();
        if (value != null) return json.readValue(value, Object.class);
      } catch (RuntimeException failure) {
        warn(failure);
      }
    }
    var result = Map.of("items", service.list(false));
    if (cache != null) {
      try {
        cache.put(json.writeValueAsString(result));
      } catch (RuntimeException failure) {
        warn(failure);
      }
    }
    return result;
  }

  void evict() {
    if (cache == null) return;
    try {
      cache.evict();
    } catch (RuntimeException failure) {
      warn(failure);
    }
  }

  private synchronized void warn(RuntimeException failure) {
    long now = System.currentTimeMillis();
    if (now - lastWarning >= 30000) {
      log.warn("Redis campaign public cache unavailable: {}", failure.toString());
      lastWarning = now;
    }
  }
}
