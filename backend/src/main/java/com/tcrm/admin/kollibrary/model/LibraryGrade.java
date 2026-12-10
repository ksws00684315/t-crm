package com.tcrm.admin.kollibrary.model;

import java.util.Arrays;
import java.util.Optional;

/**
 * Creator grade, rated by hand in phase 1 (requirement 1.2.6 ①; automatic grading is phase 2
 * P2-02).
 */
public enum LibraryGrade implements LibraryOption {
  S("S", "S"),
  A("A", "A"),
  B("B", "B"),
  C("C", "C"),
  HEAD("头部达人", "Head-tier creator"),
  MID("腰部达人", "Mid-tier creator"),
  TAIL("尾部达人", "Tail-tier creator"),
  LV3("LV 3", "LV 3"),
  LV2("LV 2", "LV 2"),
  LV1("LV 1", "LV 1");

  private final String nameZh;
  private final String nameEn;

  LibraryGrade(String nameZh, String nameEn) {
    this.nameZh = nameZh;
    this.nameEn = nameEn;
  }

  /** Accepts stored codes and the labels used in manually filled workbooks. */
  public static Optional<LibraryGrade> parse(String value) {
    if (value == null || value.isBlank()) {
      return Optional.empty();
    }
    String label = value.strip().replaceAll("(?U)\\s+", " ").strip();
    return Arrays.stream(values())
        .filter(
            grade ->
                grade.name().equalsIgnoreCase(label)
                    || grade.nameZh.equalsIgnoreCase(label)
                    || grade.nameEn.equalsIgnoreCase(label))
        .findFirst();
  }

  @Override
  public String nameZh() {
    return nameZh;
  }

  @Override
  public String nameEn() {
    return nameEn;
  }
}
