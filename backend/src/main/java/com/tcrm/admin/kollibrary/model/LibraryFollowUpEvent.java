package com.tcrm.admin.kollibrary.model;

import java.time.Instant;
import java.time.LocalDate;

/** A follow-up as recorded, with null timestamp and operator for legacy snapshots. */
public record LibraryFollowUpEvent(
    Long id,
    Instant recordedAt,
    LocalDate contactDate,
    String actor,
    String outreachStatus,
    String sampleStatus,
    String remark) {}
