import { invoke, runModels, type ModelProgress, type ModelReport, type ModelRequest } from "./tauri.ts";

class ModelOperations {
  report = $state<ModelReport | null>(null);
  operation = $state<ModelRequest | null>(null);
  progress = $state<ModelProgress | null>(null);
  cancelling = $state(false);
  error = $state("");
  note = $state("");
  downloading = $derived(this.operation?.action === "download" || this.operation?.action === "download_missing");

  async run(request: ModelRequest) {
    if (this.operation) return;
    this.operation = request;
    this.progress = null;
    this.error = "";
    this.note = "";
    try {
      const result = await runModels(request, (value) => {
        if (this.downloading) this.progress = value;
      });
      if (result) {
        this.report = result;
        this.error = result.error ?? "";
        this.note = result.note;
      }
    } catch (err) {
      this.error = typeof err === "string" ? err : "Could not run model operation";
    } finally {
      this.operation = null;
      this.cancelling = false;
      this.progress = null;
    }
  }

  async cancel() {
    if (!this.downloading || this.cancelling) return;
    this.cancelling = true;
    try {
      await invoke("models_cancel");
    } catch {
      this.error = "Could not cancel the download";
      this.cancelling = false;
    }
  }
}

export const models = new ModelOperations();

class WifiSend {
  book = $state("");
  title = $state("");
  note = $state("");
  active = $state(false);
  cancellable = $state(false);
  cancelling = $state(false);

  async cancel() {
    if (!this.active || !this.cancellable || this.cancelling) return;
    this.cancelling = true;
    try {
      await invoke("cancel_send");
    } catch {
      this.cancelling = false;
      this.note = "Could not cancel the Wi-Fi send.";
    }
  }
}

export const wifi = new WifiSend();
