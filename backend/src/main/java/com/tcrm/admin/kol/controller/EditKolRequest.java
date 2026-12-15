package com.tcrm.admin.kol.controller;

import com.tcrm.admin.kol.service.EditKolCommand;
import com.tcrm.admin.kol.service.KolRules;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * Ordinary edit body (task 28 / 29): profile fields only. Email is shown read-only in the admin UI
 * and is never accepted here; promotion fields go through promotion-config. The business Discord
 * and WhatsApp accounts (task 156) are the inviter tab of the profile dialog.
 */
public record EditKolRequest(
    @NotBlank @Size(max = KolRules.MAX_NAME) String name,
    @Size(max = KolRules.MAX_WHATSAPP) @Pattern(regexp = KolRules.WHATSAPP_PATTERN) String phone,
    @CountryCode String country,
    @Size(max = KolRules.MAX_SOCIAL_ACCOUNTS) List<@Valid SocialAccountRequest> socialAccounts,
    @Size(max = KolRules.MAX_REMARK) String remark,
    @Size(max = KolRules.MAX_WHATSAPP) @Pattern(regexp = KolRules.WHATSAPP_PATTERN) String whatsapp,
    @Size(max = KolRules.MAX_BD_ACCOUNT) String bdDiscord,
    @Size(max = KolRules.MAX_BD_ACCOUNT) String bdWhatsapp,
    @Size(max = KolRules.MAX_BD_ACCOUNT) String discord,
    @Size(max = 64) String referrer,
    @Size(max = 64) String referrerCommission) {
  EditKolCommand toCommand() {
    return new EditKolCommand(
        name,
        KolRequests.text(phone),
        country,
        KolRequests.social(socialAccounts),
        remark,
        KolRequests.text(whatsapp),
        KolRequests.text(bdDiscord),
        KolRequests.text(bdWhatsapp),
        KolRequests.text(discord),
        KolRequests.text(referrer),
        KolRequests.text(referrerCommission));
  }
}
