<script setup lang="ts">
import { ArrowDown, Check, Search } from "@element-plus/icons-vue";
import type { ElInput } from "element-plus";
import { computed, nextTick, ref, useId, watch } from "vue";
import { useI18n } from "vue-i18n";
import {
  composeE164,
  countryName,
  defaultIso,
  filterCountries,
  findCountry,
  splitE164
} from "@/utils/dial-codes";

defineOptions({ name: "PhoneNumberInput", inheritAttrs: false });

const props = defineProps<{
  modelValue: string;
  inputId?: string;
  placeholder?: string;
  disabled?: boolean;
}>();

const emit = defineEmits<{ "update:modelValue": [value: string] }>();

const { t, locale } = useI18n();
const iso = ref(defaultIso(navigator.language));
const national = ref("");
const query = ref("");
const activeIndex = ref(-1);
const open = ref(false);
const trigger = ref<HTMLButtonElement>();
const search = ref<HTMLInputElement>();
const number = ref<InstanceType<typeof ElInput>>();
const list = ref<HTMLUListElement>();
let focusAfterClose: (() => void) | undefined;
const listId = useId();
const options = computed(() => filterCountries(query.value, locale.value));
const selected = computed(() => findCountry(iso.value));
const activeOption = computed(() => options.value[activeIndex.value]);
const optionId = (region: string) => `${listId}-${region}`;

// Keep an incomplete number in the model so an optional field cannot silently discard it.
const inputValue = computed(() => composeE164(iso.value, national.value) || national.value);

watch(
  () => props.modelValue,
  value => {
    if (value === inputValue.value) return;
    const split = splitE164(value);
    iso.value = split?.iso ?? (value ? "" : defaultIso(navigator.language));
    national.value = split?.national ?? value.replace(/\D/g, "");
  },
  { immediate: true }
);

function onInput(raw: string) {
  const split = splitE164(raw);
  if (split) {
    if (selected.value?.dial !== findCountry(split.iso)?.dial) iso.value = split.iso;
    national.value = split.national;
  } else {
    if (raw.trim().startsWith("+")) iso.value = "";
    national.value = raw.replace(/\D/g, "");
  }
  emit("update:modelValue", inputValue.value);
}

watch(open, async visible => {
  if (!visible) return;
  query.value = "";
  activeIndex.value = options.value.findIndex(country => country.iso === iso.value);
  await nextTick();
  search.value?.focus({ preventScroll: true });
  scrollToActive();
});

function scrollToActive() {
  const panel = list.value;
  const row = panel?.querySelector<HTMLElement>('[data-active="true"]');
  if (!panel || !row) return;
  if (row.offsetTop < panel.scrollTop) panel.scrollTop = row.offsetTop;
  const rowBottom = row.offsetTop + row.offsetHeight;
  if (rowBottom > panel.scrollTop + panel.clientHeight) {
    panel.scrollTop = rowBottom - panel.clientHeight;
  }
}

function moveActive(step: number) {
  const count = options.value.length;
  if (!count) return;
  activeIndex.value =
    activeIndex.value === -1
      ? step > 0
        ? 0
        : count - 1
      : (activeIndex.value + step + count) % count;
  nextTick(scrollToActive);
}

function chooseCountry(region: string) {
  iso.value = region;
  emit("update:modelValue", inputValue.value);
  closeWithFocus(() => number.value?.focus());
}

function closeWithFocus(focus: () => void) {
  focusAfterClose = focus;
  open.value = false;
  focus();
}

function finishClose() {
  const focus = focusAfterClose;
  focusAfterClose = undefined;
  // Element Plus can restore focus as the teleported panel unmounts.
  nextTick(() => {
    if (document.activeElement === document.body || document.activeElement === trigger.value) {
      focus?.();
    }
  });
}

function onSearchKey(event: KeyboardEvent) {
  if (event.isComposing) return;
  switch (event.key) {
    case "ArrowDown":
    case "ArrowUp":
      event.preventDefault();
      moveActive(event.key === "ArrowDown" ? 1 : -1);
      break;
    case "Enter":
      event.preventDefault();
      if (activeOption.value) chooseCountry(activeOption.value.iso);
      break;
    case "Escape":
      event.stopPropagation();
      closeWithFocus(() => trigger.value?.focus());
      break;
    case "Tab":
      event.preventDefault();
      if (event.shiftKey) closeWithFocus(() => trigger.value?.focus());
      else closeWithFocus(() => number.value?.focus());
      break;
  }
}

watch(
  query,
  () => {
    activeIndex.value = query.value && options.value.length ? 0 : -1;
    if (list.value) list.value.scrollTop = 0;
  },
  { flush: "sync" }
);
</script>

