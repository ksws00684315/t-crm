package com.tcrm.admin.integration.controller;

/** Fixed acknowledgement Weidian expects from the push endpoint (ADR-041 §5). */
public record WeidianPushAckVO(String status) {}
