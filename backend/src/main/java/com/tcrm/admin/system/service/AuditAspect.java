package com.tcrm.admin.system.service;

import com.tcrm.admin.security.api.AccountStore;
import com.tcrm.admin.security.api.CurrentUserContext;
import com.tcrm.admin.security.api.LoginSubject;
import com.tcrm.admin.shared.AuditLog;
import com.tcrm.admin.shared.AuditSanitizer;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ClientIpResolver;
import com.tcrm.admin.system.model.SysOperLogDO;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.multipart.MultipartFile;

@Aspect
@Component
public class AuditAspect {
  private static final Logger LOG = LoggerFactory.getLogger(AuditAspect.class);
  private final AuditWriter writer;
  private final AuditSanitizer sanitizer;
  private final CurrentUserContext current;
  private final ClientIpResolver clientIps;
  private final AccountStore accounts;

  public AuditAspect(
      AuditWriter writer,
      AuditSanitizer sanitizer,
      CurrentUserContext current,
      ClientIpResolver clientIps,
      AccountStore accounts) {
    this.writer = writer;
    this.sanitizer = sanitizer;
    this.current = current;
    this.clientIps = clientIps;
    this.accounts = accounts;
  }

  @Around("@annotation(annotation)")
  public Object audit(ProceedingJoinPoint point, AuditLog annotation) throws Throwable {
    long start = System.nanoTime();
    SysOperLogDO event = SysOperLogDO.forRequest();
    event.setModule(annotation.module());
    event.setAction(annotation.action());
    event.setOperTime(Instant.now());
    HttpServletRequest request =
        ((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes()).getRequest();
    event.setMethod(request.getMethod());
    event.setRequestUri(AuditSanitizer.truncate(request.getRequestURI(), 512));
    event.setIp(AuditSanitizer.truncate(clientIps.resolve(request), 45));
    event.setRequestParams(sanitizer.sanitize(Map.of("arguments", loggableArguments(point))));
    captureActor(event);
    for (Object arg : point.getArgs()) {
      if (arg instanceof LoginSubject login) {
        event.setUsername(login.username());
      }
    }
    try {
      Object result = point.proceed();
      event.setResult("SUCCESS");
      captureActor(event);
      return result;
    } catch (Throwable e) {
      event.setResult("FAILURE");
      event.setErrorMsg(
          e instanceof BusinessException failure
              ? failure.getErrorCode().message()
              : e.getClass().getSimpleName());
      throw e;
    } finally {
      event.setCostMs((System.nanoTime() - start) / 1_000_000);
      attributeCompany(event);
      try {
        writer.write(event);
      } catch (RuntimeException e) {
        LOG.error("Audit submission failed type={}", e.getClass().getSimpleName());
      }
    }
  }

  /**
   * Servlet request and response objects are not request data and must never be serialized;
   * uploaded files are skipped too, since serializing them would read and log file content.
   */
  private static Object[] loggableArguments(ProceedingJoinPoint point) {
    return Arrays.stream(point.getArgs())
        .filter(
            arg ->
                !(arg instanceof ServletRequest)
                    && !(arg instanceof ServletResponse)
                    && !(arg instanceof MultipartFile)
                    && !(arg instanceof String))
        .toArray();
  }

  private void captureActor(SysOperLogDO event) {
    try {
      var actor = current.user();
      event.setUserId(actor.id());
      event.setUsername(actor.username());
      // Null for a platform administrator. Do not replace that with a lookup.
      event.setTenantId(actor.tenantId());
    } catch (RuntimeException e) {
      // Anonymous login keeps its submitted username; logout retains its previously captured actor.
      return;
    }
  }

  /**
   * A failed login has no user id. The company is the one that owns the submitted username, even
   * when the password is wrong or the company is disabled. Unknown names stay unscoped.
   */
  private void attributeCompany(SysOperLogDO event) {
    if (event.getUserId() != null || event.getUsername() == null) {
      return;
    }
    var account = accounts.getByUsername(event.getUsername());
    if (account != null) {
      event.setTenantId(account.tenantId());
    }
  }
}
