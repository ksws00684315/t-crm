package com.tcrm.admin.product.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tcrm.admin.AdminMvcSupport;
import com.tcrm.admin.product.service.ProductSyncQueryService;
import com.tcrm.admin.product.service.ProductSyncService;
import com.tcrm.admin.product.service.SyncTaskItemView;
import com.tcrm.admin.product.service.SyncTaskView;
import com.tcrm.admin.security.api.CurrentUserContext;
import com.tcrm.admin.security.api.DataScope;
import com.tcrm.admin.security.api.Role;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import com.tcrm.admin.shared.PageResult;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Sync endpoints of design §6.2: permission, 404 of another company's task, 202 and the decision.
 */
class ProductSyncControllerTest {
  private static final String BASE = "/admin-api/product";
  private final ProductSyncService sync = mock(ProductSyncService.class);
  private final ProductSyncQueryService queries = mock(ProductSyncQueryService.class);
  private final CurrentUserContext current = mock(CurrentUserContext.class);
  private MockMvc mvc;

  @BeforeEach
  void setup() {
    mvc = AdminMvcSupport.build(current, new ProductSyncController(sync, queries));
  }

  private String as(Set<String> permissions) {
    return AdminMvcSupport.actAs(current, 1L, Role.STAFF, DataScope.ALL, permissions);
  }

  @Test
  void shouldListTasks_whenStaffHasProductView() throws Exception {
    when(queries.tasks(7L, 1, 20)).thenReturn(new PageResult<>(List.of(task()), 1, 1, 20));

    mvc.perform(
            get(BASE + "/products/7/sync-tasks")
                .header(AdminMvcSupport.TOKEN_HEADER, as(Set.of("product:view"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.items[0].status").value("conflict"))
        .andExpect(jsonPath("$.data.items[0].triggerType").value("SYSTEM_EDIT"));
  }

  @Test
  void shouldReturn404_whenTheTaskIsNotInTheCompany() throws Exception {
    when(queries.task(9L)).thenThrow(new BusinessException(ErrorCode.COMMON_NOT_FOUND));

    mvc.perform(
            get(BASE + "/sync-tasks/9")
                .header(AdminMvcSupport.TOKEN_HEADER, as(Set.of("product:view"))))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.errorCode").value("COMMON_NOT_FOUND"));
  }

  @Test
  void shouldShowTheConflictComparison_whenTheTaskIsInConflict() throws Exception {
    when(queries.task(9L)).thenReturn(detail());

    mvc.perform(
            get(BASE + "/sync-tasks/9")
                .header(AdminMvcSupport.TOKEN_HEADER, as(Set.of("product:view"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.totalCount").value(2))
        .andExpect(jsonPath("$.data.conflict.system.name").value("系统名"))
        .andExpect(jsonPath("$.data.conflict.weidian.name").value("微店名"));
  }

  @Test
  void shouldListItems_andRejectUnknownStatus() throws Exception {
    when(queries.items(eq(9L), eq("failed"), anyInt(), anyInt()))
        .thenReturn(new PageResult<>(List.of(item()), 1, 1, 20));

    mvc.perform(
            get(BASE + "/sync-tasks/9/items")
                .param("status", "failed")
                .header(AdminMvcSupport.TOKEN_HEADER, as(Set.of("product:view"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.items[0].targetType").value("COPY"))
        .andExpect(jsonPath("$.data.items[0].kolCode").value("KOL-001"));

    mvc.perform(
            get(BASE + "/sync-tasks/9/items")
                .param("status", "done")
                .header(AdminMvcSupport.TOKEN_HEADER, as(Set.of("product:view"))))
        .andExpect(status().isBadRequest());
  }

  @Test
  void shouldReturn403_whenStaffLacksProductEdit() throws Exception {
    String token = as(Set.of("product:view"));

    mvc.perform(post(BASE + "/sync-tasks/9/retries").header(AdminMvcSupport.TOKEN_HEADER, token))
        .andExpect(status().isForbidden());
    mvc.perform(post(BASE + "/products/7/syncs").header(AdminMvcSupport.TOKEN_HEADER, token))
        .andExpect(status().isForbidden());
    mvc.perform(
            post(BASE + "/products/7/sync-conflict/resolutions")
                .header(AdminMvcSupport.TOKEN_HEADER, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"SYSTEM\"}"))
        .andExpect(status().isForbidden());
    verifyNoInteractions(sync);
  }

  @Test
  void shouldAcceptRetryAndManualSync_whenStaffHasProductEdit() throws Exception {
    String token = as(Set.of("product:edit"));

    mvc.perform(post(BASE + "/sync-tasks/9/retries").header(AdminMvcSupport.TOKEN_HEADER, token))
        .andExpect(status().isAccepted());
    mvc.perform(post(BASE + "/products/7/syncs").header(AdminMvcSupport.TOKEN_HEADER, token))
        .andExpect(status().isAccepted());

    verify(sync).retry(9L);
    verify(sync).manualSync(7L);
  }

  @Test
  void shouldResolveWithTheDecision_andRejectAnUnknownOne() throws Exception {
    String token = as(Set.of("product:edit"));

    mvc.perform(
            post(BASE + "/products/7/sync-conflict/resolutions")
                .header(AdminMvcSupport.TOKEN_HEADER, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"WEIDIAN\"}"))
        .andExpect(status().isOk());
    verify(sync).resolveConflict(7L, "WEIDIAN");

    mvc.perform(
            post(BASE + "/products/7/sync-conflict/resolutions")
                .header(AdminMvcSupport.TOKEN_HEADER, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"BOTH\"}"))
        .andExpect(status().isBadRequest());
    verify(sync, org.mockito.Mockito.times(1)).resolveConflict(anyLong(), any());
  }

  @Test
  void shouldReturn409_whenTheProductIsNotInConflict() throws Exception {
    org.mockito.Mockito.doThrow(new BusinessException(ErrorCode.PRODUCT_SYNC_NOT_IN_CONFLICT))
        .when(sync)
        .resolveConflict(7L, "SYSTEM");

    mvc.perform(
            post(BASE + "/products/7/sync-conflict/resolutions")
                .header(AdminMvcSupport.TOKEN_HEADER, as(Set.of("product:edit")))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"SYSTEM\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.errorCode").value("PRODUCT_SYNC_NOT_IN_CONFLICT"));
  }

  private static SyncTaskView task() {
    return new SyncTaskView(
        9L,
        7L,
        "SYSTEM_EDIT",
        5L,
        "conflict",
        2,
        0,
        0,
        2,
        Instant.parse("2026-12-11T08:31:00Z"),
        Instant.parse("2026-12-11T08:31:01Z"),
        Instant.parse("2026-12-11T08:31:20Z"),
        "检测到双向冲突，等待运营处理");
  }

  private static SyncTaskView.Detail detail() {
    return new SyncTaskView.Detail(
        task(),
        new SyncTaskView.Conflict(
            new SyncTaskView.Side("系统名", List.of("https://a"), "20.00", 1, 1, List.of()),
            new SyncTaskView.Side("微店名", List.of("https://a"), "20.00", 1, 1, List.of())));
  }

  private static SyncTaskItemView item() {
    return new SyncTaskItemView(
        1001L,
        "COPY",
        21L,
        "KOL-001",
        "Creator",
        4L,
        "复制二店",
        "7001",
        "failed",
        3,
        "微店接口调用失败",
        null,
        Instant.parse("2026-12-11T08:31:05Z"),
        Instant.parse("2026-12-11T08:40:00Z"));
  }
}
