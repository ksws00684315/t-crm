package com.tcrm.admin.kollibrary;

import static org.assertj.core.api.Assertions.assertThat;

import com.tcrm.admin.kollibrary.model.LibraryGrade;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class LibraryGradeTest {
  @ParameterizedTest
  @CsvSource({
    "s,S",
    "A,A",
    "B,B",
    "C,C",
    "头部达人,HEAD",
    "腰部达人,MID",
    "尾部达人,TAIL",
    "LV1,LV1",
    "LV 2,LV2",
    "lv　3,LV3"
  })
  void shouldRecognizeAllSupportedGradeLabels(String label, LibraryGrade expected) {
    assertThat(LibraryGrade.parse(label)).contains(expected);
  }
}
