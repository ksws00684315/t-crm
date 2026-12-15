package com.tcrm.admin.product.service;

import com.tcrm.admin.product.mapper.ProductImageMapper;
import com.tcrm.admin.security.api.CurrentUserContext;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import com.tcrm.admin.shared.api.SystemConfigApi;
import java.net.URI;
import java.util.Arrays;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class ProductImageService {
  public static final String PUBLIC_PATH = "/admin-api/external/product-images";
  public static final int MAX_BYTES = 2 * 1024 * 1024;

  private static final byte[] PNG = {(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a};
  private static final byte[] JPEG = {(byte) 0xff, (byte) 0xd8, (byte) 0xff};

  private final ProductImageMapper images;
  private final ProductService products;
  private final CurrentUserContext current;
  private final SystemConfigApi configs;

  public ProductImageService(
      ProductImageMapper images,
      ProductService products,
      CurrentUserContext current,
      SystemConfigApi configs) {
    this.images = images;
    this.products = products;
    this.current = current;
    this.configs = configs;
  }

  public String upload(long productId, byte[] content) {
    products.require(productId);
    if (content.length > MAX_BYTES) {
      throw new BusinessException(ErrorCode.FILE_TOO_LARGE);
    }
    String contentType = contentType(content);
    URI base;
    try {
      base = URI.create(configs.getValue("url.admin"));
    } catch (IllegalArgumentException e) {
      throw new BusinessException(ErrorCode.SYSTEM_CONFIG_INVALID);
    }
    if (!"https".equalsIgnoreCase(base.getScheme())
        || base.getHost() == null
        || base.getUserInfo() != null
        || base.getQuery() != null
        || base.getFragment() != null
        || !(base.getPath().isEmpty() || "/".equals(base.getPath()))) {
      throw new BusinessException(ErrorCode.SYSTEM_CONFIG_INVALID);
    }
    String id = UUID.randomUUID().toString();
    images.insertImage(id, current.user().tenantId(), contentType, content);
    return base.resolve(PUBLIC_PATH + "/" + id).toString();
  }

  public PublishedImage findPublished(UUID id) {
    ProductImageMapper.Image image = images.findPublished(id.toString());
    return image == null ? null : new PublishedImage(image.contentType(), image.content());
  }

  /** Published image returned to the controller without exposing the mapper record. */
  public record PublishedImage(String contentType, byte[] content) {}

  private static String contentType(byte[] content) {
    if (startsWith(content, PNG)) {
      return "image/png";
    }
    if (startsWith(content, JPEG)) {
      return "image/jpeg";
    }
    throw new BusinessException(ErrorCode.FILE_INVALID);
  }

  private static boolean startsWith(byte[] content, byte[] prefix) {
    return content.length > prefix.length
        && Arrays.equals(content, 0, prefix.length, prefix, 0, prefix.length);
  }
}
