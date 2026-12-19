package com.tcrm.admin.task.api;

import java.util.List;

public interface ItemIdSheetApi {
  List<String> readItemIds(ImportFileDTO file);
}
