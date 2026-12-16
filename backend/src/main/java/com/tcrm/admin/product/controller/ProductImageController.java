package com.tcrm.admin.product.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.tcrm.admin.product.service.ProductImageService;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import com.tcrm.admin.shared.PublicEndpoint;
import com.tcrm.admin.shared.R;
import jakarta.validation.constraints.Min;
import java.io.IOException;
import java.time.Duration;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
public class ProductImageController {
  private final ProductImageService images;

  public ProductImageController(ProductImageService images) {
    this.images = images;
  }

  @PostMapping(
      path = "/admin-api/product/products/{id}/images",
      consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  @SaCheckPermission("product:edit")
  public R<String> upload(@PathVariable @Min(1) Long id, @RequestParam("file") MultipartFile file)
      throws IOException {
    if (file.getSize() > ProductImageService.MAX_BYTES) {
      throw new BusinessException(ErrorCode.FILE_TOO_LARGE);
    }
    return R.ok(images.upload(id, file.getBytes()));
  }

  @GetMapping(ProductImageService.PUBLIC_PATH + "/{id}")
  @PublicEndpoint
  public ResponseEntity<byte[]> get(@PathVariable UUID id) {
    var image = images.findPublished(id);
    if (image == null) {
      return ResponseEntity.notFound().build();
    }
    ProductImageVO vo = new ProductImageVO(image.contentType(), image.content());
    return ResponseEntity.ok()
        .cacheControl(CacheControl.maxAge(Duration.ofDays(30)).cachePublic())
        .header("X-Content-Type-Options", "nosniff")
        .contentType(MediaType.parseMediaType(vo.contentType()))
        .body(vo.content());
  }
}
