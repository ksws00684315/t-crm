package com.tcrm.admin.kollibrary.service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** Creator profile fields displayed in the paginated library list. */
public record LibraryKolDTO(
    Long id,
    String platform,
    String kolUsername,
    String displayName,
    Long followers,
    String countryCode,
    List<String> categories,
    String grade,
    String outreachStatus,
    String followUpOwner,
    String profileUrl,
    Long avgViews,
    BigDecimal engagementRate,
    String audienceCountry,
    String audienceAgeRange,
    BigDecimal audienceAgeShare,
    String audienceGender,
    BigDecimal audienceGenderShare,
    String remark,
    String followUpRemark,
    String whatsapp,
    String gmail,
    Long videoCount,
    String outreachWhatsapp,
    String cooperationTerms,
    String contentCode,
    String workbookTier,
    String workbookAge,
    String workbookCategories,
    String workbookOutreach,
    String sampleStatus) {

  /** Creator totals of the detail page (requirement 1.2.6 ③). */
  public record Totals(
      long contentCount,
      long clicks,
      long orders,
      BigDecimal gmv,
      BigDecimal totalCost,
      BigDecimal roi,
      BigDecimal commissionCost,
      BigDecimal sampleCost,
      BigDecimal slotFee) {}

  /** Full profile for the detail page and the edit form, with its totals. */
  public record Detail(
      Long id,
      String platform,
      String kolUsername,
      String displayName,
      Long followers,
      String countryCode,
      String profileUrl,
      List<String> categories,
      Long avgViews,
      BigDecimal engagementRate,
      String audienceCountry,
      String audienceAgeRange,
      String audienceGender,
      BigDecimal audienceAgeShare,
      BigDecimal audienceGenderShare,
      String contact,
      String contentQuality,
      String salesPotential,
      String cooperationAttitude,
      String grade,
      List<String> tags,
      String remark,
      String outreachStatus,
      String followUpOwner,
      LocalDate lastContactDate,
      String sampleStatus,
      String sampleType,
      String trackingNo,
      LocalDate sampleDate,
      String followUpRemark,
      Instant createTime,
      Instant updateTime,
      String whatsapp,
      String gmail,
      Long videoCount,
      String outreachWhatsapp,
      String cooperationTerms,
      String contentCode,
      String workbookAge,
      Totals totals) {}
}
