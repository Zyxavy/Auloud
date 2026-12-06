<script lang="ts">
  import { get, post, put } from "../lib/api/client.ts";
  import type { BookDetail, BuildResult, PlanResult, Settings } from "../lib/api/types.ts";
  import { emptyForm, finishedLines, setPages, setRange, SPEEDS, toggle, toSelection } from "../lib/logic/render.ts";

  // Parent keys this component by book, so the form resets on book switch.
  let { bookId, detail, isPdf, device, onqueued }: {
    bookId: string; detail: BookDetail; isPdf: boolean; device: Settings["device"]; onqueued: () => void;
  } = $props();

  const DEVICES = ["auto", "cpu", "cuda"];
  let form = $state(emptyForm());
  let plan = $state<PlanResult | null>(null);
  let note = $state("");
  let settings = $state<Settings | null>(null);
  let starting = $state(false);
  let alive = true;
  let seq = 0;

  const base = $derived(`/api/books/${encodeURIComponent(bookId)}`);
  const finished = $derived(finishedLines(detail.bundles));

  $effect(() => {
    get<Settings>("/api/settings").then(
      (s) => alive && (settings = s),
      (err) => alive && (note = err instanceof Error ? `Could not load settings: ${err.message}` : "Could not load settings"),
    );
    return () => {
      alive = false;
    };
  });

  $effect(() => {
    device; // The default can change while this book stays open in another tab.
    plan = null;
    seq++;
  });

  /** Any picker edit makes the plan describe the old selection. */
  function edit(next: typeof form) {
    form = next;
    plan = null;
    seq++;
  }

  async function checkPlan() {
    const mine = ++seq;
    plan = null;
    try {
      const result = await post<PlanResult>(`${base}/plan`, toSelection(form, device));
      if (!alive || mine !== seq) return;
      plan = result;
      note = "";
    } catch (err) {
      if (alive && mine === seq) note = err instanceof Error ? err.message : "Could not check the plan";
    }
  }

  async function start() {
    if (starting) return;
    if (!plan) {
      note = "check the plan first";
      return;
    }
    starting = true;
    try {
      const done = await post<BuildResult>(`${base}/build`, toSelection(form, device));
      if (!alive) return;
      note = `render queued (${done.job_id}): watch the tray`;
      plan = null;
      onqueued();
    } catch (err) {
      if (alive) note = err instanceof Error ? err.message : "Could not start the render";
    } finally {
      starting = false;
    }
  }

  async function setKeepAwake(event: Event) {
    const box = event.currentTarget as HTMLInputElement;
    try {
      const saved = await put<Settings>("/api/settings", { keep_awake: box.checked });
      if (alive) settings = saved;
    } catch (err) {
      box.checked = settings?.keep_awake ?? box.checked;
      if (alive) note = err instanceof Error ? err.message : "Could not save keep-awake";
    }
  }
</script>

<section aria-labelledby="render-heading">
  <h3 id="render-heading">Render</h3>
  {#if note}<p role="status">{note}</p>{/if}
  {#if finished.length > 0}
    <ul aria-label="Finished bundles">
      {#each finished as line (line)}<li>{line}</li>{/each}
    </ul>
  {/if}
  {#if detail.chapters.length === 0}
    <p>nothing to render (no chapters yet)</p>
  {:else}
    <fieldset class="chapters">
      <legend>Chapters</legend>
      {#each detail.chapters as chapter (chapter.index)}
        <label>
          <input type="checkbox" checked={form.picked.includes(chapter.index)} onchange={() => edit(toggle(form, chapter.index))} />
          {chapter.index}. {chapter.title} ({chapter.sentences} sentences)
        </label>
      {/each}
    </fieldset>
    <p>
      <label>
        Chapters (range)
        <input value={form.rangeText} oninput={(e) => edit(setRange(form, e.currentTarget.value))} />
      </label>
    </p>
    {#if isPdf}
      <p>
        <label>
          Pages
          <input value={form.pagesText} oninput={(e) => edit(setPages(form, e.currentTarget.value))} />
        </label>
      </p>
    {/if}
    <fieldset>
      <legend>Device</legend>
      <label><input type="radio" name="device" checked={form.deviceOverride === null} onchange={() => edit({ ...form, deviceOverride: null })} /> App default ({device})</label>
      {#each DEVICES as device (device)}
        <label><input type="radio" name="device" checked={form.deviceOverride === device} onchange={() => edit({ ...form, deviceOverride: device })} /> {device}</label>
      {/each}
    </fieldset>
    <fieldset>
      <legend>Render speed</legend>
      <label><input type="radio" name="speed" checked={form.speedOverride === null} onchange={() => edit({ ...form, speedOverride: null })} /> App default (balanced)</label>
      {#each SPEEDS as speed (speed)}
        <label><input type="radio" name="speed" checked={form.speedOverride === speed} onchange={() => edit({ ...form, speedOverride: speed })} /> {speed}</label>
      {/each}
    </fieldset>
    {#if settings}
      <label><input type="checkbox" checked={settings.keep_awake} onchange={setKeepAwake} /> Keep awake during renders</label>
    {:else if !note}
      <p>keep-awake: loading…</p>
    {/if}
    <p>
      <button type="button" onclick={checkPlan}>Check plan</button>
      <button type="button" aria-disabled={starting} onclick={start}>Start render</button>
    </p>
    {#if plan}
      <div class="plan" aria-label="Plan">
        <pre>{plan.message}</pre>
        {#if plan.page_resolution}<p>pages: {plan.page_resolution}</p>{/if}
      </div>
    {/if}
  {/if}
</section>

<style>
  h3 {
    color: var(--oxblood);
  }
  button {
    padding: var(--space) calc(var(--space) * 2);
    border: 1px solid var(--oxblood);
    border-radius: var(--radius);
    background: transparent;
    color: var(--oxblood);
  }
  .chapters {
    max-height: 11rem;
    overflow-y: auto;
  }
  label {
    display: block;
  }
  ul {
    list-style: none;
    padding: 0;
  }
  pre {
    white-space: pre-wrap;
  }
</style>
