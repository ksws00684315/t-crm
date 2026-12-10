package com.tcrm.admin.kollibrary.controller;

import com.tcrm.admin.kollibrary.service.LibraryKolDTO;
import java.math.BigDecimal;
import java.util.List;

/** Creator profile fields returned by the paginated library list. */
public record LibraryKolVO(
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

  public static LibraryKolVO from(LibraryKolDTO dto) {
    return new LibraryKolVO(
        dto.id(),
        dto.platform(),
        dto.kolUsername(),
        dto.displayName(),
        dto.followers(),
        dto.countryCode(),
        dto.categories(),
        dto.grade(),
        dto.outreachStatus(),
        dto.followUpOwner(),
        dto.profileUrl(),
        dto.avgViews(),
        dto.engagementRate(),
        dto.audienceCountry(),
        dto.audienceAgeRange(),
        dto.audienceAgeShare(),
        dto.audienceGender(),
        dto.audienceGenderShare(),
        dto.remark(),
        dto.followUpRemark(),
        dto.whatsapp(),
        dto.gmail(),
        dto.videoCount(),
        dto.outreachWhatsapp(),
        dto.cooperationTerms(),
        dto.contentCode(),
        dto.workbookTier(),
        dto.workbookAge(),
        dto.workbookCategories(),
        dto.workbookOutreach(),
        dto.sampleStatus());
  }
}
