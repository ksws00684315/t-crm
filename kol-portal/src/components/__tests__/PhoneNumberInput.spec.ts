import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import ElementPlus from "element-plus";
import { afterEach, describe, expect, it, vi } from "vitest";
import { i18n } from "@/locales";
import { countryName, findCountry } from "@/utils/dial-codes";
import PhoneNumberInput from "../PhoneNumberInput.vue";

const wrappers: VueWrapper[] = [];

async function render(modelValue = "") {
  const wrapper = mount(PhoneNumberInput, {
    attachTo: document.body,
    props: { modelValue, inputId: "phone" },
    global: { plugins: [ElementPlus, i18n] }
  });
  wrappers.push(wrapper);
  await flushPromises();
  return wrapper;
}

function numberInput(wrapper: VueWrapper) {
  return wrapper.get("#phone");
}

function value(wrapper: VueWrapper) {
  return (numberInput(wrapper).element as HTMLInputElement).value;
}

function lastEmitted(wrapper: VueWrapper) {
  return wrapper.emitted("update:modelValue")?.at(-1)?.[0];
}

async function openSearch(wrapper: VueWrapper) {
  await wrapper.get(".phone-input__code").trigger("click");
  return vi.waitFor(() => {
    const search = document.querySelector<HTMLInputElement>(".phone-picker input");
    expect(search).toBe(document.activeElement);
    return search!;
  });
}

afterEach(() => wrappers.splice(0).forEach(wrapper => wrapper.unmount()));

describe("phone number input", () => {
  it("shows the stored E.164 value as dial code segment plus national digits", async () => {
    const wrapper = await render("+491716422826");
    expect(wrapper.get(".phone-input__code").text()).toBe("+49");
    expect(value(wrapper)).toBe("1716422826");
  });

  it("names the selected country for assistive technology while the trigger shows the code", async () => {
    const wrapper = await render("+491716422826");
    const name = countryName(findCountry("DE")!, i18n.global.locale.value as string);
    expect(wrapper.get(".phone-input__code").attributes("aria-label")).toContain(name);
    expect(wrapper.get(".phone-input__code").text()).not.toContain(name);
  });

  it("composes E.164 while typing and drops separators", async () => {
    const wrapper = await render();
    const search = await openSearch(wrapper);
    search.value = "+49";
    search.dispatchEvent(new Event("input", { bubbles: true }));
    await flushPromises();
    expect(document.querySelectorAll(".phone-picker [role=option]")).toHaveLength(1);
    expect(document.querySelector(".phone-picker [role=option]")?.textContent).toContain("+49");
    search.dispatchEvent(new KeyboardEvent("keydown", { key: "Enter", bubbles: true }));
    await flushPromises();
    await numberInput(wrapper).setValue("171 642-2826");
    expect(lastEmitted(wrapper)).toBe("+491716422826");
    expect(value(wrapper)).toBe("1716422826");
  });

  it("switches the country when a full international number is pasted", async () => {
    const wrapper = await render();
    await numberInput(wrapper).setValue("+49 171 6422826");
    expect(lastEmitted(wrapper)).toBe("+491716422826");
    expect(wrapper.get(".phone-input__code").text()).toBe("+49");
    expect(value(wrapper)).toBe("1716422826");
  });

  it("keeps an incomplete number for validation when no country code is selected", async () => {
    const browserLanguage = vi.spyOn(navigator, "language", "get").mockReturnValue("en");
    try {
      const wrapper = await render();
      await numberInput(wrapper).setValue("1716422826");
      expect(lastEmitted(wrapper)).toBe("1716422826");
    } finally {
      browserLanguage.mockRestore();
    }
  });

  it("emits an empty value when the number is cleared", async () => {
    const wrapper = await render("+491716422826");
    await numberInput(wrapper).setValue("");
    expect(lastEmitted(wrapper)).toBe("");
  });
});
