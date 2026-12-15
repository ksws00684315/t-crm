package com.tcrm.admin.system.api;

/** A member remains active but no longer holds the BD post in this company. */
public record BdRoleRemovedEvent(long tenantId, long userId, long actorId) {}
