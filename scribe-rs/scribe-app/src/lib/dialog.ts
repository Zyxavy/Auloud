// Book picker. In the shell the Rust `pick_book` command opens the native dialog and
// returns the picked file; in a browser (Playwright, `npm run dev`) it is a canned file.
import { invoke } from "./tauri.ts";
import { unframe, type PickedBook } from "./logic/picked.ts";

export type { PickedBook };

const inShell = () => typeof window !== "undefined" && "__TAURI_INTERNALS__" in window;

/** Null when the user cancels. */
export async function pickBook(): Promise<PickedBook | null> {
  if (!inShell()) return { name: "mock-book.epub", bytes: new TextEncoder().encode("mock epub").buffer as ArrayBuffer };
  return unframe(await invoke<ArrayBuffer>("pick_book"));
}
