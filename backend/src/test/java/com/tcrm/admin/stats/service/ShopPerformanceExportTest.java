package com.tcrm.admin.stats.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.tcrm.admin.security.api.DataScope;
import com.tcrm.admin.shared.PageResult;
import com.tcrm.admin.stats.service.ShopPerformanceService.ShopPerformanceDTO;
import com.tcrm.admin.stats.service.ShopPerformanceService.ShopRankDTO;
import com.tcrm.admin.stats.service.StatsOverviewService.AppliedFiltersDTO;
import com.tcrm.admin.stats.service.StatsOverviewService.MetaDTO;
import com.tcrm.admin.task.service.ExcelFiles;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.Test;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.context.support.ResourceBundleMessageSource;

class ShopPerformanceExportTest {
  @Test
  void writesBoardSpecificColumnsAndKeepsUnavailableCellsBlank() throws Exception {
    var day = LocalDate.of(2026, 11, 3);
    var period = new StatsPeriod(day, day);
    var meta =
        new MetaDTO(
            period,
            period.previous(),
            "Asia/Shanghai",
            new AppliedFiltersDTO(null, null, null, "WEIDIAN"),
            DataScope.ALL,
            null);
    var m =
        new StatsOverviewService.MetricsDTO(
            1,
            3,
            new BigDecimal("6164.36"),
            new BigDecimal("200.00"),
            new BigDecimal("1499.65"),
            new BigDecimal("5964.36"),
            0,
            null,
            null,
            null);
    var row =
        new AnalyticsRankingService.Row(
            "1",
            "=item",
            "CODE",
            "Shop",
            true,
            List.of("handle"),
            1L,
            1L,
            1,
            2L,
            1L,
            0L,
            0L,
            null,
            null,
            m,
            null,
            "source-1",
            "TikTok",
            2L,
            new BigDecimal("0.15"),
            "PROMOTING",
            new AnalyticsRankingService.BestCreator(
                901L, "Best example", new BigDecimal("80"), "KOL-EXAMPLE"),
            new BigDecimal("8.25"),
            new BigDecimal("75.00"),
            new BigDecimal("87.34"),
            3L,
            4L,
            new AnalyticsRankingService.CreatorMoney(
                new BigDecimal("12.34"),
                new BigDecimal("5.00"),
                new BigDecimal("50.98"),
                null,
                null));
    var result =
        new AnalyticsRankingService.Result(
            meta,
            null,
            null,
            null,
            new PageResult<>(List.of(row), 50, 2, 20),
            List.of(),
            "units",
            "asc",
            "item");
    var messages = new ResourceBundleMessageSource();
    messages.setBasename("messages");
    messages.setDefaultEncoding("UTF-8");
    var service = new ShopPerformanceExport(new ExcelFiles(), messages);
    LocaleContextHolder.setLocale(Locale.ENGLISH);
    try {
      for (var board : AnalyticsRankingService.Board.values()) {
        try (var book =
            WorkbookFactory.create(new ByteArrayInputStream(service.currentPage(board, result)))) {
          var sheet = book.getSheetAt(0);
          assertThat(sheet.getRow(2).getCell(9).getStringCellValue()).isEqualTo("item");
          var data = sheet.getRow(sheet.getLastRowNum());
          var header = sheet.getRow(data.getRowNum() - 1);
          var labels = new java.util.ArrayList<String>();
          header.forEach(cell -> labels.add(cell.getStringCellValue()));
          assertThat(data.getLastCellNum()).isEqualTo(header.getLastCellNum());
          int refundColumn =
              switch (board) {
                case PRODUCT -> 9;
                case CREATOR -> 6;
                case INVITER -> 5;
              };
          assertThat(data.getCell(refundColumn).getStringCellValue()).isEqualTo("200.00");
          if (board == AnalyticsRankingService.Board.PRODUCT) {
            assertThat(data.getCell(1).getStringCellValue()).isEqualTo("'=item");
            assertThat(labels)
                .containsExactly(
                    "Rank",
                    "Product",
                    "Original Product ID",
                    "Shops selling",
                    "Selling / linked creators",
                    "Units",
                    "Order count",
                    "Refunded units",
                    "Sales (CNY)",
                    "Payment cohort refunds (CNY)",
                    "Net sales (CNY)");
            assertThat(data.getCell(0).getStringCellValue()).isEqualTo("1");
            assertThat(data.getCell(2).getStringCellValue()).isEqualTo("source-1");
            assertThat(data.getCell(3).getStringCellValue()).isEqualTo("3");
            assertThat(data.getCell(4).getStringCellValue()).isEqualTo("0 / 4");
            assertThat(data.getCell(7).getStringCellValue()).isEmpty();
          } else if (board == AnalyticsRankingService.Board.CREATOR) {
            assertThat(labels)
                .containsExactly(
                    "Creator / social / ID",
                    "Inviter / relationship",
                    "Order count",
                    "Units",
                    "Links with sales",
                    "Sales (CNY)",
                    "Payment cohort refunds (CNY)",
                    "Net sales (CNY)",
                    "Average order amount (CNY)",
                    "Successful refund rate",
                    "Creator commission rate",
                    "Estimated commission (CNY)");
            assertThat(data.getCell(0).getStringCellValue())
                .isEqualTo("'=item (TikTok) / handle / CODE");
            assertThat(data.getCell(1).getStringCellValue()).isEqualTo("Shop / Promoting");
            assertThat(data.getCell(4).getStringCellValue()).isEqualTo("2");
            assertThat(data.getCell(10).getStringCellValue()).isEqualTo("15%");
            assertThat(data.getCell(11).getStringCellValue()).isEqualTo("12.34");
          } else {
            assertThat(labels)
                .containsExactly(
                    "Inviter",
                    "Status",
                    "Active creators / lifetime invites",
                    "Units",
                    "Sales (CNY)",
                    "Payment cohort refunds (CNY)",
                    "Net sales (CNY)",
                    "Successful refund rate",
                    "Average order amount (CNY)",
                    "Total estimated commission (CNY)",
                    "Prepayments paid out (CNY)",
                    "Total paid out (CNY)",
                    "Top creator",
                    "Top creator net sales (CNY)");
            assertThat(data.getCell(0).getStringCellValue()).isEqualTo("'=item / CODE");
            assertThat(data.getCell(2).getStringCellValue()).isEqualTo("1 / 2");
            assertThat(data.getCell(9).getStringCellValue()).isEqualTo("8.25");
            assertThat(data.getCell(10).getStringCellValue()).isEqualTo("75.00");
            assertThat(data.getCell(11).getStringCellValue()).isEqualTo("87.34");
            assertThat(data.getCell(12).getStringCellValue()).isEqualTo("Best example");
            assertThat(data.getCell(13).getStringCellValue()).isEqualTo("80");
          }
        }
      }
    } finally {
      LocaleContextHolder.resetLocaleContext();
    }
  }

