package com.tcrm.admin.kol.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.tcrm.admin.kol.mapper.KolMapper;
import com.tcrm.admin.kol.mapper.KolPlatformMapper;
import com.tcrm.admin.kol.mapper.KolPromotionRecordMapper;
import com.tcrm.admin.kol.model.KolDO;
import com.tcrm.admin.kol.model.KolPlatformDO;
import com.tcrm.admin.kol.model.KolPromotionRecordDO;
import com.tcrm.admin.kol.model.RelationStatus;
import com.tcrm.admin.kol.model.ReviewStatus;
import com.tcrm.admin.kol.service.KolPromotionService.PlatformInput;
import com.tcrm.admin.kol.service.KolPromotionService.PromotionConfigCommand;
import com.tcrm.admin.kol.service.KolPromotionService.ReviewCommand;
import com.tcrm.admin.security.api.AccountDTO;
import com.tcrm.admin.security.api.CurrentUserContext;
import com.tcrm.admin.security.api.DataScope;
import com.tcrm.admin.security.api.Role;
import com.tcrm.admin.shared.AuditSanitizer;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import com.tcrm.admin.shared.TestTransactions;
import com.tcrm.admin.system.api.BdUserApi;
import com.tcrm.admin.system.api.ExternalAuditApi;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

class KolPromotionServiceTest {
  private final KolMapper kols = mock(KolMapper.class);
  private final KolPlatformMapper platforms = mock(KolPlatformMapper.class);
  private final KolPromotionRecordMapper records = mock(KolPromotionRecordMapper.class);
  private final LinkTemplateService templates = mock(LinkTemplateService.class);
  private final BdUserApi bdUsers = mock(BdUserApi.class);
  private final CurrentUserContext current = mock(CurrentUserContext.class);
  private final ExternalAuditApi audit = mock(ExternalAuditApi.class);
  private final AuditSanitizer sanitizer = mock(AuditSanitizer.class);
  private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
  private KolPromotionService service;

