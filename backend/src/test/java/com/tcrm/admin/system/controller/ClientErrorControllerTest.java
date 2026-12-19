package com.tcrm.admin.system.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.tcrm.admin.shared.ClientIpResolver;
import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class ClientErrorControllerTest {
  @Test
  void limitsEachClientAndTotalWithoutKeepingOldWindows() {
    var c = new ClientErrorController(new ClientIpResolver("", ""));
    for (int i = 0; i < 30; i++) {
      assertThat(c.accept(1, 5)).isTrue();
    }
    assertThat(c.accept(1, 5)).isFalse();
    for (int i = 0; i < 570; i++) {
      assertThat(c.accept(2 + i, 5)).isTrue();
    }
    assertThat(c.accept(901, 5)).isFalse();
    assertThat(c.accept(1, 6)).isTrue();
  }

  @Test
  void rejectsRawValuesAndAcceptsAssetLocations() {
    var valid =
        new ClientErrorController.Report(
            "a".repeat(32),
            null,
            "vue",
            "build-1",
            "Profile",
            "TypeError",
            "edge",
            "chunk-a.js:13:8",
            0);
    var unsafe =
        new ClientErrorController.Report(
            "a".repeat(32),
            "token=x",
            "vue",
            "build-1",
            "/activate?token=x",
            "TypeError",
            "edge",
            "me@example.invalid",
            0);
    try (var factory = Validation.buildDefaultValidatorFactory()) {
      assertThat(factory.getValidator().validate(valid)).isEmpty();
      assertThat(factory.getValidator().validate(unsafe)).hasSize(3);
    }
    var c = new ClientErrorController(new ClientIpResolver("", ""));
    assertThat(
            c.report(valid, new MockHttpServletRequest("POST", "/kol-api/public/client-errors"))
                .code())
        .isZero();
  }
}
