package com.tcrm.admin.product.service;

import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;

/**
 * Chinese operator-facing {@code msg} values for the external product-link APIs (design §6.5
 * exception to the English-msg rule).
 */
final class ProductLinkMessages {
  static final String TOKEN_INVALID = "复制令牌无效或已作废";
  static final String TOKEN_EXPIRED = "复制令牌已过期";
  static final String TOKEN_QUOTA = "复制令牌额度已用尽";
  static final String KOL_DISABLED = "达人账号已停用";
  static final String KOL_DELETED = "达人不存在或已删除";
  static final String TARGET_MISSING = "没有可用的目标店铺";
  static final String TARGET_NOT_FOUND = "指定的目标店铺不存在";
  static final String COPY_CAPACITY_EXCEEDED = "复制数量超过可用店铺容量";
  static final String COPY_CAPACITY_INSUFFICIENT = "自动复制池没有足够容量的可用店铺";
  static final String TARGET_DISABLED = "目标店铺已停用";
  static final String TARGET_UNAUTHORIZED = "目标店铺未完成微店授权";
  static final String JOB_NOT_FOUND = "任务编号不存在";
  static final String RATE_LIMITED = "请求过于频繁，请稍后再试";
  static final String VALIDATION = "请求参数无效";
  static final String UNSUPPORTED_CHANNEL = "不支持的来源渠道";
  static final String SOURCE_NOT_SOURCE_SHOP = "来源商品不属于源店";
  static final String SOURCE_CONFLICT = "多个店铺都有该商品";
  static final String SOURCE_INCOMPLETE = "来源商品信息不完整";
  static final String EXCLUSIVE_UNTRACEABLE = "该商品链接是复制件，无法追溯到原始商品，请改用原始商品链接";
  static final String EXCLUSIVE_SHOP_DISABLED = "该复制件所在店铺已停用，无法作为复制来源";
  static final String QUOTA_INSUFFICIENT = "额度不足";
  static final String WEIDIAN_FAILED = "微店复制失败";
  static final String WEIDIAN_CALL_FAILED = "微店接口调用失败";
  static final String DETAIL_SAVE_WARNING = "商品已复制，详情保存失败，请在微店后台补充详情";
  static final String INTERRUPTED = "应用重启，任务中断";
  static final String DAILY_QUOTA_USED_UP = "本日复制额度已用完，请明天再试";

  private ProductLinkMessages() {}

  static String dailyQuotaShort(int limit, long used, long remaining, int requested) {
    return "本日复制额度不足：本日最多复制商品 "
        + limit
        + " 条，已复制 "
        + used
        + " 条，剩余 "
        + remaining
        + " 条，本次提交 "
        + requested
        + " 条";
  }

  static String tooManyItems(int max) {
    return "每次最多提交 " + max + " 个商品";
  }

  static BusinessException chinese(ErrorCode code) {
    return new BusinessException(code, zh(code), null);
  }

  static String zh(ErrorCode code) {
    return switch (code) {
      case COPY_TOKEN_INVALID -> TOKEN_INVALID;
      case COPY_TOKEN_EXPIRED -> TOKEN_EXPIRED;
      case COPY_TOKEN_QUOTA_EXCEEDED -> TOKEN_QUOTA;
      case COPY_DAILY_QUOTA_EXCEEDED -> DAILY_QUOTA_USED_UP;
      case KOL_DISABLED -> KOL_DISABLED;
      case COPY_TARGET_SHOP_MISSING -> TARGET_MISSING;
      case SHOP_COPY_CAPACITY_EXCEEDED -> COPY_CAPACITY_EXCEEDED;
      case COPY_SHOP_CAPACITY_INSUFFICIENT -> COPY_CAPACITY_INSUFFICIENT;
      case SHOP_DISABLED -> TARGET_DISABLED;
      case WEIDIAN_SHOP_NOT_AUTHORIZED -> TARGET_UNAUTHORIZED;
      case COMMON_NOT_FOUND -> JOB_NOT_FOUND;
      case PRODUCT_LINK_RATE_LIMITED -> RATE_LIMITED;
      case COMMON_VALIDATION_FAILED -> VALIDATION;
      case WEIDIAN_API_FAILED -> WEIDIAN_CALL_FAILED;
      default -> code.message();
    };
  }

  static BusinessException wrap(BusinessException e) {
    if (e.hasCustomMessage()) {
      return e;
    }
    return new BusinessException(e.getErrorCode(), zh(e.getErrorCode()), e.getData());
  }

  static String mappingPersistFailed(String weidianItemId) {
    return "微店已创建商品 " + weidianItemId + "，系统登记失败，请人工核对";
  }
}