<template>
  <el-input
    :id="inputId"
    ref="number"
    v-bind="$attrs"
    class="phone-input"
    :model-value="national"
    type="tel"
    autocomplete="tel-national"
    :disabled="disabled"
    :placeholder="placeholder"
    @input="onInput"
  >
    <template #prepend>
      <el-tooltip
        v-model:visible="open"
        trigger="click"
        role="dialog"
        effect="light"
        placement="bottom-start"
        :popper-style="{ width: 'min(320px, calc(100vw - 24px))' }"
        popper-class="phone-input-popover"
        :show-arrow="false"
        :boundaries-padding="8"
        :hide-after="0"
        :disabled="disabled"
        :persistent="false"
        @hide="finishClose"
      >
        <button
          ref="trigger"
          type="button"
          class="phone-input__code"
          :disabled="disabled"
          :aria-label="
            selected
              ? `${t('phone.countryPlaceholder')}: ${countryName(selected, locale)} +${selected.dial}`
              : t('phone.countryPlaceholder')
          "
          :aria-expanded="open"
          aria-haspopup="dialog"
        >
          <span>{{ selected ? `+${selected.dial}` : t("phone.code") }}</span>
          <el-icon aria-hidden="true"><ArrowDown /></el-icon>
        </button>
        <template #content>
          <div class="phone-picker">
            <label class="phone-picker__search">
              <el-icon aria-hidden="true"><Search /></el-icon>
              <input
                ref="search"
                v-model="query"
                type="text"
                role="combobox"
                aria-autocomplete="list"
                autocomplete="off"
                :aria-expanded="open"
                :aria-controls="listId"
                :aria-activedescendant="activeOption ? optionId(activeOption.iso) : undefined"
                :aria-label="t('phone.search')"
                :placeholder="t('phone.search')"
                @keydown="onSearchKey"
              />
            </label>
            <ul
              :id="listId"
              ref="list"
              role="listbox"
              :aria-label="t('phone.countryPlaceholder')"
              class="phone-picker__list"
            >
              <li
                v-for="(country, index) in options"
                :id="optionId(country.iso)"
                :key="country.iso"
                role="option"
                :aria-selected="country.iso === iso"
                :data-active="index === activeIndex"
                class="phone-picker__option"
                @mousedown.prevent
                @click="chooseCountry(country.iso)"
              >
                <span class="phone-picker__name">{{ countryName(country, locale) }}</span>
                <span class="phone-picker__dial">+{{ country.dial }}</span>
                <el-icon class="phone-picker__check" aria-hidden="true">
                  <Check v-if="country.iso === iso" />
                </el-icon>
              </li>
            </ul>
            <p v-if="!options.length" role="status" class="phone-picker__empty">
              {{ t("phone.noResults") }}
            </p>
          </div>
        </template>
      </el-tooltip>
    </template>
  </el-input>
</template>

<style scoped>
.phone-input {
  width: 100%;
}

.phone-input :deep(.el-input-group__prepend) {
  padding: 0;
}

.phone-input__code {
  display: inline-flex;
  align-items: center;
  justify-content: space-between;
  width: 72px;
  min-height: var(--el-input-height);
  gap: var(--tcrm-space-1);
  padding: 0 var(--tcrm-space-2);
  border: 0;
  border-radius: inherit;
  background: transparent;
  color: var(--tcrm-color-text);
  cursor: pointer;
  font: inherit;
  white-space: nowrap;
}

.phone-input__code:focus-visible {
  outline: 2px solid var(--el-color-primary);
  outline-offset: -2px;
}

.phone-input__code:disabled {
  cursor: not-allowed;
  color: var(--el-disabled-text-color);
}

.phone-input__code .el-icon {
  flex: none;
  color: var(--tcrm-color-text-secondary);
}

:global(.el-popper.phone-input-popover) {
  padding: 0;
}

.phone-picker {
  color: var(--tcrm-color-text);
  font-size: var(--tcrm-font-size-body);
}

.phone-picker__search {
  display: flex;
  align-items: center;
  gap: var(--tcrm-space-2);
  margin: var(--tcrm-space-2);
  padding: 0 var(--tcrm-space-2);
  border: 1px solid var(--el-border-color);
  border-radius: var(--tcrm-radius-control);
  color: var(--tcrm-color-text-secondary);
}

.phone-picker__search:focus-within {
  border-color: var(--el-color-primary);
}

.phone-picker__search input {
  flex: 1;
  min-width: 0;
  min-height: 36px;
  padding: 0;
  border: 0;
  outline: 0;
  background: transparent;
  color: var(--tcrm-color-text);
  font: inherit;
}

.phone-picker__list {
  position: relative;
  max-height: min(248px, 36dvh);
  margin: 0;
  padding: 0 var(--tcrm-space-1) var(--tcrm-space-1);
  overflow: auto;
  overscroll-behavior: contain;
  list-style: none;
}

.phone-picker__list:empty {
  padding: 0;
}

.phone-picker__option {
  display: flex;
  align-items: center;
  gap: var(--tcrm-space-2);
  min-height: 36px;
  padding: var(--tcrm-space-1) var(--tcrm-space-2);
  border-radius: var(--tcrm-radius-control);
  cursor: pointer;
}

.phone-picker__option:hover,
.phone-picker__option[data-active="true"] {
  background: var(--tcrm-color-page);
}

.phone-picker__option[aria-selected="true"] {
  color: var(--tcrm-color-primary-text);
  font-weight: 600;
}

.phone-picker__name {
  flex: 1;
  min-width: 0;
  overflow-wrap: anywhere;
}

.phone-picker__dial,
.phone-picker__empty {
  color: var(--tcrm-color-text-secondary);
}

.phone-picker__check {
  width: 1em;
}

.phone-picker__empty {
  margin: 0;
  padding: var(--tcrm-space-2) var(--tcrm-space-3) var(--tcrm-space-3);
}

@media (pointer: coarse) {
  .phone-picker__option {
    min-height: 44px;
  }
}
</style>
