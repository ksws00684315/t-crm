<script setup lang="ts">
import PermissionChoices from "../post-template/PermissionChoices.vue";
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import type { CompanyEdition } from "@/api/types";
import type { PermissionChoice } from "@/utils/permission";
import {
  groupPermissions,
  permissionGroupLabel,
  permissionGroupOrder,
  permissionText,
  togglePermission
} from "@/utils/permission";

defineOptions({ name: "PermissionPicker" });

const props = withDefaults(
  defineProps<{
    items: PermissionChoice[];
    modelValue: string[];
    /** Groups in the order of the current company's edition (a creator library first). */
    edition?: CompanyEdition;
  }>(),
  { edition: "DISTRIBUTION" }
);

const emit = defineEmits<{
  (event: "update:modelValue", value: string[]): void;
}>();

const { t, locale } = useI18n();

const groups = computed(() => {
  void locale.value;
  const selected = new Set(props.modelValue);
  return groupPermissions(props.items, permissionGroupOrder(props.edition)).map(group => {
    const codes = group.items.map(item => item.code);
    const picked = codes.filter(code => selected.has(code)).length;
    return {
      group: group.group,
      label: permissionGroupLabel(group.group),
      codes,
      allChecked: codes.length > 0 && picked === codes.length,
      partial: picked > 0 && picked < codes.length,
      items: group.items.map(item => ({
        code: item.code,
        name: permissionText(item.code, "name"),
        desc: permissionText(item.code, "desc"),
        checked: selected.has(item.code)
      }))
    };
  });
});

function isChecked(value: unknown): boolean {
  return value === true;
}

function toggleOne(code: string, checked: boolean): void {
  emit("update:modelValue", togglePermission(props.modelValue, code, checked));
}

function toggleGroup(codes: readonly string[], checked: boolean): void {
  let next = [...props.modelValue];
  for (const code of codes) {
    next = togglePermission(next, code, checked);
  }
  emit("update:modelValue", next);
}
</script>

<template>
  <div class="perm-picker">
    <section v-for="group in groups" :key="group.group" class="perm-group">
      <div class="perm-group__head">
        <span class="perm-group__title">{{ group.label }}</span>
        <el-checkbox
          :model-value="group.allChecked"
          :indeterminate="group.partial"
          :data-test="`perm-all-${group.group}`"
          @change="toggleGroup(group.codes, isChecked($event))"
        >
          {{ t("user.selectAll") }}
        </el-checkbox>
      </div>
      <PermissionChoices :items="group.items" test-prefix="perm" @toggle="toggleOne" />
    </section>
    <p class="perm-exclusive" data-test="dependencies">
      {{ t("user.permissionDependencies") }}
    </p>
    <p class="perm-exclusive" data-test="exclusive">
      <strong>{{ t("user.exclusiveTitle") }}</strong>
      {{ t("user.exclusiveItems") }}
    </p>
  </div>
</template>

<style scoped>
.perm-group {
  display: grid;
  grid-template-columns: 150px minmax(0, 1fr);
  gap: var(--tcrm-space-4);
  padding: var(--tcrm-space-3) 0;
  border-top: 1px solid var(--el-border-color-lighter);
}
.perm-group__head {
  display: flex;
  align-items: flex-start;
  flex-direction: column;
}
.perm-group__title {
  font-weight: 600;
  line-height: 32px;
}
.perm-group__head :deep(.el-checkbox) {
  margin: 0;
}
@media (max-width: 767px) {
  .perm-group {
    grid-template-columns: minmax(0, 1fr);
    gap: var(--tcrm-space-2);
  }
  .perm-group__head {
    flex-direction: row;
    justify-content: space-between;
    align-items: center;
  }
}
.perm-exclusive {
  margin: 8px 0 0;
  color: var(--el-text-color-secondary);
  font-size: var(--tcrm-font-size-body);
  line-height: 22px;
}
</style>
