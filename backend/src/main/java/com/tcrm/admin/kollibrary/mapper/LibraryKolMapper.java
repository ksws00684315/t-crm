package com.tcrm.admin.kollibrary.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.tcrm.admin.kollibrary.model.LibraryFollowUpEvent;
import com.tcrm.admin.kollibrary.model.LibraryKolDO;
import java.time.Instant;
import java.time.LocalDate;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** Creator profiles of the library; the tenant line adds the company predicate. */
@Mapper
public interface LibraryKolMapper extends BaseMapper<LibraryKolDO> {
  @Select(
      """
      SELECT id, recorded_at, contact_date, actor, outreach_status, sample_status, remark
      FROM crm_library_follow_up_event
      WHERE tenant_id = #{tenantId} AND kol_id = #{kolId}
      ORDER BY id DESC
      """)
  IPage<LibraryFollowUpEvent> followUpEvents(
      Page<LibraryFollowUpEvent> page,
      @Param("tenantId") Long tenantId,
      @Param("kolId") Long kolId);

  @Insert(
      """
      INSERT INTO crm_library_follow_up_event
        (tenant_id, kol_id, recorded_at, contact_date, actor, outreach_status, sample_status, remark)
      VALUES (#{tenantId}, #{kolId}, #{time}, #{date}, #{actor}, #{outreach}, #{sample}, #{remark})
      """)
  int addFollowUpEvent(
      @Param("tenantId") Long tenantId,
      @Param("kolId") Long kolId,
      @Param("time") Instant time,
      @Param("date") LocalDate date,
      @Param("actor") String actor,
      @Param("outreach") String outreach,
      @Param("sample") String sample,
      @Param("remark") String remark);
}
