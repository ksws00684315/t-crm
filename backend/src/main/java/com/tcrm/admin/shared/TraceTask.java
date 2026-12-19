package com.tcrm.admin.shared;

import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.core.task.TaskDecorator;
import org.springframework.stereotype.Component;

/** Propagates the trace only. Company and login scope must be established by each worker. */
@Component
public class TraceTask implements TaskDecorator {
  @Override
  public Runnable decorate(Runnable task) {
    return capture(task);
  }

  public static Runnable capture(Runnable task) {
    String incoming = MDC.get("traceId");
    return () -> {
      String previous = MDC.get("traceId");
      MDC.put(
          "traceId", incoming == null ? UUID.randomUUID().toString().replace("-", "") : incoming);
      try {
        task.run();
      } finally {
        if (previous == null) {
          MDC.remove("traceId");
        } else {
          MDC.put("traceId", previous);
        }
      }
    };
  }
}
