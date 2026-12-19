package com.tcrm.admin.system.api;

import com.tcrm.admin.security.api.DataScope;
import com.tcrm.admin.security.api.PostTemplate;
import com.tcrm.admin.security.api.Role;

/**
 * Administrator seen as a BD (business development) owner; never carries credentials.
 *
 * @param id administrator ID
 * @param username login name
 * @param nickname display name
 * @param usable true when the account is enabled, staff, OWN scope, and has {@code kol:edit}
 * @param postTemplate current company post, independent of configured permissions
 * @param enabled true when the account and company membership are enabled
 */
public record BdUserDTO(
    Long id,
    String username,
    String nickname,
    boolean usable,
    Role role,
    DataScope dataScope,
    boolean enabled,
    PostTemplate postTemplate) {
  public BdUserDTO(
      Long id,
      String username,
      String nickname,
      boolean usable,
      Role role,
      DataScope dataScope,
      boolean enabled) {
    this(id, username, nickname, usable, role, dataScope, enabled, null);
  }

  public BdUserDTO(
      Long id, String username, String nickname, boolean usable, Role role, DataScope dataScope) {
    this(id, username, nickname, usable, role, dataScope, usable);
  }

  /** Existing BD assignments survive permission changes. Keep non-BD eligibility unchanged. */
  public boolean activeOwner() {
    return usable || (enabled && role == Role.STAFF && postTemplate == PostTemplate.BD);
  }

  public BdUserDTO(Long id, String username, String nickname, boolean usable) {
    this(id, username, nickname, usable, null, null, usable);
  }
}
