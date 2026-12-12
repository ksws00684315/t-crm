package com.tcrm.admin.product.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.tcrm.admin.product.mapper.ProductImageMapper;
import com.tcrm.admin.security.api.CurrentUserContext;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import com.tcrm.admin.shared.api.SystemConfigApi;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ProductImageServiceTest {
  private final ProductImageMapper images = mock(ProductImageMapper.class);
  private final ProductService products = mock(ProductService.class);
  private final CurrentUserContext current = mock(CurrentUserContext.class, RETURNS_DEEP_STUBS);
  private final SystemConfigApi configs = mock(SystemConfigApi.class);
  private final ProductImageService service =
      new ProductImageService(images, products, current, configs);

  @Test
  void savesImageForTheCurrentTenantAndReturnsItsPublicHttpsUrl() {
    byte[] jpeg = {(byte) 0xff, (byte) 0xd8, (byte) 0xff, 0};
    when(configs.getValue("url.admin")).thenReturn("https://admin.example.com/");
    when(current.user().tenantId()).thenReturn(5L);

    String url = service.upload(11L, jpeg);

    String prefix = "https://admin.example.com" + ProductImageService.PUBLIC_PATH + "/";
    assertThat(url).startsWith(prefix);
    String id = UUID.fromString(url.substring(prefix.length())).toString();
    verify(products).require(11L);
    verify(images).insertImage(eq(id), eq(5L), eq("image/jpeg"), eq(jpeg));
  }

  @Test
  void rejectsNonImagesAndOversizeFilesBeforeStoringThem() {
    assertThatThrownBy(() -> service.upload(11L, new byte[] {1, 2, 3}))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FILE_INVALID));
    assertThatThrownBy(() -> service.upload(11L, new byte[ProductImageService.MAX_BYTES + 1]))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FILE_TOO_LARGE));
    verifyNoInteractions(images);
  }
}
