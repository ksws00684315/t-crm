<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import type { LibraryGrade } from "@/api/kol-library/kol";
import { libraryOptionLabel } from "@/utils/kol-library";

const props = defineProps<{ grade: LibraryGrade; expanded?: boolean }>();
const { t } = useI18n();

const tones = {
  S: "warning",
  A: "info",
  B: "success",
  C: "info",
  HEAD: "warning",
  MID: "info",
  TAIL: "info",
  LV3: "warning",
  LV2: "info",
  LV1: "info"
} as const;

const label = computed(() => {
  const grade = libraryOptionLabel("grade", props.grade);
  return props.expanded && props.grade.length === 1
    ? t("library.detailLayout.gradeBadge", { grade })
    : grade;
});
</script>

<template>
  <el-tag
    size="small"
    :type="tones[grade]"
    class="library-grade-tag"
    :class="{ 'library-grade-tag--accent': grade === 'A' || grade === 'MID' || grade === 'LV2' }"
  >
    {{ label }}
  </el-tag>
</template>

<style scoped>
.library-grade-tag {
  font-weight: 600;
}
.library-grade-tag--accent {
  --el-tag-text-color: var(--tcrm-color-library-violet);
  --el-tag-bg-color: color-mix(in srgb, var(--el-tag-text-color) 8%, var(--tcrm-color-card));
  --el-tag-border-color: color-mix(in srgb, var(--el-tag-text-color) 19%, var(--tcrm-color-card));
}
</style>
