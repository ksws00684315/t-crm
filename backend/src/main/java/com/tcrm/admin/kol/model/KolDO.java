package com.tcrm.admin.kol.model;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.tcrm.admin.shared.BaseEntity;
import java.math.BigDecimal;
import java.time.Instant;

/**
 * KOL row. Nullable editable columns ({@code defaultRate}, {@code remark}, {@code whatsapp}, {@code
 * bdDiscord}, {@code bdWhatsapp}) use ALWAYS so clears survive updateById; {@code bdUserId} is
 * NEVER written by entity updates — only {@code KolService.updateBdUser} sets it through a column
 * whitelist. Account columns ({@code passwordHash}, {@code accountStatus}, {@code
 * credentialVersion}, {@code lastLoginTime}) are also NEVER written by entity updates; {@code
 * KolAccountStoreService} owns them with column whitelists.
 */
@TableName("crm_kol")
public class KolDO extends BaseEntity {
  private String kolCode;
  private String name;
  private String email;
  private String country;

  /** JSON array text; see crm_kol.social_accounts. */
  @TableField(typeHandler = JsonbStringTypeHandler.class)
  private String socialAccounts;

  /** Ownership; changed only by KolService.updateBdUser via LambdaUpdateWrapper. */
  @TableField(updateStrategy = FieldStrategy.NEVER)
  private Long bdUserId;

  /** Company business Discord account managing this creator; nullable and clearable (task 156). */
  @TableField(updateStrategy = FieldStrategy.ALWAYS)
  private String bdDiscord;

  /** Company business WhatsApp account managing this creator; nullable and clearable (task 156). */
  @TableField(updateStrategy = FieldStrategy.ALWAYS)
  private String bdWhatsapp;

  @TableField(updateStrategy = FieldStrategy.NEVER)
  private String referrer;

  @TableField(updateStrategy = FieldStrategy.NEVER)
  private String referrerCommission;

  @TableField(updateStrategy = FieldStrategy.ALWAYS)
  private BigDecimal defaultRate;

  private Integer status;

  @TableField(updateStrategy = FieldStrategy.ALWAYS)
  private String remark;

  /** WhatsApp number, E.164; nullable and clearable (task 11 §4.3). */
  @TableField(updateStrategy = FieldStrategy.ALWAYS)
  private String whatsapp;

  /** Creator Discord account; nullable and clearable. */
  @TableField(updateStrategy = FieldStrategy.ALWAYS)
  private String discord;

  public String getDiscord() {
    return discord;
  }

  public void setDiscord(String value) {
    this.discord = value;
  }

  /** Agent platform template; never written by entity updates after creation. */
  @TableField(updateStrategy = FieldStrategy.ALWAYS)
  private Long linkTemplateId;

  /** Invite code on the agent platform; nullable and clearable. */
  @TableField(updateStrategy = FieldStrategy.ALWAYS)
  private String inviteCode;

  /** Promotion sheet URL; nullable and clearable. */
  @TableField(updateStrategy = FieldStrategy.ALWAYS)
  private String sheetUrl;

  /** Review status (ADR-025); default PENDING for new rows. */
  private String reviewStatus;

  /** Relation status (ADR-025); default PENDING_PROMOTION for new rows. */
  private String relationStatus;

  /** Phone, E.164; nullable and clearable. */
  @TableField(updateStrategy = FieldStrategy.ALWAYS)
  private String phone;

  /** Current promotion config version; null until first config save. */
  private Integer configVersion;

  /** Required promotion configuration note; distinct from the general profile remark. */
  @TableField(updateStrategy = FieldStrategy.ALWAYS)
  private String promotionRemark;

  /** Per-KOL automatic cleanup threshold; null disables it. */
  @TableField(updateStrategy = FieldStrategy.ALWAYS)
  private Integer autoCleanupDays;

  /** 1 entered in admin, 2 self-registered; fixed after creation. */
  @TableField(updateStrategy = FieldStrategy.NEVER)
  private Integer registerSource;

  /** Owning company. Updates never write this column. */
  @TableField(updateStrategy = FieldStrategy.NEVER)
  private Long tenantId;

  /** BCrypt hash; null until the KOL activates the account (task 12a). */
  @TableField(updateStrategy = FieldStrategy.NEVER)
  private String passwordHash;

  /** 0 unactivated, 1 activated; see crm_kol.account_status. */
  @TableField(updateStrategy = FieldStrategy.NEVER)
  private Integer accountStatus;

