package com.tcrm.admin.kol.controller;

import com.tcrm.admin.kol.service.KolPromotionService;
import com.tcrm.admin.kol.service.KolRules;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Review body. Also carries the per-creator business Discord/WhatsApp accounts (task 176): the
 * accounts belong to the creator row, so the same business can use different accounts per creator.
 */
public record ReviewKolRequest(
    @NotBlank @Size(max = KolRules.MAX_NAME) String name,
    @Size(max = KolRules.MAX_WHATSAPP) @Pattern(regexp = KolRules.WHATSAPP_PATTERN) String phone,
    @Size(max = KolRules.MAX_WHATSAPP) @Pattern(regexp = KolRules.WHATSAPP_PATTERN) String whatsapp,
    @Pattern(regexp = "TikTok|Instagram|YouTube|X|Facebook|Other") String primaryPlatform,
    @Size(max = KolRules.MAX_NAME) String primaryHandle,
    @CountryCode String country,
    @Size(max = KolRules.MAX_REMARK) String remark,
    @Size(max = KolRules.MAX_BD_ACCOUNT) String discord,
    @Size(max = KolRules.MAX_BD_ACCOUNT) String bdDiscord,
    @Size(max = KolRules.MAX_BD_ACCOUNT) String bdWhatsapp,
    @Size(max = 64) String referrer,
    @Size(max = 64) String referrerCommission,
    @Size(max = KolRules.MAX_URL) @Pattern(regexp = KolRules.HTTPS_URL_PATTERN) String primaryUrl) {
  KolPromotionService.ReviewCommand toCommand() {
    return new KolPromotionService.ReviewCommand(
        name,
        phone,
        whatsapp,
        primaryPlatform,
        primaryHandle,
        country,
        remark,
        KolRequests.text(discord),
        KolRequests.text(bdDiscord),
        KolRequests.text(bdWhatsapp),
        KolRequests.text(referrer),
        KolRequests.text(referrerCommission),
        KolRequests.text(primaryUrl));
  }
}