  @Test
  void shouldLeavePrepayAndTotalExpenseCellsBlank_whenInviterExpensesAreNull() throws Exception {
    var day = LocalDate.of(2026, 11, 3);
    var period = new StatsPeriod(day, day);
    var meta =
        new MetaDTO(
            period,
            period.previous(),
            "Asia/Shanghai",
            new AppliedFiltersDTO(1L, null, null, "WEIDIAN"),
            DataScope.ALL,
            null);
    var m =
        new StatsOverviewService.MetricsDTO(
            1,
            3,
            new BigDecimal("100.00"),
            BigDecimal.ZERO,
            new BigDecimal("10.00"),
            new BigDecimal("90.00"),
            0,
            null,
            null,
            null);
    var row =
        new AnalyticsRankingService.Row(
            "9",
            "BD",
            "BD-9",
            null,
            true,
            List.of(),
            9L,
            null,
            1,
            2L,
            1L,
            1L,
            1L,
            null,
            null,
            m,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            new BigDecimal("8.25"),
            null,
            null,
            null,
            null,
            null);
    var result =
        new AnalyticsRankingService.Result(
            meta,
            null,
            null,
            null,
            new PageResult<>(List.of(row), 1, 1, 20),
            List.of(),
            "netSalesAmount",
            "desc",
            null);
    var messages = new ResourceBundleMessageSource();
    messages.setBasename("messages");
    messages.setDefaultEncoding("UTF-8");
    LocaleContextHolder.setLocale(Locale.ENGLISH);
    byte[] bytes;
    try {
      bytes =
          new ShopPerformanceExport(new ExcelFiles(), messages)
              .currentPage(AnalyticsRankingService.Board.INVITER, result);
    } finally {
      LocaleContextHolder.resetLocaleContext();
    }
    try (var book = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
      var sheet = book.getSheetAt(0);
      var data = sheet.getRow(sheet.getLastRowNum());
      assertThat(data.getCell(10).getStringCellValue()).isEmpty();
      assertThat(data.getCell(11).getStringCellValue()).isEmpty();
      assertThat(data.getCell(9).getStringCellValue()).isEqualTo("8.25");
    }
  }