  @org.junit.jupiter.api.BeforeAll
  static void metadata() {
    com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
        new org.apache.ibatis.builder.MapperBuilderAssistant(
            new com.baomidou.mybatisplus.core.MybatisConfiguration(), ""),
        KolPromotionRecordDO.class);
    com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
        new org.apache.ibatis.builder.MapperBuilderAssistant(
            new com.baomidou.mybatisplus.core.MybatisConfiguration(), ""),
        KolDO.class);
  }

  @BeforeEach
  void setUp() {
    service =
        new KolPromotionService(
            kols,
            platforms,
            records,
            templates,
            bdUsers,
            current,
            TestTransactions.template(),
            audit,
            sanitizer,
            events);
    when(current.user()).thenReturn(admin());
    when(sanitizer.sanitize(any())).thenReturn("{}");
  }

  @Test
  @SuppressWarnings("unchecked")
  void pageRecords_rateOnlyFiltersInQuery_soTotalCountsRateChangesOnly() {
    when(kols.selectById(1L)).thenReturn(baseKol());
    var captor =
        org.mockito.ArgumentCaptor.forClass(
            com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class);
    var page =
        new com.baomidou.mybatisplus.extension.plugins.pagination.Page<KolPromotionRecordDO>(1, 10);
    page.setTotal(3);
    page.setRecords(List.of());
    when(records.selectPage(any(), captor.capture())).thenReturn(page);

    var result = service.pageRecords(1L, 1, 10, true);

    assertThat(result.total()).isEqualTo(3);
    String sql = captor.getValue().getSqlSegment();
    assertThat(sql)
        .contains("change_type")
        .contains("before_json->'defaultRate' IS DISTINCT FROM after_json->'defaultRate'");
  }

  @Test
  @SuppressWarnings("unchecked")
  void pageRecords_withoutRateOnly_keepsAllRecordTypes() {
    when(kols.selectById(1L)).thenReturn(baseKol());
    var captor =
        org.mockito.ArgumentCaptor.forClass(
            com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class);
    var page =
        new com.baomidou.mybatisplus.extension.plugins.pagination.Page<KolPromotionRecordDO>(1, 10);
    page.setRecords(List.of());
    when(records.selectPage(any(), captor.capture())).thenReturn(page);

    service.pageRecords(1L, 1, 10, false);

    assertThat(captor.getValue().getSqlSegment()).doesNotContain("defaultRate");
  }

  @Test
  void updateConfig_requiresReviewApproved() {
    KolDO kol = baseKol();
    kol.setReviewStatus(ReviewStatus.PENDING.name());
    when(kols.selectById(1L)).thenReturn(kol);
    assertThatThrownBy(
            () ->
                service.updateConfig(
                    1L,
                    new PromotionConfigCommand(
                        "0.1",
                        List.of(new PlatformInput(7L, "https://example.com/a")),
                        "INV",
                        "https://docs.google.com/s",
                        7L,
                        null)))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.KOL_REVIEW_REQUIRED);
  }

  @Test
  void review_rejectsWhenAlreadyApproved() {
    KolDO kol = baseKol();
    kol.setReviewStatus(ReviewStatus.APPROVED.name());
    when(kols.selectById(1L)).thenReturn(kol);
    assertThatThrownBy(
            () ->
                service.review(
                    1L,
                    new ReviewCommand(
                        "Alice", null, null, null, null, null, null, null, null, null, null, null,
                        null)))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.KOL_REVIEW_ALREADY_DONE);
  }

  @Test
  @SuppressWarnings("unchecked")
  void review_savesBusinessAccountsPerCreator() {
    KolDO pending = baseKol();
    pending.setReviewStatus(ReviewStatus.PENDING.name());
    KolDO after = baseKol();
    after.setReviewStatus(ReviewStatus.APPROVED.name());
    after.setBdDiscord("bd6#0002");
    after.setBdWhatsapp("+8613800000000");
    when(kols.selectById(1L)).thenReturn(pending, after);
    when(kols.update(isNull(), any())).thenReturn(1);

    service.review(
        1L,
        new ReviewCommand(
            "Alice",
            null,
            null,
            "TikTok",
            "alice",
            null,
            null,
            null,
            "bd6#0002",
            "+8613800000000",
            null,
            null,
            "https://example.test/alice"));

    org.mockito.ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.Wrapper<KolDO>> update =
        org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
    verify(kols).update(isNull(), update.capture());
    var sqlSet =
        ((com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<KolDO>)
                update.getValue())
            .getSqlSet();
    assertThat(sqlSet)
        .contains("bd_discord=", "bd_whatsapp=", "review_status=")
        .doesNotContain("bd_user_id", "email=");
    // Pin the value-to-column mapping: swapping the two set() calls must fail this test.
    var namedParams =
        ((com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) update.getValue())
            .getParamNameValuePairs();
    assertThat(namedParams.values().toString()).contains("https://example.test/alice");
    var discord =
        java.util.regex.Pattern.compile("bd_discord=#\\{ew\\.paramNameValuePairs\\.(\\w+)}")
            .matcher(sqlSet);
    assertThat(discord.find()).isTrue();
    assertThat(namedParams.get(discord.group(1))).isEqualTo("bd6#0002");
    var whatsapp =
        java.util.regex.Pattern.compile("bd_whatsapp=#\\{ew\\.paramNameValuePairs\\.(\\w+)}")
            .matcher(sqlSet);
    assertThat(whatsapp.find()).isTrue();
    assertThat(namedParams.get(whatsapp.group(1))).isEqualTo("+8613800000000");
    var record = org.mockito.ArgumentCaptor.forClass(KolPromotionRecordDO.class);
    verify(records).insert(record.capture());
    assertThat(record.getValue().getAfterJson()).contains("bdDiscord");
  }

  @Test
  void usesExistingAddressBeforePlatformAddressWhenHiddenInputIsEmpty() {
    KolPlatformDO existing = new KolPlatformDO();
    existing.setLinkTemplateId(7L);
    existing.setAddress("https://old.example/item/{PRODUCT_ID}");
    when(platforms.selectList(any())).thenReturn(List.of(existing));
    when(templates.usableTemplate(7L))
        .thenReturn(
            new LinkTemplateDTO(
                7L,
                "kakobuy",
                "KakoBuy",
                "https://new.example/item/{PRODUCT_ID}",
                "WEIDIAN",
                0,
                1,
                null));

    assertThat(service.normalizePlatforms(1L, List.of(new PlatformInput(7L, null))))
        .containsExactly(new PlatformInput(7L, "https://old.example/item/{PRODUCT_ID}"));
  }

  @Test
  void usesMaintainedPlatformAddressForNewCreator() {
    when(platforms.selectList(any())).thenReturn(List.of());
    when(templates.usableTemplate(7L))
        .thenReturn(
            new LinkTemplateDTO(
                7L,
                "kakobuy",
                "KakoBuy",
                "https://new.example/item/{PRODUCT_ID}",
                "WEIDIAN",
                0,
                1,
                null));

    assertThat(service.normalizePlatforms(1L, List.of(new PlatformInput(7L, null))))
        .containsExactly(new PlatformInput(7L, "https://new.example/item/{PRODUCT_ID}"));
  }

  @Test
  void fallsBackToTemplateUrlWhenStoredPlatformAddressIsNull() {
    KolPlatformDO existing = new KolPlatformDO();
    existing.setLinkTemplateId(7L);
    existing.setAddress(null);
    when(platforms.selectList(any())).thenReturn(List.of(existing));
    when(templates.usableTemplate(7L))
        .thenReturn(
            new LinkTemplateDTO(
                7L,
                "kakobuy",
                "KakoBuy",
                "https://template.example/item/{PRODUCT_ID}",
                "WEIDIAN",
                0,
                1,
                null));

    assertThat(service.normalizePlatforms(1L, List.of(new PlatformInput(7L, null))))
        .containsExactly(new PlatformInput(7L, "https://template.example/item/{PRODUCT_ID}"));
  }

  private static KolDO baseKol() {
    KolDO kol = new KolDO();
    kol.setId(1L);
    kol.setBdUserId(9L);
    kol.setName("K");
    kol.setEmail("k@example.com");
    kol.setRelationStatus(RelationStatus.PENDING_PROMOTION.name());
    return kol;
  }

  private static AccountDTO admin() {
    return new AccountDTO(
        9L,
        "admin",
        null,
        "Admin",
        null,
        Role.SUPER_ADMIN,
        DataScope.ALL,
        1,
        null,
        null,
        0,
        1L,
        "T",
        true);
  }
}
