package com.tcrm.admin.integration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.tcrm.admin.integration.mapper.WeidianPushInboxMapper;
import com.tcrm.admin.integration.model.WeidianPushInboxDO;
import com.tcrm.admin.product.api.ShopAccessApi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import tools.jackson.databind.json.JsonMapper;

class WeidianPushInboxServiceTest {
  private static final String PUSH_SECRET = "PAYLOAD_SECRET_MUST_NOT_BE_LOGGED";

  private final WeidianPushInboxMapper inboxes = mock(WeidianPushInboxMapper.class);
  private final ShopAccessApi shops = mock(ShopAccessApi.class);
  private final JsonMapper json = JsonMapper.builder().build();
  private final Logger logger = (Logger) LoggerFactory.getLogger(WeidianPushInboxService.class);
  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
  private WeidianPushInboxService service;

  @BeforeEach
  void setUp() {
    service = new WeidianPushInboxService(inboxes, shops, json);
    logs.start();
    logger.addAppender(logs);
  }

  @AfterEach
  void tearDown() {
    logger.detachAppender(logs);
  }

  @Test
  void shouldStoreItemChangeForTheCompanyOfTheShop() {
    when(shops.findTenantIdByWeidianShopId("167001")).thenReturn(7L);
    String content =
        "{\"message\":{\"itemId\":\"1111111\",\"type\":2},\"shopId\":167001,"
            + "\"type\":\"weidian.item.change\",\"seq\":\"t167_seq_one\",\"note\":\""
            + PUSH_SECRET
            + "\"}";

    service.receive(content);

    WeidianPushInboxDO row = capturedRow();
    assertThat(row.getTenantId()).isEqualTo(7L);
    assertThat(row.getSeq()).isEqualTo("t167_seq_one");
    assertThat(row.getSource()).isEqualTo("PUSH");
    assertThat(row.getMsgType()).isEqualTo("weidian.item.change");
    assertThat(row.getWeidianShopId()).isEqualTo("167001");
    assertThat(row.getItemId()).isEqualTo("1111111");
    assertThat(row.getChangeType()).isEqualTo(2);
    assertThat(row.getPayload()).isEqualTo(content);
    assertThat(row.getStatus()).isEqualTo("received");
    assertThat(row.getAttempts()).isZero();
    assertThat(row.getNextAttemptAt()).isEqualTo(row.getReceivedAt().plusSeconds(30));
    assertThat(row.getProcessedAt()).isNull();
    assertThat(logs.list).noneMatch(event -> event.getFormattedMessage().contains(PUSH_SECRET));
    assertThat(logs.list)
        .anyMatch(
            event ->
                event.getFormattedMessage().contains("weidian.item.change")
                    && event.getFormattedMessage().contains("t167_seq_one")
                    && event.getFormattedMessage().contains("167001"));
  }

  @Test
  void shouldAcknowledgeTestMessageWithoutStoringIt() {
    service.receive("{\"type\":\"weidian.push.test\",\"shopId\":167001,\"seq\":\"t167_test\"}");

    verify(inboxes, never()).insert(any(WeidianPushInboxDO.class));
  }

  @Test
  void shouldAcknowledgeMessageForUnknownShopWithoutStoringIt() {
    when(shops.findTenantIdByWeidianShopId("999999")).thenReturn(null);

    service.receive(itemChange("t167_unknown_shop", "999999"));

    verify(inboxes, never()).insert(any(WeidianPushInboxDO.class));
  }

  @Test
  void shouldIgnoreDuplicateSeqInsteadOfFailing() {
    when(shops.findTenantIdByWeidianShopId("167001")).thenReturn(7L);
    when(inboxes.insert(any(WeidianPushInboxDO.class)))
        .thenThrow(new DuplicateKeyException("uk_crm_weidian_push_inbox_seq"));

    service.receive(itemChange("t167_duplicate", "167001"));

    verify(inboxes).insert(any(WeidianPushInboxDO.class));
    assertThat(logs.list).anyMatch(event -> event.getFormattedMessage().contains("duplicate seq"));
  }

  @Test
  void shouldAcknowledgeMalformedContentWithoutStoringIt() {
    for (String content :
        new String[] {
          null,
          "",
          "   ",
          "not json",
          "[]",
          "{\"type\":\"weidian.item.change\",\"shopId\":167001}",
          "{\"type\":\"weidian.item.change\",\"seq\":\"t167_no_shop\"}",
          "{\"type\":\"weidian.item.change\",\"shopId\":\"abc\",\"seq\":\"t167_bad_shop\"}",
          "{\"type\":\"weidian.item.change\",\"shopId\":167001,\"seq\":\"\"}"
        }) {
      service.receive(content);
    }

    verify(inboxes, never()).insert(any(WeidianPushInboxDO.class));
  }

  @Test
  void shouldTruncatePayloadLongerThanTheColumnLimit() {
    when(shops.findTenantIdByWeidianShopId("167001")).thenReturn(7L);
    String base = itemChange("t167_long", "167001");
    String content =
        base.substring(0, base.length() - 1) + ",\"pad\":\"" + "x".repeat(5000) + "\"}";

    service.receive(content);

    WeidianPushInboxDO row = capturedRow();
    assertThat(row.getPayload()).hasSize(WeidianPushInboxService.PAYLOAD_LIMIT);
    assertThat(content).startsWith(row.getPayload());
  }

  @Test
  void shouldPropagateStorageFailuresOtherThanDuplicates() {
    when(shops.findTenantIdByWeidianShopId("167001")).thenReturn(7L);
    when(inboxes.insert(any(WeidianPushInboxDO.class)))
        .thenThrow(new DataAccessResourceFailureException("down"));

    assertThatThrownBy(() -> service.receive(itemChange("t167_down", "167001")))
        .isInstanceOf(DataAccessResourceFailureException.class);
  }

  private WeidianPushInboxDO capturedRow() {
    ArgumentCaptor<WeidianPushInboxDO> captor = ArgumentCaptor.forClass(WeidianPushInboxDO.class);
    verify(inboxes).insert(captor.capture());
    return captor.getValue();
  }

  private static String itemChange(String seq, String shopId) {
    return "{\"message\":{\"itemId\":\"1111111\",\"type\":2},\"shopId\":"
        + shopId
        + ",\"type\":\"weidian.item.change\",\"seq\":\""
        + seq
        + "\"}";
  }
}