  @Test
  void writesFilterMetadataAboveEscapedRowsAndDoesNotIncludeOtherPages() throws Exception {
    var day = LocalDate.of(2026, 11, 3);
    var period = new StatsPeriod(day, day);
    var meta =
        new MetaDTO(
            period,
            period.previous(),
            "Asia/Shanghai",
            new AppliedFiltersDTO(1L, null, null, "WEIDIAN"),
            DataScope.OWN,
            null);
    var row =
        new ShopRankDTO(
            1L,
            "=cmd",
            "SHOP-1",
            1,
            null,
            null,
            0,
            0,
            0,
            0,
            0,
            0,
            new BigDecimal("100"),
            new BigDecimal("30"),
            new BigDecimal("80"),
            null,
            new BigDecimal("0.125"),
            null,
            null);
    var result =
        new ShopPerformanceDTO(
            meta,
            null,
            null,
            null,
            new PageResult<>(List.of(row), 50, 3, 20),
            List.of(),
            "netSalesAmount",
            "desc");
    var messages = new ResourceBundleMessageSource();
    messages.setBasename("messages");
    messages.setDefaultEncoding("UTF-8");
    byte[] bytes;
    LocaleContextHolder.setLocale(Locale.ENGLISH);
    try {
      bytes = new ShopPerformanceExport(new ExcelFiles(), messages).currentPage(result);
    } finally {
      LocaleContextHolder.resetLocaleContext();
    }
    try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
      var sheet = workbook.getSheetAt(0);
      assertThat(sheet.getRow(0).getCell(1).getStringCellValue()).isEqualTo("2026-11-03");
      assertThat(sheet.getRow(3).getCell(1).getStringCellValue()).contains("+08:00");
      assertThat(sheet.getRow(8).getCell(0).getStringCellValue()).isEqualTo("Shop code");
      assertThat(sheet.getRow(9).getCell(1).getCellType()).isEqualTo(CellType.STRING);
      assertThat(sheet.getRow(9).getCell(1).getStringCellValue()).isEqualTo("'=cmd");
      assertThat(sheet.getRow(8).getCell(11).getStringCellValue())
          .isEqualTo("Successful refund rate");
      assertThat(sheet.getRow(8).getCell(9).getStringCellValue())
          .isEqualTo("Payment cohort refunds (CNY)");
      assertThat(sheet.getRow(9).getCell(9).getStringCellValue()).isEqualTo("20");
      assertThat(sheet.getRow(9).getCell(11).getStringCellValue()).isEqualTo("12.5%");
      assertThat(sheet.getLastRowNum()).isEqualTo(9);
    }
  }
}