  /** Bumped on every password change or reset; tokens bind the version they were issued for. */
  @TableField(updateStrategy = FieldStrategy.NEVER)
  private Integer credentialVersion;

  @TableField(updateStrategy = FieldStrategy.NEVER)
  private Instant lastLoginTime;

  public String getKolCode() {
    return kolCode;
  }

  public void setKolCode(String value) {
    this.kolCode = value;
  }

  public String getName() {
    return name;
  }

  public void setName(String value) {
    this.name = value;
  }

  public String getEmail() {
    return email;
  }

  public void setEmail(String value) {
    this.email = value;
  }

  public String getCountry() {
    return country;
  }

  public void setCountry(String value) {
    this.country = value;
  }

  public String getSocialAccounts() {
    return socialAccounts;
  }

  public void setSocialAccounts(String value) {
    this.socialAccounts = value;
  }

  public Long getBdUserId() {
    return bdUserId;
  }

  public void setBdUserId(Long value) {
    this.bdUserId = value;
  }

  public String getBdDiscord() {
    return bdDiscord;
  }

  public void setBdDiscord(String value) {
    this.bdDiscord = value;
  }

  public String getReferrer() {
    return referrer;
  }

  public void setReferrer(String value) {
    referrer = value;
  }

  public String getReferrerCommission() {
    return referrerCommission;
  }

  public void setReferrerCommission(String value) {
    referrerCommission = value;
  }

  public String getBdWhatsapp() {
    return bdWhatsapp;
  }

  public void setBdWhatsapp(String value) {
    this.bdWhatsapp = value;
  }

  public BigDecimal getDefaultRate() {
    return defaultRate;
  }

  public void setDefaultRate(BigDecimal value) {
    this.defaultRate = value;
  }

  public Integer getStatus() {
    return status;
  }

  public void setStatus(Integer value) {
    this.status = value;
  }

  public String getRemark() {
    return remark;
  }

  public void setRemark(String value) {
    this.remark = value;
  }

  public String getWhatsapp() {
    return whatsapp;
  }

  public void setWhatsapp(String value) {
    this.whatsapp = value;
  }

  public Long getLinkTemplateId() {
    return linkTemplateId;
  }

  public void setLinkTemplateId(Long value) {
    this.linkTemplateId = value;
  }

  public String getInviteCode() {
    return inviteCode;
  }

  public void setInviteCode(String value) {
    this.inviteCode = value;
  }

  public String getSheetUrl() {
    return sheetUrl;
  }

  public void setSheetUrl(String value) {
    this.sheetUrl = value;
  }

  public String getReviewStatus() {
    return reviewStatus;
  }

  public void setReviewStatus(String value) {
    this.reviewStatus = value;
  }

  public String getRelationStatus() {
    return relationStatus;
  }

  public void setRelationStatus(String value) {
    this.relationStatus = value;
  }

  public String getPhone() {
    return phone;
  }

  public void setPhone(String value) {
    this.phone = value;
  }

  public Integer getConfigVersion() {
    return configVersion;
  }

  public void setConfigVersion(Integer value) {
    this.configVersion = value;
  }

  public String getPromotionRemark() {
    return promotionRemark;
  }

  public void setPromotionRemark(String value) {
    this.promotionRemark = value;
  }

  public Integer getAutoCleanupDays() {
    return autoCleanupDays;
  }

  public void setAutoCleanupDays(Integer value) {
    this.autoCleanupDays = value;
  }

  public Integer getRegisterSource() {
    return registerSource;
  }

  public void setRegisterSource(Integer value) {
    this.registerSource = value;
  }

  public Long getTenantId() {
    return tenantId;
  }

  public void setTenantId(Long value) {
    this.tenantId = value;
  }

  public String getPasswordHash() {
    return passwordHash;
  }

  public void setPasswordHash(String value) {
    this.passwordHash = value;
  }

  public Integer getAccountStatus() {
    return accountStatus;
  }

  public void setAccountStatus(Integer value) {
    this.accountStatus = value;
  }

  public Integer getCredentialVersion() {
    return credentialVersion;
  }

  public void setCredentialVersion(Integer value) {
    this.credentialVersion = value;
  }

  public Instant getLastLoginTime() {
    return lastLoginTime;
  }

  public void setLastLoginTime(Instant value) {
    this.lastLoginTime = value;
  }
}
