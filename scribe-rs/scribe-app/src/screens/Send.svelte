<script lang="ts">
  import { onDestroy } from "svelte";
  import { get, post } from "../lib/api/client.ts";
  import type { BookDetail, Job, ValidateResult } from "../lib/api/types.ts";
  import {
    findMatchingBundle,
    formatTabletEndpoint,
    formatTabletLabel,
    sanitizeDiscoveredTablets,
    type SendHandoffTarget,
  } from "../lib/logic/send.ts";
  import { wifi as transfer } from "../lib/native.svelte.ts";
  import { invoke, sendBundle, type DiscoveredTablet } from "../lib/tauri.ts";

  let { detail, jobs, onreceived, address = $bindable(), handoff = null }: {
    detail: BookDetail;
    onreceived: () => void;
    jobs: Job[];
    address: string;
    handoff?: SendHandoffTarget | null;
  } = $props();
  let valid = $derived(detail.bundles.filter((bundle) => bundle.valid));
  let pickedPath = $state<string | null>(null);
  let handoffDismissed = $state(false);
  let handoffMatch = $derived(
    handoff && handoff.bookId === detail.id ? findMatchingBundle(detail.bundles, handoff) : null,
  );
  let bundle = $derived(
    pickedPath !== null ? valid.find((item) => item.path === pickedPath)
      : handoff && !handoffDismissed ? handoffMatch : valid[0],
  );
  let handoffNote = $derived(
    !handoffDismissed && handoffMatch
      ? "Export verified and selected. Check the tablet address and enter the pairing code to send."
      : "",
  );
  let bookPath = $derived(`/api/books/${encodeURIComponent(detail.id)}`);
  let confirmed = $state(false);
  let code = $state("");
  const sending = $derived(transfer.active);
  let tablets = $state<DiscoveredTablet[]>([]);
  let discovering = $state(false);
  let discoveryNote = $state("");
  let alive = true;
  let discoverySeq = 0;
  let destination = $state("");
  let force = $state(false);
  let copying = $state(false);
  let jobId = $state("");
  let usbNote = $state("");
  let drives = $state<{ path: string }[]>([]);
  let latest = $derived(jobs.find((job) => job.kind === "transfer" && job.book_id === detail.id));
  let copy = $derived(jobId ? jobs.find((job) => job.id === jobId) : latest);
  let copyBusy = $derived(copying || (jobId !== "" && !copy) || copy?.state === "queued" || copy?.state === "running");

  onDestroy(() => {
    alive = false;
  });

  async function findTablets() {
    if (discovering || sending) return;
    const seq = ++discoverySeq;
    discovering = true;
    discoveryNote = "Looking for tablets on this network...";
    try {
      const found = sanitizeDiscoveredTablets(await invoke<DiscoveredTablet[]>("discover_tablets"));
      if (!alive || seq !== discoverySeq || sending) return;
      tablets = found;
      if (found.length === 0) {
        discoveryNote = "No tablets found on this network. Open Receive on the tablet or enter the address manually.";
      } else {
        const countLabel = found.length === 1 ? "1 tablet" : `${found.length} tablets`;
        discoveryNote = `Found ${countLabel}. Select a tablet to fill its address, then verify it on the tablet and enter the pairing code.`;
      }
    } catch {
      if (!alive || seq !== discoverySeq) return;
      tablets = [];
      discoveryNote = "Could not look for tablets. Enter the tablet address manually.";
    } finally {
      if (alive && seq === discoverySeq) discovering = false;
    }
  }

  function chooseTablet(tablet: DiscoveredTablet) {
    if (sending) return;
    const endpoint = formatTabletEndpoint(tablet);
    address = endpoint;
    code = "";
    confirmed = false;
    const name = tablet.device_name.trim();
    discoveryNote = name
      ? `Filled ${endpoint} for ${name}. Check the address on the tablet and enter the pairing code.`
      : `Filled ${endpoint}. Check the address on the tablet and enter the pairing code.`;
  }

  async function wifi(event: SubmitEvent) {
    event.preventDefault();
    if (sending || !confirmed || !bundle || !address.trim() || address.includes(code) || !/^\d{6}$/.test(code)) return;
    discoverySeq++;
    discovering = false;
    pickedPath = bundle.path;
    handoffDismissed = true;
    transfer.book = detail.id;
    transfer.title = detail.title;
    transfer.active = true;
    transfer.note = "Checking audio before sending…";
    const { id, path, revision } = bundle;
    const source = bookPath;
    confirmed = false;
    const target = address.trim();
    const pairingCode = code;
    code = "";
    try {
      const checked = await post<ValidateResult>(`${bookPath}/validate`);
      if (!checked.bundles.some((item) => item.id === id && item.path === path && revision && item.revision === revision && item.valid)) {
        transfer.note = "Could not send. The selected audiobook did not pass its checks.";
        return;
      }
      const receipt = await sendBundle(path, id, target, pairingCode, (phase) => {
        transfer.cancellable = phase !== "Waiting for tablet confirmation";
        transfer.note = phase;
      });
      transfer.cancellable = false;
      if (receipt.book_id !== id) throw "The tablet reported a different audiobook.";
      try {
        await post(`${source}/receipts`, { ...receipt, bundle: path, revision, destination: target });
        const action = { received: "Received", updated: "Updated", duplicate: "Already installed" };
        transfer.note = `${action[receipt.status]} ${receipt.title}.`;
        onreceived();
      } catch {
        transfer.note = "Tablet responded, but the receipt could not be saved. Check the export again.";
      }
    } catch (err) {
      transfer.note = `Could not send: ${typeof err === "string" ? err : "Wi-Fi send failed"}`;
    } finally {
      transfer.active = false;
      transfer.cancelling = false;
      transfer.cancellable = false;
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
  {#if transfer.book === detail.id && transfer.note}<p role="status">{transfer.note}</p>{/if}
  {#if handoffNote}<p role="status">{handoffNote}</p>{/if}
  {#if !bundle && (pickedPath || (handoff && !handoffDismissed))}
    <p role="status">The selected export changed. Check audio again or choose another audiobook.</p>
    <button type="button" onclick={() => { pickedPath = null; handoffDismissed = true; confirmed = false; code = ""; }}>Show available audiobooks</button>
  {:else if !bundle && detail.validation_status === "needs_revalidation"}
    <p>Select Check audio to verify the audiobook before sending.</p>
  {:else if !bundle}
    <p>{detail.bundles.length ? "No audiobook passed its checks. Open Check audio for details." : "Make an audiobook first, then send it."}</p>
  {:else}
    <label>Audiobook
      <select disabled={sending} value={bundle.path} onchange={(event) => { pickedPath = event.currentTarget.value; handoffDismissed = true; }}>
        {#each valid as item (item.path)}
          <option value={item.path}>Chapters {item.source_start ?? 1} to {item.source_end ?? item.chapters}, {Math.ceil(item.duration_ms / 60000)} min{item.size_bytes != null ? `, ${(item.size_bytes / 1048576).toFixed(1)} MiB` : ""}</option>
        {/each}
      </select>
    </label>
    {#each bundle.receipts ?? [] as receipt (receipt)}
      <p>{receipt.status === "copied" ? (receipt.current ? "Copied to folder" : "Previous version copied") : (receipt.current ? "Received by tablet" : "Previous version sent")} ({receipt.destination})</p>
    {/each}
    <h4>Wi-Fi</h4>
    <p>On the tablet, open Receive. Enter the address and code shown there.</p>
    <div class="discovery">
      <button type="button" disabled={sending || discovering} onclick={findTablets}>
        {discovering ? "Finding tablets..." : "Find tablet"}
      </button>
      {#if discoveryNote}<p role="status">{discoveryNote}</p>{/if}
      {#if tablets.length}
        <ul class="tablet-list" aria-label="Found tablets">
          {#each tablets as tablet (formatTabletEndpoint(tablet))}
            <li>
              <button type="button" disabled={sending} onclick={() => chooseTablet(tablet)}>
                {formatTabletLabel(tablet)}
              </button>
            </li>
          {/each}
        </ul>
      {/if}
    </div>
    <form onsubmit={wifi}>
      <label>Tablet address <input bind:value={address} readonly={sending} oninput={() => { confirmed = false; code = ""; }} required /></label>
      <label><input type="checkbox" bind:checked={confirmed} disabled={sending} required /> I checked this address on the tablet</label>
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
    <p>Last folder copy for this book: {detail.transfer.dest_bundle} ({detail.transfer.verified ? "verified" : "verification failed"})</p>
    <button type="button" onclick={openFolder}>Open destination folder</button>
  {/if}
</section>

<style>
  form { display: flex; flex-wrap: wrap; gap: var(--space); margin-block: var(--space); }
  label { display: inline-flex; align-items: center; gap: var(--space); }
  .discovery { display: grid; justify-items: start; gap: var(--space); margin-block: var(--space); }
  .discovery p { margin: 0; }
  .tablet-list {
    display: flex;
    flex-wrap: wrap;
    gap: var(--space);
    list-style: none;
    padding: 0;
    margin: 0;
  }
</style>
