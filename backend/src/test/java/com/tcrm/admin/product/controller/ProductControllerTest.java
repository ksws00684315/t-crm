package com.tcrm.admin.product.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tcrm.admin.AdminMvcSupport;
import com.tcrm.admin.product.service.EditProductCommand;
import com.tcrm.admin.product.service.ProductDTO;
import com.tcrm.admin.product.service.ProductService;
import com.tcrm.admin.product.service.ProductSkuDTO;
import com.tcrm.admin.product.service.ProductSyncService;
import com.tcrm.admin.security.api.CurrentUserContext;
import com.tcrm.admin.security.api.DataScope;
import com.tcrm.admin.security.api.Role;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import com.tcrm.admin.shared.PageResult;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

class ProductControllerTest {
  private static final String BASE = "/admin-api/product/products";
  private final ProductService products = mock(ProductService.class);
  private final ProductSyncService sync = mock(ProductSyncService.class);
  private final CurrentUserContext current = mock(CurrentUserContext.class);
  private MockMvc mvc;

  @BeforeEach
  void setup() {
    mvc = AdminMvcSupport.build(current, new ProductController(products, sync));
  }

  private String as(Role role, DataScope scope) {
    return AdminMvcSupport.actAs(current, 1L, role, scope);
  }

  private static ProductDTO sample() {
    return new ProductDTO(
        1L,
        "P000001",
        2L,
        "店",
        "100",
        "2001",
        "鞋",
        "类",
        "https://a.com/x.png",
        List.of("https://a.com/x.png"),
        new BigDecimal("12.50"),
        "CNY",
        new BigDecimal("0.1550"),
        1,
        5,
        3L,
        true,
        "SYNCED",
        2,
        0,
        null,
        Instant.parse("2026-01-01T00:00:00Z"),
        null,
        List.of(
            new ProductSkuDTO(
                11L, List.of(new ProductSkuDTO.AttrValue("颜色", "黑色")), "12.50", 5, null, null)),
        Instant.parse("2026-01-01T00:00:00Z"),
        Instant.parse("2026-01-01T00:00:00Z"),
        0L,
        1,
        5L,
        new BigDecimal("0.01"),
        new BigDecimal("100.00"));
  }

