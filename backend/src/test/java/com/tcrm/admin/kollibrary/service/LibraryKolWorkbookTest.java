package com.tcrm.admin.kollibrary.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class LibraryKolWorkbookTest {
  private final LibraryKolService service = mock(LibraryKolService.class);
  private final LibraryKolWorkbook workbook = new LibraryKolWorkbook(service);

  @Test
  void clientHeadersAndSampleValuesRoundTripOnFirstSheet() throws Exception {
    byte[] upload;
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(workbook.template(false)));
        var out = new ByteArrayOutputStream()) {
      var sheet = book.getSheetAt(0);
      assertThat(sheet.getSheetName()).isEqualTo("达人主档");
      assertThat(sheet.getMergedRegion(0).formatAsString()).isEqualTo("G1:H1");
      assertThat(sheet.getRow(0).getCell(6).getStringCellValue()).isEqualTo("达人联系方式");
      var headers = sheet.getRow(1);
      assertThat(headers.getLastCellNum()).isEqualTo((short) 25);
      String[] expected = {
        "达人ID",
        "达人昵称",
        "所属平台",
        "粉丝量",
        "国家站点",
        "主页链接",
        "Wahtsapp",
        "Gmail",
        "达人层级",
        "内容垂类",
        "平均播放量",
        "视频数量",
        "互动率",
        "国家/地区",
        "年龄段",
        "受众年龄占比",
        "受众性别",
        "粉丝性别占比",
        "建联状态",
        "负责人",
        "建联whatsapp",
        "合作条件备注",
        "BD商务备注",
        "CODE码（视频内容CODE）",
        "合作跟进记录"
      };
      for (int column = 0; column < expected.length; column++) {
        assertThat(headers.getCell(column).getStringCellValue()).isEqualTo(expected[column]);
      }
      assertThat(headers.getCell(19).getCellStyle().getFillForegroundColor())
          .isEqualTo(IndexedColors.LIGHT_YELLOW.getIndex());
      assertThat(headers.getCell(15).getCellStyle().getFillForegroundColor())
          .isNotEqualTo(IndexedColors.LIGHT_YELLOW.getIndex());
      assertThat(sheet.getDataValidations()).isEmpty();
      assertThat(book.getSheet("_options")).isNull();
      var sample = book.getSheet("填写示例").getRow(2);
      var row = sheet.createRow(2);
      for (int column = 0; column < expected.length; column++) {
        row.createCell(column).setCellValue(sample.getCell(column).getStringCellValue());
      }
      row.getCell(2).setCellValue("Tiktok");
      row.getCell(4).setCellValue("US美国");
      row.getCell(8).setCellValue("头部达人");
      row.getCell(9).setCellValue("健身运动,时尚穿搭,自定义垂类");
      row.getCell(14).setCellValue("20-25");
      row.getCell(15).setCellValue(0.55);
      row.getCell(16).setCellValue("女");
      row.getCell(17).setCellValue("55%");
      row.getCell(18).setCellValue("已合作");
      book.write(out);
      upload = out.toByteArray();
    }
    var result = workbook.importFile("profiles.xlsx", upload, false);
    assertThat(result.created()).isEqualTo(1);
    assertThat(result.errors()).isEmpty();
    var command = ArgumentCaptor.forClass(LibraryKolCommand.class);
    var extra = ArgumentCaptor.forClass(LibraryKolWorkbook.ProfileFields.class);
    verify(service).createFromWorkbook(command.capture(), extra.capture());
    assertThat(command.getValue().countryCode()).isEqualTo("US");
    assertThat(command.getValue().outreachStatus()).isEqualTo("COOPERATING");
    assertThat(command.getValue().audienceGender()).isEqualTo("MOSTLY_FEMALE");
    assertThat(command.getValue().audienceAgeShare()).isEqualByComparingTo(new BigDecimal("55"));
    assertThat(command.getValue().audienceGenderShare()).isEqualByComparingTo(new BigDecimal("55"));
    assertThat(command.getValue().categories())
        .containsExactly("SPORTS_OUTDOOR", "FASHION_ACCESSORIES");
    assertThat(command.getValue().grade()).isEqualTo("HEAD");
    assertThat(extra.getValue().workbookTier()).isNull();
    assertThat(extra.getValue().workbookAge()).isEqualTo("20-25");
    assertThat(extra.getValue().workbookCategories()).isEqualTo("健身运动,时尚穿搭,自定义垂类");
    assertThat(extra.getValue().videoCount()).isEqualTo(420L);
    assertThat(extra.getValue().contentCode()).isEqualTo("DEMO-001");
  }

  @Test
  void stillImportsPreviouslyDownloadedVerticalTemplate() throws Exception {
    byte[] upload;
    try (var book = new XSSFWorkbook();
        var out = new ByteArrayOutputStream()) {
      var sheet = book.createSheet("达人导入");
      sheet.createRow(1).createCell(0).setCellValue("字段");
      String[] fields = {
        "达人ID（用户名）", "达人名称（昵称）", "所属平台", "粉丝数", "国家站点", "主页链接", "跟进负责人", "自由标签", "样品类型"
      };
      String[] values = {
        "old.creator",
        "Old Creator",
        "TikTok",
        "186200",
        "美国",
        "https://example.com/profile",
        "Demo Owner",
        "测评",
        "GIFT"
      };
      for (int index = 0; index < fields.length; index++) {
        var row = sheet.createRow(index + 2);
        row.createCell(0).setCellValue(fields[index]);
        row.createCell(1).setCellValue(values[index]);
      }
      book.write(out);
      upload = out.toByteArray();
    }
    var result = workbook.importFile("legacy.xlsx", upload, false);
    assertThat(result.created()).isEqualTo(1);
    var command = ArgumentCaptor.forClass(LibraryKolCommand.class);
    verify(service).createFromWorkbook(command.capture(), any());
    assertThat(command.getValue().tags()).containsExactly("测评");
    assertThat(command.getValue().sampleType()).isEqualTo("GIFT");
  }
}
