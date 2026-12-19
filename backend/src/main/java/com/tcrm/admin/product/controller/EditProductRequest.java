package com.tcrm.admin.product.controller;

import com.tcrm.admin.product.service.EditProductCommand;
import com.tcrm.admin.product.service.ProductRules;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.List;

/**
 * Edit request (ADR-041 §4 step 2): {@code expectedRevision} guards the revision, {@code images} is
 * the complete ordered list and its first element becomes the cover. {@code imageUrl} stays for
 * compatibility and is ignored when {@code images} is sent. {@code stock} is required for a product
 * without SKUs. A product with SKUs sends the complete target model set in {@code skus}; an entry
 * with {@code id} updates that model, an entry with {@code attrValues} adds one, and omitted ids
 * delete those models (task 180). Its item-level {@code price} is derived from the lowest model
 * price.
 */
public record EditProductRequest(
    @NotBlank @Size(max = ProductRules.MAX_NAME) String name,
    @Size(max = ProductRules.MAX_CATEGORY) String category,
    @Size(max = ProductRules.MAX_IMAGE_URL) @Pattern(regexp = "^$|https://[^\\s/?#]+\\S*")
        String imageUrl,
    @NotEmpty @Size(max = 15)
        List<
                @Size(max = ProductRules.MAX_IMAGE_URL) @Pattern(regexp = "https://[^\\s/?#]+\\S*")
                String>
            images,
    @NotNull @DecimalMin("0") @Digits(integer = 12, fraction = 2) BigDecimal price,
    @DecimalMin("0") @DecimalMax("1") @Digits(integer = 1, fraction = 4) BigDecimal rate,
    @Min(0) Integer stock,
    @Valid List<SkuEditRequest> skus,
    @NotNull @Min(0) Long expectedRevision) {

  /** One target model: an existing {@code id} or a new {@code attrValues} combination. */
  public record SkuEditRequest(
      Long id,
      @Valid List<AttrValueRequest> attrValues,
      @NotNull @DecimalMin("0") @Digits(integer = 12, fraction = 2) BigDecimal price,
      @NotNull @Min(0) Integer stock,
      @Size(max = 64) String merchantCode) {}

  /** One attribute name and value of a new model, in the order the page sent it. */
  public record AttrValueRequest(String attrTitle, String attrValue) {}

  EditProductCommand toCommand() {
    return new EditProductCommand(
        name,
        category,
        imageUrl,
        images,
        price,
        rate,
        stock,
        skus == null
            ? null
            : skus.stream()
                .map(
                    sku ->
                        sku == null
                            ? null
                            : new EditProductCommand.EditSku(
                                sku.id(),
                                sku.attrValues() == null
                                    ? null
                                    : sku.attrValues().stream()
                                        .map(
                                            attr ->
                                                attr == null
                                                    ? null
                                                    : new EditProductCommand.EditAttribute(
                                                        attr.attrTitle(), attr.attrValue()))
                                        .toList(),
                                sku.price(),
                                sku.stock(),
                                sku.merchantCode() == null ? null : sku.merchantCode().strip()))
                .toList(),
        expectedRevision);
  }
}
