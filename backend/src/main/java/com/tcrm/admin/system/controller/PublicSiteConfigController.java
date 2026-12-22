package com.tcrm.admin.system.controller;

import com.tcrm.admin.shared.PublicEndpoint;
import com.tcrm.admin.shared.R;
import com.tcrm.admin.shared.api.SystemConfigApi;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Public branding and upload settings used by the browser applications. */
@RestController
public class PublicSiteConfigController {
  private final SystemConfigApi configs;

  public PublicSiteConfigController(SystemConfigApi configs) {
    this.configs = configs;
  }

  @GetMapping("/admin-api/public/site-config")
  @PublicEndpoint
  public R<AdminSiteConfig> admin() {
    return R.ok(
        new AdminSiteConfig(
            configs.getValue("site.name"),
            configs.getValue("url.upload"),
            java.util.Map.of(
                "poll.site-seconds",
                configs.getInt("poll.site-seconds"),
                "poll.home-seconds",
                configs.getInt("poll.home-seconds"),
                "poll.notification-seconds",
                configs.getInt("poll.notification-seconds"),
                "poll.analytics-seconds",
                configs.getInt("poll.analytics-seconds"),
                "poll.prepay-seconds",
                configs.getInt("poll.prepay-seconds"),
                "poll.import-seconds",
                configs.getInt("poll.import-seconds"),
                "poll.import-failures",
                configs.getInt("poll.import-failures"))));
  }

  @GetMapping("/kol-api/public/site-config")
  @PublicEndpoint
  public R<KolSiteConfig> kol() {
    return R.ok(
        new KolSiteConfig(
            configs.getValue("site.name"),
            java.util.Map.of("poll.site-seconds", configs.getInt("poll.site-seconds"))));
  }

  public record AdminSiteConfig(
      String siteName, String uploadBaseUrl, java.util.Map<String, Integer> polling) {}

  public record KolSiteConfig(String siteName, java.util.Map<String, Integer> polling) {}
}
