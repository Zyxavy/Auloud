<script lang="ts">
  import { get, post } from "../lib/api/client.ts";
  import type { BookDetail, Job, ValidateResult } from "../lib/api/types.ts";
  import { sendBundle } from "../lib/tauri.ts";

  let { detail, jobs, address = $bindable(), sending = $bindable() }: {
    detail: BookDetail; jobs: Job[]; address: string; sending: boolean;
  } = $props();
  let valid = $derived(detail.bundles.filter((bundle) => bundle.valid));
  let selection = $state("");
  let bundle = $derived(valid.find((item) => item.path === selection) ?? valid[0]);
  let bookPath = $derived(`/api/books/${encodeURIComponent(detail.id)}`);
  let code = $state("");
  let wifiNote = $state("");
  let destination = $state("");
  let force = $state(false);
  let copying = $state(false);
  let jobId = $state("");
  let usbNote = $state("");
  let drives = $state<{ path: string }[]>([]);
  let latest = $derived(jobs.find((job) => job.kind === "transfer" && job.book_id === detail.id));
  let copy = $derived(jobId ? jobs.find((job) => job.id === jobId) : latest);
  let copyBusy = $derived(copying || (jobId !== "" && !copy) || copy?.state === "queued" || copy?.state === "running");

  async function wifi(event: SubmitEvent) {
    event.preventDefault();
    if (sending || !bundle || !address.trim() || !/^\d{6}$/.test(code)) return;
    sending = true;
    wifiNote = "Checking audio before sending…";
    const { id, path } = bundle;
    const target = address.trim();
    const pairingCode = code;
    code = "";
    try {
      const checked = await post<ValidateResult>(`${bookPath}/validate`);
      if (!checked.bundles.some((item) => item.id === id && item.path === path && item.valid)) {
        wifiNote = "Could not send. The selected audiobook did not pass its checks.";
        return;
      }
      wifiNote = await sendBundle(path, target, pairingCode, (phase) => { wifiNote = phase; });
    } catch (err) {
      wifiNote = `Could not send: ${typeof err === "string" ? err : "Wi-Fi send failed"}`;
    } finally {
      sending = false;
    }
  }

  async function findDrives() {
    try {
      drives = (await get<{ drives: { path: string }[] }>("/api/drives")).drives;
      usbNote = drives.length ? "" : "No removable drives found. You can enter a folder path.";
    } catch {
      usbNote = "Could not list drives. You can enter a folder path.";
    }
  }

  async function copyBundle(event: SubmitEvent) {
    event.preventDefault();
    if (copyBusy || !bundle || !destination.trim()) return;
    copying = true;
    usbNote = "";
    const payload = { destination: destination.trim(), bundle: bundle.path, force };
    force = false;
    try {
      jobId = (await post<{ job_id: string }>(`${bookPath}/transfer`, payload)).job_id;
    } catch (err) {
      usbNote = err instanceof Error ? err.message : "Could not start copy";
    } finally {
      copying = false;
    }
  }

  async function openFolder() {
    try {
      await post(`${bookPath}/open-folder`);
      usbNote = "";
    } catch (err) {
      usbNote = err instanceof Error ? err.message : "Could not open the folder";
    }
  }
</script>

<section aria-labelledby="send-heading">
  <h3 id="send-heading" tabindex="-1">Send to tablet</h3>
  <p role="status">{sending && !wifiNote ? "A Wi-Fi send is in progress…" : wifiNote}</p>
  {#if !bundle && detail.validation_status === "needs_revalidation"}
    <p>Select Check audio to verify the audiobook before sending.</p>
  {:else if !bundle}
    <p>{detail.bundles.length ? "No audiobook passed its checks. Open Check audio for details." : "Make an audiobook first, then send it."}</p>
  {:else}
    <label>Audiobook
      <select value={bundle.path} onchange={(event) => { selection = event.currentTarget.value; }}>
        {#each valid as item (item.path)}
          <option value={item.path}>{item.path} ({item.chapters} {item.chapters === 1 ? "chapter" : "chapters"})</option>
        {/each}
      </select>
    </label>
    <h4>Wi-Fi</h4>
    <p>On the tablet, open Receive. Enter the address and code shown there.</p>
    <form onsubmit={wifi}>
      <label>Tablet address <input bind:value={address} required /></label>
      <label>Pairing code <input type="password" bind:value={code} readonly={sending} inputmode="numeric" autocomplete="off" pattern={"[0-9]{6}"} maxlength="6" required /></label>
      <button type="submit" class="primary" aria-disabled={sending}>Send over Wi-Fi</button>
    </form>
    <h4>USB or folder</h4>
    <p>Copy to a drive or folder, then import the audiobook in Player or put its folder in the tablet's /Auloud watch folder.</p>
    <button type="button" onclick={findDrives}>Find removable drives</button>
    {#if drives.length}
      <label>Removable drive
        <select value="" onchange={(event) => { destination = event.currentTarget.value; }}>
          <option value="" disabled>Select a drive</option>
          {#each drives as drive (drive.path)}<option value={drive.path}>{drive.path}</option>{/each}
        </select>
      </label>
    {/if}
    <form onsubmit={copyBundle}>
      <label>Destination folder <input bind:value={destination} required /></label>
      <label><input type="checkbox" bind:checked={force} /> Replace an existing copy at this destination</label>
      <button type="submit" aria-disabled={copyBusy}>Copy audiobook</button>
    </form>
    <p role="status">
      {#if usbNote}{usbNote}
      {:else if copy?.state === "done"}Copy verified.
      {:else if copy?.error}{copy.error.file}: {copy.error.rule}: {copy.error.message}
      {:else if copy?.state === "running" && copy.bytes_total !== null && copy.bytes_copied !== null}
        {copy.bytes_copied.toLocaleString()} of {copy.bytes_total.toLocaleString()} bytes copied.
        {#if copy.bytes_copied >= copy.bytes_total} Verifying copy…{/if}
      {:else if copy}Copy {copy.state}.
      {:else if copyBusy}Starting copy…
      {/if}
    </p>
  {/if}
  {#if detail.transfer}
    <p>Last copy: {detail.transfer.dest_bundle} ({detail.transfer.verified ? "verified" : "verification failed"})</p>
    <button type="button" onclick={openFolder}>Open destination folder</button>
  {/if}
</section>

<style>
  form { display: flex; flex-wrap: wrap; gap: var(--space); margin-block: var(--space); }
  label { display: inline-flex; align-items: center; gap: var(--space); }
</style>
