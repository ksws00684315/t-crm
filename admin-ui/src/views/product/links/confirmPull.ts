import { ElMessageBox } from "element-plus";

export function confirmPull(t: (key: string) => string, all = false): Promise<boolean> {
  return ElMessageBox.confirm(
    t(all ? "productLinks.pullAllHint" : "productLinks.pullOneHint"),
    t(all ? "productLinks.pullAll" : "productLinks.pullOne"),
    {
      type: "warning",
      customStyle: { maxWidth: "min(500px, 94vw)" },
      confirmButtonText: t("productLinks.confirmPull"),
      cancelButtonText: t("common.cancel")
    }
  ).then(
    () => true,
    () => false
  );
}
