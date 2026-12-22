package com.tcrm.admin.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

class TraceTaskTest {
  @Test
  void restoresWorkerContextEvenOnFailure() {
    try {
      MDC.put("traceId", "request");
      Runnable work =
          new TraceTask()
              .decorate(
                  () -> {
                    assertThat(MDC.get("traceId")).isEqualTo("request");
                    throw new IllegalStateException();
                  });
      MDC.put("traceId", "worker");
      assertThatThrownBy(work::run).isInstanceOf(IllegalStateException.class);
      assertThat(MDC.get("traceId")).isEqualTo("worker");
    } finally {
      MDC.remove("traceId");
    }
    TraceTask.capture(() -> assertThat(MDC.get("traceId")).matches("[a-f0-9]{32}")).run();
    assertThat(MDC.get("traceId")).isNull();
  }
}
