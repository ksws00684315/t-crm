<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import {
  listLibraryFollowUpEvents,
  type LibraryFollowUpEvent,
  type LibraryKolDetailVO
} from "@/api/kol-library/kol";
import { formatInstantToMinute } from "@/utils/format";
import { libraryOptionLabel, outreachTagType, sampleTagType } from "@/utils/kol-library";

const props = defineProps<{ detail: LibraryKolDetailVO; canEdit: boolean }>();
const emit = defineEmits<{ add: [] }>();
const { t } = useI18n();
const entries = ref<LibraryFollowUpEvent[]>([]);
const total = ref(0);
const page = ref(0);
const pending = ref(false);
const failed = ref(false);
const count = computed(() => total.value + (props.detail.createTime ? 1 : 0));
let sequence = 0;

async function load(next: number): Promise<void> {
  const request = ++sequence;
  pending.value = true;
  failed.value = false;
  try {
    const result = await listLibraryFollowUpEvents(props.detail.id, next);
    if (request !== sequence) return;
    entries.value = next === 1 ? result.items : [...entries.value, ...result.items];
    total.value = Number(result.total);
    page.value = next;
  } catch {
    if (request === sequence) failed.value = true;
  } finally {
    if (request === sequence) pending.value = false;
  }
}

watch(
  () => [props.detail.id, props.detail.updateTime],
  () => {
    entries.value = [];
    total.value = 0;
    page.value = 0;
    void load(1);
  },
  { immediate: true }
);
</script>

<template>
  <aside class="follow-up-timeline">
    <header class="timeline-heading">
      <h2>{{ t("library.detailLayout.title") }}</h2>
      <el-tag v-if="count" size="small" type="info">{{ count }}</el-tag>
      <el-button v-if="canEdit" link type="primary" class="timeline-add" @click="emit('add')">
        {{ t("library.detailLayout.add") }}
      </el-button>
    </header>
    <ol v-loading="pending" class="timeline-list">
      <li v-for="entry in entries" :key="entry.id" class="timeline-item">
        <div class="timeline-meta">
          <time v-if="entry.recordedAt" :datetime="entry.recordedAt">{{
            formatInstantToMinute(entry.recordedAt)
          }}</time>
          <time v-else-if="entry.contactDate" :datetime="entry.contactDate">{{
            entry.contactDate
          }}</time>
          <span v-else>{{ t("library.detailLayout.legacy") }}</span>
          <span v-if="entry.actor">{{ entry.actor }}</span>
        </div>
        <div class="timeline-record">
          <div class="timeline-tags">
            <el-tag
              v-if="entry.outreachStatus"
              :type="outreachTagType(entry.outreachStatus)"
              size="small"
            >
              {{ libraryOptionLabel("outreachStatus", entry.outreachStatus) }}
            </el-tag>
            <el-tag
              v-if="entry.sampleStatus"
              :type="sampleTagType(entry.sampleStatus)"
              size="small"
            >
              {{ libraryOptionLabel("sampleStatus", entry.sampleStatus) }}
            </el-tag>
          </div>
          <p v-if="entry.remark">{{ entry.remark }}</p>
        </div>
      </li>
      <li
        v-if="detail.createTime && entries.length >= total"
        class="timeline-item timeline-item--created"
      >
        <time :datetime="detail.createTime">{{ formatInstantToMinute(detail.createTime) }}</time>
        <p>{{ t("library.detailLayout.created") }}</p>
      </li>
    </ol>
    <el-button
      v-if="failed || entries.length < total"
      link
      type="primary"
      :loading="pending"
      @click="load(page + 1)"
    >
      {{ failed ? t("table.retry") : t("library.detailLayout.more") }}
    </el-button>
  </aside>
</template>

<style scoped>
.follow-up-timeline {
  min-width: 0;
  padding: var(--tcrm-space-5);
  border-inline-start: 1px solid var(--tcrm-color-border);
  background: var(--tcrm-color-card);
}
.timeline-heading,
.timeline-meta,
.timeline-tags {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--tcrm-space-2);
}
.timeline-heading h2 {
  margin: 0;
  font-size: var(--tcrm-font-size-section);
  line-height: var(--tcrm-line-height-section);
  font-weight: 600;
}
.timeline-add {
  margin-inline-start: auto;
}
.timeline-list {
  list-style: none;
  margin: var(--tcrm-space-4) 0 0 var(--tcrm-space-1);
  padding: 0 0 0 var(--tcrm-space-4);
  border-inline-start: 1px solid var(--tcrm-color-border);
}
.timeline-item {
  position: relative;
  margin-bottom: var(--tcrm-space-4);
  overflow-wrap: anywhere;
}
.timeline-item::before {
  content: "";
  position: absolute;
  width: 8px;
  height: 8px;
  top: 8px;
  inset-inline-start: calc(-4px - var(--tcrm-space-4));
  border-radius: 50%;
  background: var(--tcrm-color-primary);
}
.timeline-item--created::before {
  background: var(--tcrm-color-text-secondary);
}
.timeline-meta {
  justify-content: space-between;
}
time,
.timeline-meta {
  color: var(--tcrm-color-text-secondary);
}
.timeline-record {
  margin-top: var(--tcrm-space-1);
  padding: var(--tcrm-space-3);
  border: 1px solid var(--tcrm-color-border);
  border-radius: var(--tcrm-radius-control);
  background: var(--tcrm-color-card);
}
.timeline-item p {
  margin: var(--tcrm-space-1) 0 0;
  white-space: pre-wrap;
}
@media (max-width: 767px) {
  .follow-up-timeline {
    padding: var(--tcrm-space-3);
    border-inline-start: 0;
  }
}
</style>