  @ParameterizedTest
  @CsvSource({"SUPER_ADMIN, ALL", "STAFF, ALL", "STAFF, OWN"})
  void shouldList_whenAnyRoleReads(Role role, DataScope scope) throws Exception {
    when(products.page(any())).thenReturn(new PageResult<>(List.of(sample()), 1, 1, 20));
    mvc.perform(get(BASE).header(AdminMvcSupport.TOKEN_HEADER, as(role, scope)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.items[0].price").value("12.50"))
        .andExpect(jsonPath("$.data.items[0].priceCurrency").value("CNY"))
        .andExpect(jsonPath("$.data.items[0].rate").value("0.1550"))
        .andExpect(jsonPath("$.data.items[0].minPrice").value("0.01"))
        .andExpect(jsonPath("$.data.items[0].maxPrice").value("100.00"));
  }

  @Test
  void shouldListWithoutPriceRange_whenProductHasNoModels() throws Exception {
    ProductDTO single =
        new ProductDTO(
            1L,
            "P000001",
            2L,
            "店",
            "100",
            "2001",
            "鞋",
            "类",
            "https://a.com/x.png",
            List.of("https://a.com/x.png"),
            new BigDecimal("12.50"),
            "CNY",
            new BigDecimal("0.1550"),
            1,
            5,
            3L,
            true,
            "SYNCED",
            2,
            0,
            null,
            Instant.parse("2026-01-01T00:00:00Z"),
            null,
            List.of(),
            Instant.parse("2026-01-01T00:00:00Z"),
            Instant.parse("2026-01-01T00:00:00Z"),
            0L,
            0,
            5L,
            null,
            null);
    when(products.page(any())).thenReturn(new PageResult<>(List.of(single), 1, 1, 20));
    mvc.perform(get(BASE).header(AdminMvcSupport.TOKEN_HEADER, as(Role.STAFF, DataScope.ALL)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.items[0].price").value("12.50"))
        .andExpect(jsonPath("$.data.items[0].minPrice").isEmpty())
        .andExpect(jsonPath("$.data.items[0].maxPrice").isEmpty());
  }

  @Test
  void shouldReturnDetailWithSyncFields_whenRead() throws Exception {
    when(products.get(1L)).thenReturn(sample());
    mvc.perform(
            get(BASE + "/1").header(AdminMvcSupport.TOKEN_HEADER, as(Role.STAFF, DataScope.ALL)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.syncStatus").value("SYNCED"))
        .andExpect(jsonPath("$.data.remoteLoaded").value(true))
        .andExpect(jsonPath("$.data.skus[0].attrValues[0].attrTitle").value("颜色"));
  }

  @Test
  void shouldReturnFailureStatusAndReason_whenRefreshReadsIncompleteModels() throws Exception {
    String reason = "微店当前未返回商品属性定义（attrList），无法读取型号属性。";
    ProductDTO failed =
        new ProductDTO(
            1L,
            "P000001",
            2L,
            "店",
            "100",
            "2001",
            "鞋",
            "类",
            "https://a.com/x.png",
            List.of("https://a.com/x.png"),
            new BigDecimal("12.50"),
            "CNY",
            new BigDecimal("0.1550"),
            1,
            null,
            3L,
            false,
            "FAILED",
            0,
            0,
            null,
            null,
            reason,
            List.of(),
            Instant.parse("2026-01-01T00:00:00Z"),
            Instant.parse("2026-01-01T00:00:00Z"),
            0L,
            24,
            120L,
            null,
            null);
    when(sync.refresh(1L)).thenReturn(failed);
    mvc.perform(
            post(BASE + "/1/remote-refreshes")
                .header(
                    AdminMvcSupport.TOKEN_HEADER,
                    AdminMvcSupport.actAs(
                        current, 1L, Role.STAFF, DataScope.OWN, java.util.Set.of("product:edit"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.syncStatus").value("FAILED"))
        .andExpect(jsonPath("$.data.remoteLoaded").value(false))
        .andExpect(jsonPath("$.data.lastError").value(reason));
  }

  @Test
  void shouldExposeSyncFailureReasonInTheList() throws Exception {
    ProductDTO failed =
        new ProductDTO(
            1L,
            "P000001",
            2L,
            "店",
            "100",
            "2001",
            "鞋",
            "类",
            "https://a.com/x.png",
            List.of("https://a.com/x.png"),
            new BigDecimal("12.50"),
            "CNY",
            new BigDecimal("0.1550"),
            1,
            null,
            3L,
            false,
            "FAILED",
            0,
            0,
            null,
            null,
            "微店当前未返回商品属性定义（attrList）",
            List.of(),
            Instant.parse("2026-01-01T00:00:00Z"),
            Instant.parse("2026-01-01T00:00:00Z"),
            0L,
            24,
            120L,
            null,
            null);
    when(products.page(any())).thenReturn(new PageResult<>(List.of(failed), 1, 1, 20));
    mvc.perform(get(BASE).header(AdminMvcSupport.TOKEN_HEADER, as(Role.STAFF, DataScope.ALL)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.items[0].syncStatus").value("FAILED"))
        .andExpect(jsonPath("$.data.items[0].lastError").value("微店当前未返回商品属性定义（attrList）"));
  }

  @Test
  void shouldRefresh_whenStaffOwnHasProductEdit() throws Exception {
    when(sync.refresh(1L)).thenReturn(sample());
    mvc.perform(
            post(BASE + "/1/remote-refreshes")
                .header(
                    AdminMvcSupport.TOKEN_HEADER,
                    AdminMvcSupport.actAs(
                        current, 1L, Role.STAFF, DataScope.OWN, java.util.Set.of("product:edit"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.syncStatus").value("SYNCED"));
    verify(sync).refresh(1L);
  }

  @Test
  void shouldReturn403_whenStaffLacksProductEditForRefresh() throws Exception {
    String token =
        AdminMvcSupport.actAs(
            current, 1L, Role.STAFF, DataScope.ALL, java.util.Set.of("product:view"));
    mvc.perform(post(BASE + "/1/remote-refreshes").header(AdminMvcSupport.TOKEN_HEADER, token))
        .andExpect(status().isForbidden());
    verifyNoInteractions(sync);
  }

  @Test
  void shouldEdit_whenOperatorAll() throws Exception {
    mvc.perform(
            put(BASE + "/1")
                .header(AdminMvcSupport.TOKEN_HEADER, as(Role.STAFF, DataScope.ALL))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"name\":\"鞋\",\"category\":null,\"images\":[\"https://a.com/x.png\"],"
                        + "\"price\":\"12.50\",\"rate\":null,\"expectedRevision\":3}"))
        .andExpect(status().isOk());
    verify(sync).edit(eq(1L), any());
  }

  @Test
  void shouldDeserializeCompleteSkuTargetSet() throws Exception {
    mvc.perform(
            put(BASE + "/1")
                .header(AdminMvcSupport.TOKEN_HEADER, as(Role.STAFF, DataScope.ALL))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"name\":\"鞋\",\"category\":null,\"images\":[\"https://a.com/x.png\"],"
                        + "\"price\":\"12.50\",\"rate\":null,\"expectedRevision\":3,\"skus\":["
                        + "{\"id\":\"11\",\"price\":\"12.50\",\"stock\":2},"
                        + "{\"attrValues\":[{\"attrTitle\":\"颜色\",\"attrValue\":\"蓝色\"}],"
                        + "\"price\":\"13.50\",\"stock\":4}]}"))
        .andExpect(status().isOk());
    ArgumentCaptor<EditProductCommand> command = ArgumentCaptor.forClass(EditProductCommand.class);
    verify(sync).edit(eq(1L), command.capture());
    assertThat(command.getValue().skus()).hasSize(2);
    assertThat(command.getValue().skus().get(0).id()).isEqualTo(11L);
    assertThat(command.getValue().skus().get(0).attrValues()).isNull();
    assertThat(command.getValue().skus().get(1).id()).isNull();
    assertThat(command.getValue().skus().get(1).attrValues())
        .containsExactly(new EditProductCommand.EditAttribute("颜色", "蓝色"));
  }

  @Test
  void shouldMapSkuShapeValidationToBadRequest() throws Exception {
    doThrow(
            new BusinessException(
                ErrorCode.COMMON_VALIDATION_FAILED, "型号行必须且只能包含 id 或 attrValues 之一", null))
        .when(sync)
        .edit(eq(1L), any());
    mvc.perform(
            put(BASE + "/1")
                .header(AdminMvcSupport.TOKEN_HEADER, as(Role.STAFF, DataScope.ALL))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"name\":\"鞋\",\"category\":null,\"images\":[\"https://a.com/x.png\"],"
                        + "\"price\":\"12.50\",\"rate\":null,\"expectedRevision\":3,\"skus\":["
                        + "{\"id\":\"11\",\"attrValues\":[{\"attrTitle\":\"颜色\",\"attrValue\":\"蓝\"}],"
                        + "\"price\":\"12.50\",\"stock\":2},"
                        + "{\"price\":\"13.50\",\"stock\":4}]}"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void shouldTreatEmptyAdjustedOrderAsNull_whenListing() throws Exception {
    when(products.page(any())).thenReturn(new PageResult<>(List.of(), 0, 1, 20));
    mvc.perform(
            get(BASE)
                .param("adjustedOrder", "")
                .header(AdminMvcSupport.TOKEN_HEADER, as(Role.STAFF, DataScope.ALL)))
        .andExpect(status().isOk());
    ArgumentCaptor<com.tcrm.admin.product.service.ProductFilterDTO> captor =
        ArgumentCaptor.forClass(com.tcrm.admin.product.service.ProductFilterDTO.class);
    verify(products).page(captor.capture());
    assertThat(captor.getValue().adjustedOrder()).isNull();
  }

  @Test
  void shouldRejectInvalidAdjustedOrderBeforeQuerying() throws Exception {
    mvc.perform(
            get(BASE)
                .param("adjustedOrder", "ascending")
                .header(AdminMvcSupport.TOKEN_HEADER, as(Role.STAFF, DataScope.ALL)))
        .andExpect(status().isBadRequest());
    verifyNoInteractions(products);
  }

  @Test
  void shouldRejectInvertedSalesRangeBeforeQuerying() throws Exception {
    mvc.perform(
            get(BASE)
                .header(AdminMvcSupport.TOKEN_HEADER, as(Role.STAFF, DataScope.ALL))
                .param("minSales", "10")
                .param("maxSales", "2"))
        .andExpect(status().isBadRequest());
    verifyNoInteractions(products);
  }

  @Test
  void shouldRejectManualProductDeletion() throws Exception {
    String manager =
        AdminMvcSupport.actAs(
            current,
            1L,
            Role.STAFF,
            DataScope.ALL,
            java.util.Set.of("product:edit", "product:status"));
    mvc.perform(delete(BASE + "/1").header(AdminMvcSupport.TOKEN_HEADER, manager))
        .andExpect(status().isMethodNotAllowed());
    verifyNoInteractions(products);
  }

  @Test
  void shouldEditPresentationWithoutRequiringPrice() throws Exception {
    mvc.perform(
            patch(BASE + "/1")
                .header(AdminMvcSupport.TOKEN_HEADER, as(Role.STAFF, DataScope.ALL))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"新标题\",\"imageUrl\":null}"))
        .andExpect(status().isOk());
    verify(products).updatePresentation(1L, "新标题", null);
  }

  @Test
  void shouldRejectPresentationEditWithoutProductEditPermission() throws Exception {
    String token =
        AdminMvcSupport.actAs(
            current, 1L, Role.STAFF, DataScope.ALL, java.util.Set.of("product:view"));
    mvc.perform(
            patch(BASE + "/1")
                .header(AdminMvcSupport.TOKEN_HEADER, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"新标题\",\"imageUrl\":null}"))
        .andExpect(status().isForbidden());
    verifyNoInteractions(products);
  }

  @Test
  void shouldReturn403_whenStaffLacksProductEdit() throws Exception {
    String token =
        AdminMvcSupport.actAs(
            current, 1L, Role.STAFF, DataScope.ALL, java.util.Set.of("product:view"));
    mvc.perform(
            put(BASE + "/1")
                .header(AdminMvcSupport.TOKEN_HEADER, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"name\":\"鞋\",\"images\":[\"https://a.com/x.png\"],"
                        + "\"price\":\"1.00\",\"expectedRevision\":3}"))
        .andExpect(status().isForbidden());
    verifyNoInteractions(sync);
  }

  @Test
  void shouldEdit_whenStaffOwnHasProductEdit() throws Exception {
    mvc.perform(
            put(BASE + "/1")
                .header(
                    AdminMvcSupport.TOKEN_HEADER,
                    AdminMvcSupport.actAs(
                        current, 1L, Role.STAFF, DataScope.OWN, java.util.Set.of("product:edit")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"name\":\"鞋\",\"images\":[\"https://a.com/x.png\"],"
                        + "\"price\":\"1.00\",\"expectedRevision\":3}"))
        .andExpect(status().isOk());
    verify(sync).edit(eq(1L), any());
  }
}
