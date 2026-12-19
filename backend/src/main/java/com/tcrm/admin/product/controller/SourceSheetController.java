package com.tcrm.admin.product.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import com.tcrm.admin.shared.R;
import com.tcrm.admin.task.api.ImportFileDTO;
import com.tcrm.admin.task.api.ItemIdSheetApi;
import java.io.IOException;
import java.util.List;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/admin-api/product/products")
public class SourceSheetController {
  private final ItemIdSheetApi sheets;

  public SourceSheetController(ItemIdSheetApi sheets) {
    this.sheets = sheets;
  }

  @PostMapping("/parse-ids")
  @SaCheckPermission("product:edit")
  public R<List<String>> parse(@RequestParam("file") MultipartFile file) {
    try {
      return R.ok(
          sheets.readItemIds(
              new ImportFileDTO(
                  file.getOriginalFilename(), file.getContentType(), file.getBytes())));
    } catch (IOException e) {
      throw new BusinessException(ErrorCode.TASK_FILE_INVALID);
    }
  }
}
