package com.tcrm.admin.shared;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public class RequestTraceFilter extends OncePerRequestFilter {
  public static long elapsedMillis() {
    if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
            instanceof org.springframework.web.context.request.ServletRequestAttributes a
        && a.getRequest().getAttribute(RequestTraceFilter.class.getName())
            instanceof Long started) {
      return (System.nanoTime() - started) / 1_000_000;
    }
    return 0L;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    request.setAttribute(RequestTraceFilter.class.getName(), System.nanoTime());
    String previous = MDC.get("traceId");
    String traceId = UUID.randomUUID().toString().replace("-", "");
    MDC.put("traceId", traceId);
    response.setHeader("X-Trace-Id", traceId);
    response.setHeader("X-Content-Type-Options", "nosniff");
    response.setHeader("Referrer-Policy", "strict-origin-when-cross-origin");
    try {
      chain.doFilter(request, response);
    } finally {
      String path = String.valueOf(request.getRequestURI());
      if (path.equals("/kol-api/auth/login")
          || path.equals("/kol-api/auth/login/select")
          || path.equals("/kol-api/auth/logout")) {
        org.slf4j.LoggerFactory.getLogger(RequestTraceFilter.class)
            .info(
                "Creator auth path={} status={} durationMs={}",
                path,
                response.getStatus(),
                elapsedMillis());
      }
      if (previous == null) {
        MDC.remove("traceId");
      } else {
        MDC.put("traceId", previous);
      }
    }
  }
}
