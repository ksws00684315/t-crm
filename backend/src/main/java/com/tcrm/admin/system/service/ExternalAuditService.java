package com.tcrm.admin.system.service;

import com.tcrm.admin.security.api.CurrentUserContext;
import com.tcrm.admin.shared.AuditSanitizer;
import com.tcrm.admin.shared.TenantScope;
import com.tcrm.admin.system.api.ExternalAuditApi;
import com.tcrm.admin.system.mapper.SysOperLogMapper;
import com.tcrm.admin.system.model.SysOperLogDO;
import java.time.Instant;
import org.springframework.stereotype.Service;

@Service
public class ExternalAuditService implements ExternalAuditApi {
  private final SysOperLogMapper logs;
  private final CurrentUserContext current;

  public ExternalAuditService(SysOperLogMapper logs, CurrentUserContext current) {
    this.logs = logs;
    this.current = current;
  }

  @Override
  public void recordTenantOperation(
      long tenantId,
      long userId,
      String module,
      String action,
      String requestUri,
      String safeParams) {
    recordTenantWriteOperation(tenantId, userId, module, action, "GET", requestUri, safeParams);
  }

  @Override
  public void recordTenantWriteOperation(
      long tenantId,
      long userId,
      String module,
      String action,
      String method,
      String requestUri,
      String safeParams) {
    var actor = current.account(userId);
    SysOperLogDO row = SysOperLogDO.forRequest();
    row.setUserId(userId);
    row.setUsername(actor == null ? null : actor.username());
    row.setTenantId(tenantId);
    row.setModule(module);
    row.setAction(action);
    row.setMethod(method);
    row.setRequestUri(requestUri);
    row.setRequestParams(safeParams);
    row.setResult("SUCCESS");
    row.setCostMs(com.tcrm.admin.shared.RequestTraceFilter.elapsedMillis());
    row.setOperTime(Instant.now());
    TenantScope.runSystem("append company audit with explicit tenant", () -> logs.insert(row));
  }

  @Override
  public void recordKolOperation(
      long tenantId,
      long kolId,
      String module,
      String action,
      String requestUri,
      String ip,
      String safeParams) {
    SysOperLogDO row = SysOperLogDO.forRequest();
    row.setUsername("KOL#" + kolId);
    row.setTenantId(tenantId);
    row.setModule(module);
    row.setAction(action);
    var attributes =
        org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
    row.setMethod(
        attributes
                instanceof org.springframework.web.context.request.ServletRequestAttributes servlet
            ? servlet.getRequest().getMethod()
            : "SYSTEM");
    row.setRequestUri(requestUri);
    row.setRequestParams(safeParams);
    row.setIp(AuditSanitizer.truncate(ip, 45));
    row.setResult("SUCCESS");
    row.setCostMs(com.tcrm.admin.shared.RequestTraceFilter.elapsedMillis());
    row.setOperTime(Instant.now());
    TenantScope.runSystem(
        "append KOL self-service audit with explicit tenant", () -> logs.insert(row));
  }
}
