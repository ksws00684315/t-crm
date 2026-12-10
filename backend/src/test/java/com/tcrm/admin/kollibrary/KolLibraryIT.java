package com.tcrm.admin.kollibrary;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tcrm.admin.CompanySessions;
import com.tcrm.admin.WeidianTestProperties;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.xssf.usermodel.XSSFRow;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Creator library of the creator-library edition (task 143 §3, requirements 1.2.1~1.2.6): CRUD,
 * duplicate detection including two simultaneous submissions, content records and their calculated
 * fields, the follow-up dialog, company isolation and the super-administrator-only delete.
 */
@Tag("docker")
@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
class KolLibraryIT {
  private static final String PASSWORD = UUID.randomUUID().toString();
  private static final String TOKEN = "X-Admin-Token";
  private static final String LIB = "/admin-api/kol-library/kols";

  @Container
  static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer("postgres:17.11")
          .withDatabaseName("tcrm")
          .withUsername("tcrm")
          .withPassword(UUID.randomUUID().toString());

  @Container
  static final GenericContainer<?> REDIS =
      new GenericContainer<>("redis:7.4.5").withExposedPorts(6379);

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry r) {
    r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    r.add("spring.datasource.username", POSTGRES::getUsername);
    r.add("spring.datasource.password", POSTGRES::getPassword);
    r.add("spring.data.redis.host", REDIS::getHost);
    r.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    r.add("spring.data.redis.password", () -> "");
    r.add("crm.bootstrap.username", () -> "bootstrap");
    r.add("crm.bootstrap.password", () -> PASSWORD);
    r.add("crm.link.base-url", () -> "https://t.example.com");
    r.add("crm.kol-portal.base-url", () -> "https://kol.example.com");
    r.add("crm.link.click-consumer.enabled", () -> "false");
    WeidianTestProperties.register(r);
  }

  private final MockMvc mvc;
  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  private final StringRedisTemplate redis;
  private String platform;
  private CompanySessions.OpenedCompany library;
  private CompanySessions.OpenedCompany other;
  private String suffix;

  @Autowired
  KolLibraryIT(MockMvc mvc, JdbcTemplate jdbc, ObjectMapper json, StringRedisTemplate redis) {
    this.mvc = mvc;
    this.jdbc = jdbc;
    this.json = json;
    this.redis = redis;
  }

  @BeforeEach
  void prepare() throws Exception {
    jdbc.update("DELETE FROM crm_library_kol_content");
    jdbc.update("DELETE FROM crm_library_follow_up_event");
    jdbc.update("DELETE FROM crm_library_kol");
    jdbc.update("DELETE FROM sys_oper_log");
    jdbc.update("DELETE FROM sys_user_permission");
    jdbc.update("DELETE FROM sys_user WHERE username <> 'bootstrap'");
    jdbc.update("DELETE FROM sys_user_tenant WHERE user_id NOT IN (SELECT id FROM sys_user)");
    jdbc.update("DELETE FROM sys_tenant WHERE id <> 1");
    try (var connection = redis.getConnectionFactory().getConnection()) {
      connection.serverCommands().flushDb();
    }
    platform = CompanySessions.login(mvc, json, "bootstrap", PASSWORD);
    suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    library =
        CompanySessions.openCompany(
            mvc, json, PASSWORD, "lib" + suffix, "lib-" + suffix, "KOL_LIBRARY");
    other =
        CompanySessions.openCompany(
            mvc, json, PASSWORD, "oth" + suffix, "oth-" + suffix, "KOL_LIBRARY");
  }

  private static Map<String, Object> profile(String username, String owner) {
    var body = new LinkedHashMap<String, Object>();
    body.put("platform", "TIKTOK");
    body.put("kolUsername", username);
    body.put("displayName", "Nina " + username);
    body.put("countryCode", "US");
    body.put("categories", List.of("BEAUTY_PERSONAL_CARE", "HOME_DAILY"));
    body.put("followers", 12000);
    body.put("avgViews", 8000);
    body.put("engagementRate", "3.25");
    body.put("profileUrl", "https://www.tiktok.com/@" + username);
    body.put("audienceCountry", "United States");
    body.put("audienceAgeRange", "AGE_25_34");
    body.put("audienceGender", "MOSTLY_FEMALE");
    body.put("contact", "+1 555 0100");
    body.put("contentQuality", "HIGH");
    body.put("salesPotential", "MEDIUM");
    body.put("cooperationAttitude", "HIGH");
    body.put("grade", "A");
    body.put("tags", List.of("高转化", "坑位费贵"));
    body.put("remark", "note");
    body.put("outreachStatus", "REPLIED");
    body.put("followUpOwner", owner);
    body.put("lastContactDate", "2026-11-01");
    body.put("sampleStatus", "SHIPPED");
    body.put("trackingNo", "SF123");
    body.put("sampleDate", "2026-10-30");
    body.put("followUpRemark", "first remark");
    return body;
  }

  private ResultActions create(String token, Map<String, Object> body) throws Exception {
    return mvc.perform(
        post(LIB)
            .header(TOKEN, token)
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(body)));
  }

  private String createOk(String token, String username, String owner) throws Exception {
    String response =
        create(token, profile(username, owner))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response).at("/data/id").asText();
  }

  @Test
  void shouldSortFilteredCreatorsBeforePaging() throws Exception {
    String token = library.token();
    var first = profile("sort_first", "Sort team");
    first.put("followers", 900);
    first.put("grade", "C");
    create(token, first).andExpect(status().isOk());
    var second = profile("sort_second", "Sort team");
    second.put("followers", 12000);
    second.put("grade", "S");
    create(token, second).andExpect(status().isOk());
    var third = profile("sort_third", "Sort team");
    third.put("followers", 10000);
    third.put("grade", "A");
    create(token, third).andExpect(status().isOk());
    createOk(token, "sort_unrated", "Sort team");
    jdbc.update(
        "UPDATE crm_library_kol SET followers = NULL, grade = NULL WHERE kol_username = ?",
        "sort_unrated");
    createOk(token, "sort_excluded", "Different team");

    assertSortedPage(token, "FOLLOWERS", "ASC", 1, "sort_first", "sort_third");
    assertSortedPage(token, "FOLLOWERS", "DESC", 2, "sort_first", "sort_unrated");
    assertSortedPage(token, "GRADE", "ASC", 2, "sort_second", "sort_unrated");
    assertSortedPage(token, "GRADE", "DESC", 1, "sort_second", "sort_third");
  }

  private void assertSortedPage(
      String token, String field, String direction, int page, String first, String second)
      throws Exception {
    mvc.perform(
            get(LIB)
                .header(TOKEN, token)
                .param("followUpOwner", "Sort team")
                .param("page", Integer.toString(page))
                .param("size", "2")
                .param("sortBy", field)
                .param("sortOrder", direction))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.total").value(4))
        .andExpect(jsonPath("$.data.items[0].kolUsername").value(first))
        .andExpect(jsonPath("$.data.items[1].kolUsername").value(second));
  }

  @Test
  void shouldSumSavedWeeksAndRefreshContentAndCreatorTotals() throws Exception {
    String token = library.token();
    String id = createOk(token, "weekly_creator", "Amy BD");
    String path = LIB + "/" + id + "/contents";
    var item = content("2026-10-01");
    item.put("publishTitle", "Weekly video");
    var created =
        mvc.perform(
                post(path)
                    .header(TOKEN, token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(item)))
            .andExpect(status().isOk())
            .andReturn();
    var contentId =
        json.readTree(created.getResponse().getContentAsString())
            .path("data")
            .path("id")
            .asString();
    String weekly = path + "/" + contentId + "/weekly-data";
    // This content already had aggregate figures before weekly tracking existed.
    jdbc.update(
        "UPDATE crm_library_kol_content SET clicks = 50, orders = 2, gmv = 8.50 WHERE id = ?",
        Long.parseLong(contentId));
    String thisWeek =
        LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))
            .with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY))
            .toString();
    String valid =
        "{\"weekStart\":\""
            + thisWeek
            + "\",\"clicks\":\"123\",\"orders\":\"4\",\"gmv\":\"56.78\"}";
    mvc.perform(
            post(weekly)
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(valid))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[0].clicks").value("123"));
    mvc.perform(
            post(weekly)
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(valid))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post(weekly)
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(valid.replace(thisWeek, LocalDate.parse(thisWeek).plusDays(1).toString())))
        .andExpect(status().isBadRequest());
    mvc.perform(
            put(weekly)
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(valid.replace("123", "456").replace("56.78", "99.89")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[0].clicks").value("456"));
    mvc.perform(
            post(weekly)
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    valid.replace(thisWeek, LocalDate.parse(thisWeek).minusWeeks(10).toString())))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post(weekly)
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    valid.replace(thisWeek, LocalDate.parse(thisWeek).plusWeeks(1).toString())))
        .andExpect(status().isBadRequest());
    mvc.perform(
            put(weekly)
                .header(TOKEN, other.token())
                .contentType(MediaType.APPLICATION_JSON)
                .content(valid))
        .andExpect(status().isNotFound());
    mvc.perform(get(weekly).header(TOKEN, other.token())).andExpect(status().isNotFound());
    String earlierWeek = LocalDate.parse(thisWeek).minusWeeks(1).toString();
    String earlier =
        valid.replace(thisWeek, earlierWeek).replace("123", "111").replace("56.78", "20.20");
    mvc.perform(
            post(weekly)
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(earlier))
        .andExpect(status().isOk());
    mvc.perform(
            put(weekly)
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(earlier.replace("111", "112").replace("20.20", "20.21")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[0].clicks").value("112"))
        .andExpect(jsonPath("$.data[1].clicks").value("456"));
    mvc.perform(get(weekly).header(TOKEN, token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.length()").value(2));
    mvc.perform(get(path).header(TOKEN, token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[0].publishTitle").value("Weekly video"))
        .andExpect(jsonPath("$.data[0].clicks").value("618"))
        .andExpect(jsonPath("$.data[0].orders").value("10"))
        .andExpect(jsonPath("$.data[0].gmv").value("128.60"));
    mvc.perform(get(LIB + "/" + id).header(TOKEN, token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.totals.clicks").value(618))
        .andExpect(jsonPath("$.data.totals.orders").value(10))
        .andExpect(jsonPath("$.data.totals.gmv").value("128.60"));
  }

  @Test
  void shouldDownloadTemplateAndOnlyImportNewCreators() throws Exception {
    String token = library.token();
    String id = createOk(token, "old_creator", "Amy BD");
    jdbc.update(
        "UPDATE crm_library_kol SET followers = NULL, profile_url = NULL WHERE id = ?",
        Long.parseLong(id));
    byte[] template =
        mvc.perform(
                get(LIB + "/imports/template")
                    .header(TOKEN, token)
                    .header("Accept-Language", "zh-CN"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsByteArray();
    byte[] uploaded;
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(template));
        var out = new ByteArrayOutputStream()) {
      var sheet = book.getSheetAt(0);
      assertThat(sheet.getSheetName()).isEqualTo("达人主档");
      assertThat(sheet.getMergedRegion(0).formatAsString()).isEqualTo("G1:H1");
      var headers = sheet.getRow(1);
      assertThat(headers.getCell(0).getCellStyle().getFillForegroundColor())
          .isEqualTo(IndexedColors.LIGHT_YELLOW.getIndex());
      assertThat(headers.getCell(6).getCellStyle().getFillForegroundColor())
          .isNotEqualTo(IndexedColors.LIGHT_YELLOW.getIndex());
      assertThat(headers.getLastCellNum()).isEqualTo((short) 25);
      assertThat(sheet.getDataValidations()).isEmpty();
      assertThat(book.getSheet("_options")).isNull();
      assertThat(book.getSheet("填写示例").getRow(2).getCell(16).getStringCellValue()).isEqualTo("女性");
      assertThat(book.getSheet("填写说明").getRow(0).getCell(0).getStringCellValue())
          .contains("必填项")
          .doesNotContain("更新");
      var sample = book.getSheet("填写示例").getRow(2);
      var valid = copyExample(sample, sheet, 2, "demo.creator");
      valid.getCell(3).setCellValue(186_200);
      valid.getCell(4).setCellValue("US美国");
      valid.getCell(8).setCellValue("头部达人");
      valid.getCell(11).setCellValue(420);
      valid.getCell(14).setCellValue("20-25");
      valid.getCell(15).setCellValue(0.55);
      valid.getCell(16).setCellValue("女");
      valid.getCell(18).setCellValue("已合作");
      var invalid = copyExample(sample, sheet, 3, "bad_number");
      invalid.getCell(3).setCellValue(1);
      invalid.getCell(3).getCTCell().setV("1E+2147483647");
      copyExample(sample, sheet, 4, "@OLD_CREATOR");
      copyExample(sample, sheet, 5, "@DEMO.CREATOR");
      var incomplete = sheet.createRow(6);
      incomplete.createCell(0).setCellValue("incomplete_creator");
      incomplete.createCell(2).setCellValue("TikTok");
      var male = copyExample(sample, sheet, 7, "male_audience_creator");
      male.getCell(8).setCellValue("lv 3");
      male.getCell(16).setCellValue("男性");
      book.write(out);
      uploaded = out.toByteArray();
    }
    var file =
        new MockMultipartFile(
            "file",
            "达人库导入模板.xlsx",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            uploaded);
    mvc.perform(
            multipart(LIB + "/imports")
                .file(file)
                .header(TOKEN, token)
                .header("Accept-Language", "zh-CN"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.created").value(2))
        .andExpect(jsonPath("$.data.updated").doesNotExist())
        .andExpect(jsonPath("$.data.errors[0].row").value(4))
        .andExpect(jsonPath("$.data.errors[0].column").value("粉丝量"))
        .andExpect(jsonPath("$.data.errors[1].row").value(5))
        .andExpect(jsonPath("$.data.errors[1].errorCode").value("KOL_LIBRARY_DUPLICATE"))
        .andExpect(jsonPath("$.data.errors[2].row").value(6))
        .andExpect(jsonPath("$.data.errors[2].errorCode").value("KOL_LIBRARY_IMPORT_DUPLICATE_ROW"))
        .andExpect(jsonPath("$.data.errors[3].row").value(7))
        .andExpect(jsonPath("$.data.errors[3].errorCode").value("KOL_LIBRARY_IMPORT_REQUIRED"));
    assertThat(
            jdbc.queryForObject(
                "SELECT followers FROM crm_library_kol WHERE kol_username = ?",
                Long.class,
                "demo.creator"))
        .isEqualTo(186_200L);
    mvc.perform(get(LIB).param("keyword", "demo.creator").header(TOKEN, token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.items[0].whatsapp").value("+1 555 0100"))
        .andExpect(jsonPath("$.data.items[0].gmail").value("demo.creator@example.com"))
        .andExpect(jsonPath("$.data.items[0].videoCount").value("420"))
        .andExpect(jsonPath("$.data.items[0].grade").value("HEAD"))
        .andExpect(jsonPath("$.data.items[0].workbookTier").doesNotExist())
        .andExpect(jsonPath("$.data.items[0].workbookAge").value("20-25"))
        .andExpect(jsonPath("$.data.items[0].audienceAgeShare").value("55.0000"));
    var importedId =
        jdbc.queryForObject(
            "SELECT id FROM crm_library_kol WHERE kol_username = ?", Long.class, "demo.creator");
    mvc.perform(get(LIB + "/" + importedId).header(TOKEN, token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.whatsapp").value("+1 555 0100"))
        .andExpect(jsonPath("$.data.gmail").value("demo.creator@example.com"))
        .andExpect(jsonPath("$.data.videoCount").value("420"))
        .andExpect(jsonPath("$.data.outreachWhatsapp").value("@demo.owner"))
        .andExpect(jsonPath("$.data.cooperationTerms").value("示例合作条件"))
        .andExpect(jsonPath("$.data.contentCode").value("DEMO-001"))
        .andExpect(jsonPath("$.data.workbookAge").value("20-25"))
        .andExpect(jsonPath("$.data.audienceAgeShare").value("55.0000"));
    mvc.perform(get(LIB).param("keyword", "male_audience_creator").header(TOKEN, token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.items[0].grade").value("LV3"));
    assertThat(
            jdbc.queryForList(
                "SELECT audience_gender FROM crm_library_kol WHERE kol_username IN (?, ?)"
                    + " ORDER BY kol_username",
                String.class,
                "demo.creator",
                "male_audience_creator"))
        .containsExactly("MOSTLY_FEMALE", "MOSTLY_MALE");
    mvc.perform(get(LIB + "/" + id).header(TOKEN, token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.followUpOwner").value("Amy BD"))
        .andExpect(jsonPath("$.data.grade").value("A"))
        .andExpect(jsonPath("$.data.followers").doesNotExist());
    mvc.perform(get(LIB).header(TOKEN, other.token()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.total").value(0));
  }

  @Test
  void shouldKeepImportedAgeAndGradeUntilReplacedByAnExplicitSelection() throws Exception {
    String token = library.token();
    String id = createOk(token, "original_workbook_fields", "Amy BD");
    jdbc.update(
        "UPDATE crm_library_kol SET grade = NULL, audience_age_range = NULL, "
            + "workbook_tier = ?, workbook_age = ? WHERE id = ?",
        "Legacy grade",
        "20-25",
        Long.parseLong(id));

    var edit = profile("original_workbook_fields", "New owner");
    edit.put("grade", "");
    edit.put("audienceAgeRange", " ");
    mvc.perform(
            put(LIB + "/" + id)
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(edit)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.followUpOwner").value("New owner"))
        .andExpect(jsonPath("$.data.workbookAge").value("20-25"));
    assertThat(
            jdbc.queryForObject(
                "SELECT workbook_tier FROM crm_library_kol WHERE id = ?",
                String.class,
                Long.parseLong(id)))
        .isEqualTo("Legacy grade");

    edit.put("grade", "LV2");
    edit.put("audienceAgeRange", "AGE_25_34");
    mvc.perform(
            put(LIB + "/" + id)
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(edit)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.grade").value("LV2"))
        .andExpect(jsonPath("$.data.audienceAgeRange").value("AGE_25_34"))
        .andExpect(jsonPath("$.data.workbookAge").doesNotExist());
    assertThat(
            jdbc.queryForObject(
                "SELECT workbook_tier FROM crm_library_kol WHERE id = ?",
                String.class,
                Long.parseLong(id)))
        .isNull();
  }

  @Test
  void shouldImportLegacyHorizontalWorkbook() throws Exception {
    byte[] uploaded;
    try (var book = new XSSFWorkbook();
        var out = new ByteArrayOutputStream()) {
      var sheet = book.createSheet("Creators");
      var headings = sheet.createRow(1);
      var data = sheet.createRow(2);
      String[] labels = {
        "Creator ID (username)", "Creator name (nickname)", "Platform", "Followers",
        "Country site", "Profile URL", "Follow-up owner", "Audience gender"
      };
      String[] values = {
        "legacy_creator",
        "Legacy creator",
        "TikTok",
        "100",
        "US",
        "https://example.com/legacy",
        "Demo Owner",
        "Mostly female"
      };
      for (int column = 0; column < labels.length; column++) {
        headings.createCell(column).setCellValue(labels[column]);
        data.createCell(column).setCellValue(values[column]);
      }
      book.write(out);
      uploaded = out.toByteArray();
    }
    var file = new MockMultipartFile("file", "legacy.xlsx", null, uploaded);
    mvc.perform(multipart(LIB + "/imports").file(file).header(TOKEN, library.token()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.created").value(1))
        .andExpect(jsonPath("$.data.errors").isEmpty());
  }

  private static XSSFRow copyExample(XSSFRow example, XSSFSheet sheet, int row, String username) {
    var target = sheet.createRow(row);
    for (int column = 0; column < example.getLastCellNum(); column++) {
      target.createCell(column).setCellValue(example.getCell(column).getStringCellValue());
    }
    target.getCell(0).setCellValue(username);
    return target;
  }

  private Map<String, Object> content(String day) {
    var body = new LinkedHashMap<String, Object>();
    body.put("publishUrl", "https://www.tiktok.com/@x/video/" + day);
    body.put("publishDate", day);
    body.put("publishTitle", "Content " + day);
    body.put("contentForm", "SHORT_VIDEO");
    body.put("sampleCost", "30.00");
    body.put("slotFee", "50.00");
    body.put("commissionRate", "12.50");
    body.put("nextAction", "follow up");
    return body;
  }

  @Test
  void shouldCreateReadUpdateAndList_whenLibrarySuperAdminWorks() throws Exception {
    String token = library.token();
    var profile = profile("@BeautyByAmy ", "Amy BD");
    profile.put("sampleType", "GIFT");
    String id =
        json.readTree(
                create(token, profile)
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString())
            .at("/data/id")
            .asText();
    mvc.perform(get(LIB + "/" + id).header(TOKEN, token))
        .andExpect(status().isOk())
        // The creator ID is stored normalised: no @, no spaces, lower case.
        .andExpect(jsonPath("$.data.kolUsername").value("beautybyamy"))
        .andExpect(jsonPath("$.data.platform").value("TIKTOK"))
        .andExpect(jsonPath("$.data.categories[0]").value("BEAUTY_PERSONAL_CARE"))
        .andExpect(jsonPath("$.data.tags[1]").value("坑位费贵"))
        .andExpect(jsonPath("$.data.outreachStatus").value("REPLIED"))
        .andExpect(jsonPath("$.data.contact").value("+1 555 0100"))
        .andExpect(jsonPath("$.data.sampleType").value("GIFT"))
        .andExpect(jsonPath("$.data.totals.contentCount").value(0))
        .andExpect(jsonPath("$.data.totals.roi").doesNotExist());
    mvc.perform(get(LIB).header(TOKEN, token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.total").value(1))
        .andExpect(jsonPath("$.data.items[0].kolUsername").value("beautybyamy"))
        .andExpect(jsonPath("$.data.items[0].followUpOwner").value("Amy BD"));
    // Editing keeps the ID normalisation and replaces every group.
    var edit = profile("beautybyamy", "Bob BD");
    edit.put("grade", "S");
    edit.put("sampleType", "PHOTO_SHOOT");
    edit.put("categories", List.of("FOOD_BEVERAGE"));
    mvc.perform(
            put(LIB + "/" + id)
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(edit)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.grade").value("S"))
        .andExpect(jsonPath("$.data.sampleType").value("PHOTO_SHOOT"))
        .andExpect(jsonPath("$.data.followUpOwner").value("Bob BD"))
        .andExpect(jsonPath("$.data.categories.length()").value(1));
  }

  @Test
  void shouldRejectDuplicate_onCreateAndOnEditToAnExistingId() throws Exception {
    String token = library.token();
    createOk(token, "@beautybyamy", "Amy BD");
    // Same creator written differently: at sign, spaces, upper case.
    create(token, profile(" BEAUTYBYAMY ", "Other BD"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.errorCode").value("KOL_LIBRARY_DUPLICATE"))
        .andExpect(jsonPath("$.data.followUpOwner").value("Amy BD"))
        .andExpect(jsonPath("$.data.id").isNotEmpty());
    // A different platform is a different creator.
    var youtube = profile("beautybyamy", "Amy BD");
    youtube.put("platform", "YOUTUBE");
    create(token, youtube).andExpect(status().isOk());
    // Editing a second creator onto an existing ID is a duplicate too.
    String second = createOk(token, "secondone", "Amy BD");
    var clash = profile("beautybyamy", "Amy BD");
    mvc.perform(
            put(LIB + "/" + second)
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(clash)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.errorCode").value("KOL_LIBRARY_DUPLICATE"));
    // Editing a creator without changing its own ID is not a duplicate.
    String original =
        json.readTree(
                mvc.perform(
                        get(LIB)
                            .param("keyword", "beautybyamy")
                            .param("platform", "TIKTOK")
                            .header(TOKEN, token))
                    .andReturn()
                    .getResponse()
                    .getContentAsString())
            .at("/data/items/0/id")
            .asText();
    mvc.perform(
            put(LIB + "/" + original)
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(profile("@BeautyByAmy", "Amy BD"))))
        .andExpect(status().isOk());
  }

  @Test
  void shouldKeepExactlyOneRow_whenTwoCreatesRace() throws Exception {
    String token = library.token();
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Callable<Integer> attempt =
          () -> create(token, profile("raceone", "Amy BD")).andReturn().getResponse().getStatus();
      List<Future<Integer>> results = new ArrayList<>();
      results.add(pool.submit(attempt));
      results.add(pool.submit(attempt));
      List<Integer> statuses = new ArrayList<>();
      for (Future<Integer> result : results) {
        statuses.add(result.get());
      }
      assertThat(statuses).containsExactlyInAnyOrder(200, 409);
    } finally {
      pool.shutdownNow();
    }
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM crm_library_kol WHERE kol_username = 'raceone'",
                Integer.class))
        .isEqualTo(1);
  }

  @Test
  void shouldNameTheWinner_whenTwoCreatesRace() throws Exception {
    // The losing request gets the same 409 detail as an ordinary duplicate: the winner's owner.
    String token = library.token();
    ExecutorService pool = Executors.newFixedThreadPool(2);
    List<String> bodies = new CopyOnWriteArrayList<>();
    try {
      Callable<Void> attempt =
          () -> {
            bodies.add(
                create(token, profile("racetwo", "Amy BD"))
                    .andReturn()
                    .getResponse()
                    .getContentAsString());
            return null;
          };
      var first = pool.submit(attempt);
      var second = pool.submit(attempt);
      first.get();
      second.get();
    } finally {
      pool.shutdownNow();
    }
    String loser =
        bodies.stream()
            .filter(body -> body.contains("KOL_LIBRARY_DUPLICATE"))
            .findFirst()
            .orElseThrow();
    JsonNode detail = json.readTree(loser).at("/data");
    assertThat(detail.at("/followUpOwner").asText()).isEqualTo("Amy BD");
    assertThat(detail.at("/displayName").asText()).isEqualTo("Nina racetwo");
    assertThat(detail.at("/id").asText()).isNotEmpty();
  }

  @Test
  void shouldNameTheWinner_whenTwoEditsRaceOntoTheSameCreatorId() throws Exception {
    // Two creators edited at the same moment onto the same ID: one wins, the other answers 409
    // with the winner — never with the row it was editing, and never 500.
    String token = library.token();
    String first = createOk(token, "raceeditone", "Amy BD");
    String second = createOk(token, "raceedittwo", "Amy BD");
    String body = json.writeValueAsString(profile("raceeditfinal", "Amy BD"));
    ExecutorService pool = Executors.newFixedThreadPool(2);
    List<String> bodies = new CopyOnWriteArrayList<>();
    try {
      var one = pool.submit(() -> performEdit(token, first, body, bodies));
      var two = pool.submit(() -> performEdit(token, second, body, bodies));
      one.get();
      two.get();
    } finally {
      pool.shutdownNow();
    }
    String loser =
        bodies.stream()
            .filter(answer -> answer.contains("KOL_LIBRARY_DUPLICATE"))
            .findFirst()
            .orElseThrow(() -> new AssertionError("no duplicate answer among " + bodies));
    JsonNode answer = json.readTree(loser);
    assertThat(answer.at("/code").asInt()).isEqualTo(409);
    JsonNode detail = answer.at("/data");
    assertThat(detail.at("/id").asText()).isNotEmpty();
    assertThat(detail.at("/followUpOwner").asText()).isEqualTo("Amy BD");
    assertThat(detail.at("/displayName").asText()).isEqualTo("Nina raceeditfinal");
    // Exactly one creator holds the ID afterwards.
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM crm_library_kol WHERE kol_username = 'raceeditfinal'"
                    + " AND is_deleted = FALSE",
                Integer.class))
        .isEqualTo(1);
  }

  private Void performEdit(String token, String id, String body, List<String> answers)
      throws Exception {
    answers.add(
        mvc.perform(
                put(LIB + "/" + id)
                    .header(TOKEN, token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body))
            .andReturn()
            .getResponse()
            .getContentAsString());
    return null;
  }

  @Test
  void shouldMatchTheKeywordInAnyCase_forTheCreatorId() throws Exception {
    // Stored IDs are lower case; a partly upper-case keyword still finds them.
    String token = library.token();
    createOk(token, "mixedcasekol", "Amy BD");
    mvc.perform(get(LIB).param("keyword", "MixedCaseKol").header(TOKEN, token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.total").value(1));
    mvc.perform(get(LIB).param("keyword", "CASEKOL").header(TOKEN, token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.total").value(1));
  }

  @Test
  void shouldListOnlyTheCodesOfTheEdition_inTheAccountList() throws Exception {
    // A code of the other edition can only come from old data; the list must not show it.
    String token = library.token();
    long staff =
        CompanySessions.createStaff(
            mvc, json, token, PASSWORD, "dirtystaff", null, "ALL", List.of("kol-library:view"));
    jdbc.update(
        "UPDATE sys_user_permission SET permission_code = 'kol:view' WHERE user_id = ?", staff);
    String listed =
        mvc.perform(get("/admin-api/system/users").param("size", "50").header(TOKEN, token))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    JsonNode row = null;
    for (JsonNode item : json.readTree(listed).at("/data/items")) {
      if (item.at("/id").asLong() == staff) {
        row = item;
      }
    }
    assertThat(row).isNotNull();
    assertThat(row.at("/permissions").toString()).doesNotContain("kol:view");
  }

  @Test
  void shouldComputeContentValuesAndTotals_onTheServer() throws Exception {
    String token = library.token();
    String id = createOk(token, "calc", "Amy BD");
    String contentsPath = LIB + "/" + id + "/contents";
    var missingTitle = content("2026-10-01");
    missingTitle.remove("publishTitle");
    mvc.perform(
            post(contentsPath)
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(missingTitle)))
        .andExpect(status().isBadRequest());
    String first =
        mvc.perform(
                post(contentsPath)
                    .header(TOKEN, token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(content("2026-10-01"))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.clicks").doesNotExist())
            .andExpect(jsonPath("$.data.gmv").doesNotExist())
            .andReturn()
            .getResponse()
            .getContentAsString();
    String firstId = json.readTree(first).at("/data/id").asText();
    LocalDate week =
        LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))
            .with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY));
    mvc.perform(
            post(contentsPath + "/" + firstId + "/weekly-data")
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "weekStart",
                            week,
                            "clicks",
                            "1200",
                            "orders",
                            "30",
                            "gmv",
                            "1000.00"))))
        .andExpect(status().isOk());
    // A second record whose total cost is 0 has a null ROI and counts empty fields as 0.
    var second = content("2026-10-05");
    second.put("gmv", null);
    second.put("sampleCost", null);
    second.put("slotFee", null);
    second.put("commissionRate", null);
    second.put("clicks", null);
    second.put("orders", null);
    mvc.perform(
            post(contentsPath)
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(second)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.actualRoi").doesNotExist())
        .andExpect(jsonPath("$.data.totalCost").value("0.00"));
    mvc.perform(get(contentsPath).header(TOKEN, token))
        .andExpect(status().isOk())
        // Newest publication first.
        .andExpect(jsonPath("$.data[0].publishDate").value("2026-10-05"))
        .andExpect(jsonPath("$.data[1].publishDate").value("2026-10-01"));
    mvc.perform(get(LIB + "/" + id).header(TOKEN, token))
        .andExpect(jsonPath("$.data.totals.contentCount").value(2))
        .andExpect(jsonPath("$.data.totals.clicks").value(1200))
        .andExpect(jsonPath("$.data.totals.orders").value(30))
        .andExpect(jsonPath("$.data.totals.gmv").value("1000.00"))
        .andExpect(jsonPath("$.data.totals.totalCost").value("205.00"))
        .andExpect(jsonPath("$.data.totals.roi").value("4.88"));
    // Editing a record recalculates and is reflected in the totals.
    var edit = content("2026-10-01");
    edit.put("gmv", "2000.00");
    edit.put("clicks", 999);
    edit.put("commissionRate", "25");
    edit.put("sampleStatus", "SHIPPED");
    edit.put("remark", "Awaiting sample delivery");
    mvc.perform(
            put(contentsPath + "/" + firstId)
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(edit)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.estimatedCommission").value("250.00"))
        .andExpect(jsonPath("$.data.totalCost").value("330.00"))
        .andExpect(jsonPath("$.data.actualRoi").value("3.03"))
        .andExpect(jsonPath("$.data.sampleStatus").value("SHIPPED"))
        .andExpect(jsonPath("$.data.remark").value("Awaiting sample delivery"))
        .andExpect(jsonPath("$.data.clicks").value("1200"));
    mvc.perform(get(LIB + "/" + id).header(TOKEN, token))
        .andExpect(jsonPath("$.data.totals.gmv").value("1000.00"));
  }

  @Test
  void shouldChangeOnlyTheFollowUpFields_whenTheFollowUpDialogSaves() throws Exception {
    String token = library.token();
    String id = createOk(token, "follow", "Amy BD");
    mvc.perform(
            put(LIB + "/" + id + "/follow-up")
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "outreachStatus", "COOPERATING",
                            "lastContactDate", "2026-11-05",
                            "sampleStatus", "RECEIVED",
                            "sampleType", "PHOTO_SHOOT",
                            "trackingNo", "SF999",
                            "sampleDate", "2026-11-02",
                            "followUpRemark", "dialog remark"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.followUpRemark").value("dialog remark"))
        .andExpect(jsonPath("$.data.outreachStatus").value("COOPERATING"))
        .andExpect(jsonPath("$.data.sampleStatus").value("RECEIVED"))
        .andExpect(jsonPath("$.data.sampleType").value("PHOTO_SHOOT"))
        .andExpect(jsonPath("$.data.trackingNo").value("SF999"))
        .andExpect(jsonPath("$.data.lastContactDate").value("2026-11-05"))
        // Everything else is untouched.
        .andExpect(jsonPath("$.data.grade").value("A"))
        .andExpect(jsonPath("$.data.followUpOwner").value("Amy BD"))
        .andExpect(jsonPath("$.data.displayName").value("Nina follow"));
  }

  @Test
  void shouldFilterTheList_byKeywordCategoryOutreachAndOwner() throws Exception {
    String token = library.token();
    createOk(token, "amybeauty", "Amy BD");
    var health = profile("healthnick", "Carol BD");
    health.put("categories", List.of("HEALTH_SUPPLEMENTS"));
    health.put("outreachStatus", "NOT_CONTACTED");
    health.put("displayName", "Wellness Queen");
    create(token, health).andExpect(status().isOk());
    mvc.perform(get(LIB).param("keyword", "AmyBeauty").header(TOKEN, token))
        .andExpect(jsonPath("$.data.total").value(1))
        .andExpect(jsonPath("$.data.items[0].kolUsername").value("amybeauty"));
    mvc.perform(get(LIB).param("keyword", "wellness").header(TOKEN, token))
        .andExpect(jsonPath("$.data.total").value(1));
    mvc.perform(get(LIB).param("category", "HEALTH_SUPPLEMENTS").header(TOKEN, token))
        .andExpect(jsonPath("$.data.total").value(1))
        .andExpect(jsonPath("$.data.items[0].kolUsername").value("healthnick"));
    mvc.perform(get(LIB).param("category", "BEAUTY_PERSONAL_CARE").header(TOKEN, token))
        .andExpect(jsonPath("$.data.total").value(1));
    mvc.perform(get(LIB).param("outreachStatus", "NOT_CONTACTED").header(TOKEN, token))
        .andExpect(jsonPath("$.data.total").value(1));
    mvc.perform(get(LIB).param("followUpOwner", "carol").header(TOKEN, token))
        .andExpect(jsonPath("$.data.total").value(1));
    mvc.perform(get(LIB).param("platform", "YOUTUBE").header(TOKEN, token))
        .andExpect(jsonPath("$.data.total").value(0));
  }

  @Test
  void shouldRefuseOtherCompanyCreatorAndCountTheSameCreatorPerCompany() throws Exception {
    String mine = createOk(library.token(), "shared", "Amy BD");
    // The same creator may exist in another company.
    create(other.token(), profile("shared", "Other BD")).andExpect(status().isOk());
    mvc.perform(get(LIB + "/" + mine).header(TOKEN, other.token()))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.errorCode").value("COMMON_NOT_FOUND"));
    mvc.perform(get(LIB).header(TOKEN, other.token())).andExpect(jsonPath("$.data.total").value(1));
    mvc.perform(delete(LIB + "/" + mine).header(TOKEN, other.token()))
        .andExpect(status().isNotFound());
  }

  @Test
  void shouldRefuseContentOfAnotherCreator() throws Exception {
    String token = library.token();
    String first = createOk(token, "one", "Amy BD");
    String second = createOk(token, "two", "Amy BD");
    String created =
        mvc.perform(
                post(LIB + "/" + first + "/contents")
                    .header(TOKEN, token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(content("2026-10-02"))))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    String contentId = json.readTree(created).at("/data/id").asText();
    // Addressing that record under another creator is a 404, not an edit of the first creator.
    mvc.perform(
            put(LIB + "/" + second + "/contents/" + contentId)
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(content("2026-10-03"))))
        .andExpect(status().isNotFound());
    mvc.perform(delete(LIB + "/" + second + "/contents/" + contentId).header(TOKEN, token))
        .andExpect(status().isNotFound());
  }

  @Test
  void shouldAllowDeleteOnlyForSuperAdmin_andRemoveContentWithTheCreator() throws Exception {
    String token = library.token();
    String id = createOk(token, "gone", "Amy BD");
    mvc.perform(
            post(LIB + "/" + id + "/contents")
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(content("2026-10-02"))))
        .andExpect(status().isOk());
    // A staff account with both library codes cannot delete, but may read and edit.
    long staff =
        CompanySessions.createStaff(
            mvc,
            json,
            token,
            PASSWORD,
            "staff-" + suffix,
            null,
            null,
            List.of("kol-library:view", "kol-library:edit"));
    String staffToken = CompanySessions.login(mvc, json, "staff-" + suffix, PASSWORD);
    mvc.perform(get(LIB + "/" + id).header(TOKEN, staffToken)).andExpect(status().isOk());
    mvc.perform(delete(LIB + "/" + id).header(TOKEN, staffToken))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.errorCode").value("AUTH_FORBIDDEN"));
    // A staff account with view only cannot write.
    CompanySessions.createStaff(
        mvc, json, token, PASSWORD, "viewer-" + suffix, null, null, List.of("kol-library:view"));
    String viewerToken = CompanySessions.login(mvc, json, "viewer-" + suffix, PASSWORD);
    create(viewerToken, profile("blocked", "Amy BD"))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.errorCode").value("AUTH_FORBIDDEN"));
    mvc.perform(get(LIB + "/" + id).header(TOKEN, viewerToken)).andExpect(status().isOk());

    mvc.perform(delete(LIB + "/" + id).header(TOKEN, token)).andExpect(status().isOk());
    // Soft delete (standard 04) and, with it, the creator's content records.
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM crm_library_kol WHERE is_deleted = FALSE", Integer.class))
        .isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM crm_library_kol_content WHERE is_deleted = FALSE",
                Integer.class))
        .isZero();
    mvc.perform(get(LIB + "/" + id).header(TOKEN, token)).andExpect(status().isNotFound());
    assertThat(staff).isPositive();
  }

  @Test
  void shouldJudgeTheRoleInTheCompanyOfTheToken_whenTheAccountBelongsToTwoCompanies()
      throws Exception {
    // One person, staff in the library company with both library codes (may edit, may not delete)
    // and staff of a distribution company. The role must come from the company the token works in,
    // never from the account's last company (ADR-022, requirement P1-15).
    String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 6);
    String multi = "two-" + suffix;
    String id = createOk(library.token(), "tgt" + suffix, "Amy BD");
    CompanySessions.OpenedCompany distribution =
        CompanySessions.openCompany(
            mvc, json, PASSWORD, "dist" + suffix, "dist-admin-" + suffix, "DISTRIBUTION");
    long userId =
        CompanySessions.createStaff(
            mvc, json, distribution.token(), PASSWORD, multi, "OPERATOR", "ALL", null);
    mvc.perform(
            post("/admin-api/platform/tenants/" + library.tenantId() + "/members")
                .header(TOKEN, platform)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("userId", userId, "role", "STAFF"))))
        .andExpect(status().isOk());
    mvc.perform(
            put("/admin-api/system/users/" + userId + "/permissions")
                .header(TOKEN, library.token())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "permissions",
                            List.of("kol-library:view", "kol-library:edit"),
                            "dataScope",
                            "ALL"))))
        .andExpect(status().isOk());

    String token = CompanySessions.login(mvc, json, multi, PASSWORD);
    // Logged in at home in the distribution company (its last company), then switched to the
    // library.
    mvc.perform(get("/admin-api/kol-library/kols").header(TOKEN, token))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.errorCode").value("AUTH_EDITION_FORBIDDEN"));
    mvc.perform(
            post("/admin-api/auth/company")
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"tenantId\":\"" + library.tenantId() + "\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.role").value("STAFF"));
    mvc.perform(get(LIB).header(TOKEN, token)).andExpect(status().isOk());
    // The role is the one in this company: 403, not a deletion borrowed from another company.
    mvc.perform(delete(LIB + "/" + id).header(TOKEN, token))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.errorCode").value("AUTH_FORBIDDEN"));
    assertThat(
            jdbc.queryForObject(
                "SELECT is_deleted FROM crm_library_kol WHERE id = ?",
                Boolean.class,
                Long.parseLong(id)))
        .isFalse();
  }

  @Test
  void shouldStoreTheProfileUrlExactly_asTyped() throws Exception {
    String token = library.token();
    String url = "https://www.tiktok.com/@t143_beauty_probe";
    var body = profile("urlprobe", "Amy BD");
    body.put("profileUrl", url);
    String created =
        create(token, body)
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    String id = json.readTree(created).at("/data/id").asText();
    assertThat(json.readTree(created).at("/data/profileUrl").asText()).isEqualTo(url);
    assertThat(
            jdbc.queryForObject(
                "SELECT profile_url FROM crm_library_kol WHERE id = ?",
                String.class,
                Long.parseLong(id)))
        .isEqualTo(url);
    // A link that is not http(s) is refused rather than stored.
    var invalid = profile("badlink", "Amy BD");
    invalid.put("profileUrl", "http ://www.tiktok.com/@bad");
    create(token, invalid).andExpect(status().isBadRequest());
  }

  @Test
  void shouldAllowTheSameCreatorAgain_afterItWasDeleted() throws Exception {
    String token = library.token();
    String id = createOk(token, "again", "Amy BD");
    mvc.perform(delete(LIB + "/" + id).header(TOKEN, token)).andExpect(status().isOk());
    create(token, profile("again", "Amy BD")).andExpect(status().isOk());
  }

  @Test
  void shouldRejectInvalidInput_withAValidationAnswer() throws Exception {
    String token = library.token();
    var noId = profile("", "Amy BD");
    create(token, noId).andExpect(status().isBadRequest());
    var onlyAt = profile("@", "Amy BD");
    create(token, onlyAt).andExpect(status().isBadRequest());
    var noFollowers = profile("nofollowers", "Amy BD");
    noFollowers.remove("followers");
    create(token, noFollowers).andExpect(status().isBadRequest());
    var noUrl = profile("nourl", "Amy BD");
    noUrl.remove("profileUrl");
    create(token, noUrl).andExpect(status().isBadRequest());
    var unknownCategory = profile("badcat", "Amy BD");
    unknownCategory.put("categories", List.of("NOT_A_CATEGORY"));
    create(token, unknownCategory).andExpect(status().isBadRequest());
    var noOwner = profile("noowner", " ");
    create(token, noOwner).andExpect(status().isBadRequest());
    var negative = profile("negative", "Amy BD");
    negative.put("followers", -1);
    create(token, negative).andExpect(status().isBadRequest());
    var badRate = profile("badrate", "Amy BD");
    badRate.put("engagementRate", "100.01");
    create(token, badRate).andExpect(status().isBadRequest());
    var badUrl = profile("badurl", "Amy BD");
    badUrl.put("profileUrl", "not a url");
    create(token, badUrl).andExpect(status().isBadRequest());
    create(token, profile("ok", "Amy BD")).andExpect(status().isOk());
  }

  @Test
  void shouldWriteAnAuditRow_perWriteWithoutTheContact() throws Exception {
    String token = library.token();
    String id = createOk(token, "audited", "Amy BD");
    mvc.perform(
            put(LIB + "/" + id + "/follow-up")
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"outreachStatus\":\"COOPERATING\",\"sampleStatus\":\"SHIPPED\","
                        + "\"trackingNo\":\"SF1\"}"))
        .andExpect(status().isOk());
    mvc.perform(get(LIB + "/" + id + "/follow-up-events").header(TOKEN, token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.total").value(1))
        .andExpect(jsonPath("$.data.items[0].outreachStatus").value("COOPERATING"))
        .andExpect(jsonPath("$.data.items[0].sampleStatus").value("SHIPPED"))
        .andExpect(jsonPath("$.data.items[0].recordedAt").exists());
    mvc.perform(get(LIB + "/" + id + "/follow-up-events").header(TOKEN, other.token()))
        .andExpect(status().isNotFound());
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () ->
                assertThat(
                        jdbc.queryForList(
                            "SELECT action FROM sys_oper_log WHERE module = 'Kol library' AND tenant_id = ?",
                            String.class,
                            library.tenantId()))
                    .contains("Create", "Update follow-up"));
    List<String> params =
        jdbc.queryForList(
            "SELECT request_params FROM sys_oper_log WHERE module = 'Kol library' AND action = 'Create' AND tenant_id = ?",
            String.class,
            library.tenantId());
    assertThat(params).isNotEmpty();
    assertThat(params.getFirst()).doesNotContain("555 0100");
  }

  @Test
  void shouldKeepCategoriesAndCooperationStage_ofRowsWrittenBeforeTheRevision() throws Exception {
    String token = library.token();
    String id = createOk(token, "legacy", "Amy BD");
    // A row of task 143 still carrying a cooperation stage and no follow-up remark.
    jdbc.update(
        "UPDATE crm_library_kol SET cooperation_stage = 'REPEAT_INVESTMENT', follow_up_remark = NULL"
            + " WHERE id = ?",
        Long.parseLong(id));
    var edit = profile("legacy", "Bob BD");
    edit.put("grade", "S");
    mvc.perform(
            put(LIB + "/" + id)
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(edit)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.cooperationStage").doesNotExist())
        .andExpect(jsonPath("$.data.followUpRemark").value("first remark"));
    mvc.perform(
            put(LIB + "/" + id + "/follow-up")
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"outreachStatus\":\"REPLIED\",\"sampleStatus\":\"SHIPPED\"}"))
        .andExpect(status().isOk());
    Map<String, Object> stored =
        jdbc.queryForMap(
            "SELECT cooperation_stage, categories::text AS categories FROM crm_library_kol"
                + " WHERE id = ?",
            Long.parseLong(id));
    assertThat(stored.get("cooperation_stage")).isEqualTo("REPEAT_INVESTMENT");
    assertThat(stored.get("categories").toString()).contains("BEAUTY_PERSONAL_CARE", "HOME_DAILY");
  }

  @Test
  void shouldSaveWithoutCategoriesAndOutreach_andWriteTheFollowUpRemarkEverywhere()
      throws Exception {
    String token = library.token();
    var minimal = profile("minimal", "Amy BD");
    minimal.put("categories", List.of());
    minimal.remove("outreachStatus");
    String id =
        json.readTree(
                create(token, minimal)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.categories.length()").value(0))
                    .andExpect(jsonPath("$.data.outreachStatus").value("NOT_CONTACTED"))
                    .andExpect(jsonPath("$.data.followUpRemark").value("first remark"))
                    .andReturn()
                    .getResponse()
                    .getContentAsString())
            .at("/data/id")
            .asText();
    // The table itself accepts an empty category array (the old "at least one" check is gone).
    assertThat(
            jdbc.queryForObject(
                "SELECT categories::text FROM crm_library_kol WHERE id = ?",
                String.class,
                Long.parseLong(id)))
        .isEqualTo("[]");
    // An edit that leaves the outreach out keeps it; the follow-up remark is replaced.
    jdbc.update(
        "UPDATE crm_library_kol SET outreach_status = 'REPLIED' WHERE id = ?", Long.parseLong(id));
    var edit = profile("minimal", "Amy BD");
    edit.remove("outreachStatus");
    edit.put("followUpRemark", "edited remark");
    mvc.perform(
            put(LIB + "/" + id)
                .header(TOKEN, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(edit)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.outreachStatus").value("REPLIED"))
        .andExpect(jsonPath("$.data.followUpRemark").value("edited remark"));
    // The list returns the eight columns' data, not the remark or the change time.
    mvc.perform(get(LIB).param("keyword", "minimal").header(TOKEN, token))
        .andExpect(jsonPath("$.data.items[0].followers").value(12000))
        .andExpect(jsonPath("$.data.items[0].grade").value("A"))
        .andExpect(jsonPath("$.data.items[0].categories.length()").value(2))
        .andExpect(jsonPath("$.data.items[0].outreachStatus").value("REPLIED"))
        .andExpect(jsonPath("$.data.items[0].sampleStatus").exists())
        .andExpect(jsonPath("$.data.items[0].followUpOwner").value("Amy BD"))
        .andExpect(jsonPath("$.data.items[0].cooperationStage").doesNotExist())
        .andExpect(jsonPath("$.data.items[0].updateTime").doesNotExist());
    // The operation log is written asynchronously, so wait for the row instead of racing it.
    List<String> params = List.of();
    for (int attempt = 0; attempt < 20 && params.isEmpty(); attempt++) {
      if (attempt > 0) {
        Thread.sleep(50);
      }
      params =
          jdbc.queryForList(
              "SELECT request_params FROM sys_oper_log WHERE module = 'Kol library'", String.class);
    }
    assertThat(params).isNotEmpty().noneMatch(p -> p.contains("edited remark"));
  }

  @Test
  void shouldFilterTheList_byPlatformAndCountryToo() throws Exception {
    String token = library.token();
    createOk(token, "usone", "Amy BD");
    var uk = profile("ukone", "Amy BD");
    uk.put("countryCode", "GB");
    uk.put("platform", "INSTAGRAM");
    create(token, uk).andExpect(status().isOk());
    mvc.perform(get(LIB).param("countryCode", "GB").header(TOKEN, token))
        .andExpect(jsonPath("$.data.total").value(1))
        .andExpect(jsonPath("$.data.items[0].kolUsername").value("ukone"));
    mvc.perform(get(LIB).param("platform", "TIKTOK").header(TOKEN, token))
        .andExpect(jsonPath("$.data.total").value(1))
        .andExpect(jsonPath("$.data.items[0].kolUsername").value("usone"));
  }
}
