// Port of scribe-ui validate.rs: validate-list lines for one validate answer.
// Pure formatting; the verdicts come from the helper.
import type { ValidateResult } from "../api/types.ts";

/** One tick line per bundle, then every finding as "file: rule: message". */
export function lines(result: ValidateResult): string[] {
  const out: string[] = [];
  for (const bundle of result.bundles) {
    out.push(`${bundle.id}: ${bundle.valid ? "valid" : "invalid"}`);
    for (const e of bundle.errors) out.push(`${e.file}: ${e.rule}: ${e.message}`);
  }
  for (const f of result.validation) out.push(`${f.file}: ${f.rule}: ${f.message}`);
  if (result.valid) out.push("book validates");
  return out;
}
