package com.tcrm.admin.integration.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class WeidianItemFieldsTest {
  private final JsonMapper json = JsonMapper.builder().build();

  @Test
  void readsDeliveryIdsFromItemDeliveryDtos() throws Exception {
    JsonNode raw = json.readTree("{\"itemDeliveryDTOs\":[{\"deliveryId\":4},{\"deliveryId\":8}]}");

    assertThat(WeidianItemFields.deliveryTypes(raw)).containsExactly(4, 8);
  }

  @Test
  void fallsBackToItemDeliveryList_whenDtosMissing() throws Exception {
    JsonNode raw = json.readTree("{\"item_delivery_list\":[4,\"8\"]}");

    assertThat(WeidianItemFields.deliveryTypes(raw)).containsExactly(4, 8);
  }

  @Test
  void returnsEmpty_whenItemHasNoDeliveryMethods() throws Exception {
    JsonNode raw = json.readTree("{\"item_name\":\"Name\"}");

    assertThat(WeidianItemFields.deliveryTypes(raw)).isEmpty();
    assertThat(WeidianItemFields.deliveryTypes(null)).isEmpty();
  }
}
