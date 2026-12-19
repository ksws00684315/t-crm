package com.tcrm.admin.system.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.tcrm.admin.shared.PageResult;
import com.tcrm.admin.shared.TenantScope;
import com.tcrm.admin.system.mapper.SysOperLogMapper;
import com.tcrm.admin.system.mapper.SysUserMapper;
import com.tcrm.admin.system.model.SysOperLogDO;
import com.tcrm.admin.system.model.SysUserDO;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class OperLogService {
  private final SysOperLogMapper logs;
  private final SysUserMapper users;
  private final ObjectMapper json;

  public OperLogService(SysOperLogMapper logs, SysUserMapper users, ObjectMapper json) {
    this.logs = logs;
    this.users = users;
    this.json = json;
  }

  public PageResult<OperLogDTO> page(OperLogQuery query, boolean platformAdmin) {
    if (platformAdmin) {
      return TenantScope.callSystem(
          "read platform system configuration audit records", () -> pageInScope(query, true));
    }
    return pageInScope(query, false);
  }

  private PageResult<OperLogDTO> pageInScope(OperLogQuery query, boolean platformScope) {
    var wrapper = new LambdaQueryWrapper<SysOperLogDO>();
    if (platformScope) {
      wrapper
          .isNull(SysOperLogDO::getTenantId)
          .eq(SysOperLogDO::getModule, "Platform")
          .likeRight(SysOperLogDO::getRequestUri, "/admin-api/platform/system-configs/");
    }
    if (hasText(query.module())) {
      wrapper.eq(SysOperLogDO::getModule, query.module().strip());
    }
    if (hasText(query.keyword())) {
      String keyword = query.keyword().strip();
      if (keyword.matches("[a-fA-F0-9]{32}")) {
        wrapper.eq(SysOperLogDO::getTraceId, keyword.toLowerCase(java.util.Locale.ROOT));
      } else {
        wrapper.and(
            nested ->
                nested
                    .like(SysOperLogDO::getAction, keyword)
                    .or()
                    .like(SysOperLogDO::getRequestParams, keyword));
      }
    }
    if (hasText(query.operator())) {
      String operator = query.operator().strip();
      List<Long> userIds =
          users
              .selectList(
                  new LambdaQueryWrapper<SysUserDO>()
                      .select(SysUserDO::getId, SysUserDO::getUsername, SysUserDO::getNickname)
                      .and(
                          nested ->
                              nested
                                  .eq(SysUserDO::getUsername, operator)
                                  .or()
                                  .eq(SysUserDO::getNickname, operator)))
              .stream()
              .map(SysUserDO::getId)
              .toList();
      wrapper.and(
          nested -> {
            nested.eq(SysOperLogDO::getUsername, operator);
            if (!userIds.isEmpty()) {
              nested.or().in(SysOperLogDO::getUserId, userIds);
            }
          });
    }
    wrapper
        .ge(query.from() != null, SysOperLogDO::getOperTime, query.from())
        .le(query.to() != null, SysOperLogDO::getOperTime, query.to())
        .orderByDesc(SysOperLogDO::getOperTime, SysOperLogDO::getId);
    var result = logs.selectPage(new Page<>(query.page(), query.size()), wrapper);
    Map<Long, String> names = operatorNames(result.getRecords());
    return new PageResult<>(
        result.getRecords().stream().map(row -> toDto(row, names)).toList(),
        result.getTotal(),
        query.page(),
        query.size());
  }

  private Map<Long, String> operatorNames(List<SysOperLogDO> rows) {
    List<Long> ids =
        rows.stream().map(SysOperLogDO::getUserId).filter(Objects::nonNull).distinct().toList();
    if (ids.isEmpty()) {
      return Map.of();
    }
    Map<Long, String> result = new HashMap<>();
    for (SysUserDO user :
        users.selectList(
            new LambdaQueryWrapper<SysUserDO>()
                .select(SysUserDO::getId, SysUserDO::getUsername, SysUserDO::getNickname)
                .in(SysUserDO::getId, ids))) {
      result.put(
          user.getId(), hasText(user.getNickname()) ? user.getNickname() : user.getUsername());
    }
    return result;
  }

  private OperLogDTO toDto(SysOperLogDO row, Map<Long, String> names) {
    String summary = summary(row);
    String operatorName = row.getUserId() == null ? null : names.get(row.getUserId());
    if (!hasText(operatorName)) {
      operatorName = row.getUsername();
      if (operatorName != null && operatorName.contains("@")) {
        operatorName = "[REDACTED]";
      }
    }
    return new OperLogDTO(
        row.getId(),
        row.getModule(),
        row.getAction(),
        operatorName,
        row.getMethod(),
        row.getRequestUri(),
        summary,
        "SUCCESS".equalsIgnoreCase(row.getResult()),
        row.getOperTime(),
        row.getIp(),
        row.getUserId(),
        row.getTraceId(),
        row.getCostMs());
  }

  private String summary(SysOperLogDO row) {
    if (hasText(row.getRequestParams())) {
      try {
        JsonNode node = json.readTree(row.getRequestParams());
        JsonNode summary = node.get("summary");
        if (summary != null && summary.isTextual() && hasText(summary.asText())) {
          return summary.asText();
        }
      } catch (Exception ignored) {
        // Existing audit records may contain non-JSON summaries.
        return actionSummary(row.getAction());
      }
    }
    return actionSummary(row.getAction());
  }

  /**
   * When requestParams has no explicit Chinese summary, return the action code so the admin UI can
   * resolve zh/en copy from its locale packs (L-094). Do not hard-code Chinese.
   */
  private String actionSummary(String action) {
    return hasText(action) ? action : "OTHER";
  }

  private static boolean hasText(String value) {
    return value != null && !value.isBlank();
  }
}
