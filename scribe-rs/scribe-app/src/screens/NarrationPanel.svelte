<script lang="ts">
  import { onDestroy } from "svelte";
  import { authedFetch, get, parseError, post, put } from "../lib/api/client.ts";
  import type {
    NarrationMatchesResult,
    NarrationProfile,
    NarrationSaveRequest,
    NarrationSelectionScope,
    NarrationSettings,
  } from "../lib/api/types.ts";
  import { playBlob } from "../lib/audition.ts";
  import SymbolIcon from "./Symbol.svelte";
  import {
    cloneDraft,
    formatMatchCount,
    isNarrationDirty,
    NARRATION_PROFILES,
    type NarrationDraft,
    parsePreviewArgs,
    toMatchesRequest,
    toPreviewRequest,
  } from "../lib/logic/narration.ts";

  type LoadState = "idle" | "loading" | "ready" | "error";

  let { base, scope, onsaved }: {
    base: string;
    scope: NarrationSelectionScope;
    onsaved: () => void;
  } = $props();

  let open = $state(false);
  let loadState = $state<LoadState>("idle");
  let saved = $state<NarrationSettings | null>(null);
  let previousSaved = $state<NarrationDraft | null>(null);
  let draft = $state<NarrationDraft>({ profile: "default", rules: [] });
  let matchResult = $state<NarrationMatchesResult | null>(null);
  let chapterText = $state("");
  let sidText = $state("1");
  let countText = $state("4");
  let saving = $state(false);
  let checking = $state(false);
  let previewing = $state(false);
  let playing = $state<{ stop: () => void } | null>(null);
  let note = $state("");
  let alive = true;

  const dirty = $derived(isNarrationDirty(draft, saved));
  const canUndo = $derived(dirty || previousSaved !== null);

  $effect(() => {
    scope.chapters;
    scope.pages;
    matchResult = null;
  });

  onDestroy(() => {
    alive = false;
    playing?.stop();
  });

  async function load() {
    loadState = "loading";
    note = "";
    try {
      const data = await get<NarrationSettings>(`${base}/narration`);
      if (!alive) return;
      saved = data;
      draft = cloneDraft(data);
      loadState = "ready";
    } catch (err) {
      if (!alive) return;
      loadState = "error";
      note = err instanceof Error ? err.message : "Could not load narration settings";
    }
  }

  function toggleOpen() {
    open = !open;
    if (!open) playing?.stop();
    if (open && (loadState === "idle" || loadState === "error")) {
      void load();
    }
  }

  function setProfile(profile: NarrationProfile) {
    draft = { ...draft, profile };
    note = "";
  }

  function addRule() {
    draft = { ...draft, rules: [...draft.rules, { match: "", say: "" }] };
    matchResult = null;
    note = "";
  }

  function updateRule(index: number, field: "match" | "say", value: string) {
    const rules = draft.rules.map((rule, i) => (i === index ? { ...rule, [field]: value } : rule));
    draft = { ...draft, rules };
    matchResult = null;
    note = "";
  }

  function removeRule(index: number) {
    draft = { ...draft, rules: draft.rules.filter((_, i) => i !== index) };
    matchResult = null;
    note = "";
  }

  async function save() {
    if (!saved || !dirty || saving) return;
    saving = true;
    note = "";
    const prior = cloneDraft(saved);
    const body: NarrationSaveRequest = {
      profile: draft.profile,
      rules: draft.rules,
      revision: saved.revision,
    };
    try {
      const updated = await put<NarrationSettings>(`${base}/narration`, body);
      if (!alive) return;
      previousSaved = prior;
      saved = updated;
      draft = cloneDraft(updated);
      onsaved();
      note = "Narration settings saved.";
    } catch (err) {
      if (alive) note = err instanceof Error ? err.message : "Could not save narration settings";
    } finally {
      if (alive) saving = false;
    }
  }

  async function undo() {
    if (!saved || saving) return;
    if (dirty) {
      draft = cloneDraft(saved);
      matchResult = null;
      note = "Reverted unsaved changes.";
      return;
    }
    if (!previousSaved) return;
    saving = true;
    note = "";
    const body: NarrationSaveRequest = {
      profile: previousSaved.profile,
      rules: previousSaved.rules,
      revision: saved.revision,
    };
    try {
      const updated = await put<NarrationSettings>(`${base}/narration`, body);
      if (!alive) return;
      previousSaved = null;
      saved = updated;
      draft = cloneDraft(updated);
      matchResult = null;
      onsaved();
      note = "Restored last saved narration settings.";
    } catch (err) {
      if (alive) note = err instanceof Error ? err.message : "Could not restore narration settings";
    } finally {
      if (alive) saving = false;
    }
  }

  async function checkMatches() {
    if (checking || draft.rules.length === 0) return;
    const requestedScope = scope;
    const requestedRules = draft.rules;
    checking = true;
    note = "";
    try {
      const result = await post<NarrationMatchesResult>(
        `${base}/narration/matches`,
        toMatchesRequest(draft, scope),
      );
      if (!alive) return;
      if (scope === requestedScope && draft.rules === requestedRules) matchResult = result;
    } catch (err) {
      if (alive) note = err instanceof Error ? err.message : "Could not check rule matches";
    } finally {
      if (alive) checking = false;
    }
  }

  async function previewExcerpt() {
    if (previewing) return;
    const parsed = parsePreviewArgs(chapterText, sidText, countText);
    if (!parsed.ok) {
      note = parsed.error;
      return;
    }
    const requestedScope = scope;
    const requestedDraft = draft;
    previewing = true;
    note = "";
    playing?.stop();
    try {
      const res = await authedFetch(`${base}/narration/preview`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(toPreviewRequest(draft, scope, parsed.value)),
      });
      if (!res.ok) throw parseError(res.status, await res.text());
      const blob = await res.blob();
      if (!alive || !open || scope !== requestedScope || draft !== requestedDraft) return;
      const player = playBlob(blob, (failed) => {
        playing = null;
        if (failed && alive) note = "Could not play narration preview.";
      });
      playing = { stop: player.stop };
      await player.started;
    } catch (err) {
      if (alive) note = err instanceof Error ? err.message : "Could not preview excerpt";
    } finally {
      if (alive) previewing = false;
    }
  }
</script>

<div class="narration-box">
  <button type="button" aria-expanded={open} aria-controls="narration-panel" onclick={toggleOpen}>
    Narration settings
  </button>

  {#if open}
    <div id="narration-panel" class="narration-panel" role="region" aria-label="Narration settings">
      {#if note}<p role="status">{note}</p>{/if}
      {#if loadState === "loading"}
        <p>Loading narration settings…</p>
      {:else if loadState === "error"}
        <button type="button" onclick={load}>Retry</button>
      {:else if saved}
        <fieldset class="profile-set" disabled={saving}>
          <legend>Narration profile</legend>
          <div class="profile-options">
            {#each NARRATION_PROFILES as option (option.value)}
              <label>
                <input
                  type="radio"
                  name="narration-profile"
                  checked={draft.profile === option.value}
                  onchange={() => setProfile(option.value)}
                />
                {option.label}
              </label>
            {/each}
          </div>
        </fieldset>

        <fieldset class="rules-set" disabled={saving}>
          <legend>Pronunciation rules</legend>
          <p class="hint">
            Plain respelling only. Matches whole words, case-insensitive, longest first, in a single pass.
          </p>
          {#if draft.rules.length > 0}
            <ul class="rules-list">
              {#each draft.rules as rule, i (i)}
                <li>
                  <div class="rule-row">
                    <input
                      type="text"
                      aria-label={`Word or phrase ${i + 1}`}
                      placeholder="Word or phrase"
                      value={rule.match}
                      oninput={(e) => updateRule(i, "match", e.currentTarget.value)}
                    />
                    <input
                      type="text"
                      aria-label={`Respelling ${i + 1}`}
                      placeholder="Say as"
                      value={rule.say}
                      oninput={(e) => updateRule(i, "say", e.currentTarget.value)}
                    />
                    <button type="button" aria-label={`Remove rule ${i + 1}`} onclick={() => removeRule(i)}>
                      Remove
                    </button>
                  </div>
                  {#if matchResult?.counts[i]}
                    <p class="rule-count">{formatMatchCount(matchResult.counts[i])}</p>
                  {/if}
                </li>
              {/each}
            </ul>
          {/if}
          <div class="actions">
            <button type="button" onclick={addRule}>Add rule</button>
            <button type="button" disabled={checking || draft.rules.length === 0} onclick={checkMatches}>
              {checking ? "Checking…" : "Check matches"}
            </button>
          </div>
        </fieldset>

        <fieldset class="preview-set">
          <legend>Preview selected passage</legend>
          <div class="preview-inputs">
            <label>
              Chapter (optional)
              <input
                type="text"
                inputmode="numeric"
                value={chapterText}
                oninput={(e) => (chapterText = e.currentTarget.value)}
                placeholder={matchResult ? String(matchResult.first_chapter) : "first selected"}
              />
            </label>
            <label>
              Start sentence
              <input
                type="text"
                inputmode="numeric"
                value={sidText}
                oninput={(e) => (sidText = e.currentTarget.value)}
                placeholder="1"
              />
            </label>
            <label>
              Sentences (1-8)
              <input
                type="text"
                inputmode="numeric"
                value={countText}
                oninput={(e) => (countText = e.currentTarget.value)}
                placeholder="4"
              />
            </label>
          </div>
          <div class="actions">
            {#if playing}
              <button type="button" onclick={() => playing?.stop()}><SymbolIcon name="stop" />Stop preview</button>
            {:else}
              <button type="button" disabled={previewing} onclick={previewExcerpt}>
                <SymbolIcon name="play_arrow" />{previewing ? "Previewing…" : "Preview excerpt"}
              </button>
            {/if}
          </div>
        </fieldset>

        <div class="actions">
          <button type="button" disabled={!dirty || saving} onclick={save}>
            {saving ? "Saving…" : "Save narration"}
          </button>
          <button type="button" disabled={!canUndo || saving} onclick={undo}>Undo</button>
        </div>
      {/if}
    </div>
  {/if}
</div>

<style>
  .narration-box {
    margin-block: var(--space-md);
  }
  .narration-panel {
    margin-block-start: var(--space);
    padding: var(--space-md);
    border: 1px solid var(--outline);
    border-radius: var(--control-radius);
    background: var(--surface-container);
    display: grid;
    gap: var(--space-md);
  }
  .profile-options {
    display: flex;
    flex-wrap: wrap;
    gap: var(--space) var(--space-md);
  }
  .profile-options label {
    display: inline-flex;
    align-items: center;
    gap: var(--space-xs);
  }
  .hint {
    margin-block-end: var(--space);
    color: var(--on-surface-variant);
    font-size: 0.875rem;
  }
  .rules-list {
    list-style: none;
    margin: 0 0 var(--space);
    padding: 0;
    display: grid;
    gap: var(--space);
  }
  .rule-row {
    display: flex;
    flex-wrap: wrap;
    gap: var(--space);
    align-items: center;
  }
  .rule-row input {
    flex: 1 1 8rem;
    min-inline-size: 0;
  }
  .rule-count {
    margin: var(--space-xs) 0 0;
    color: var(--on-surface-variant);
    font-size: 0.875rem;
  }
  .preview-inputs {
    display: flex;
    flex-wrap: wrap;
    gap: var(--space);
    margin-block-end: var(--space);
  }
  .preview-inputs label {
    display: grid;
    gap: var(--space-xs);
    flex: 1 1 7rem;
    min-inline-size: 0;
  }
  .actions {
    display: flex;
    flex-wrap: wrap;
    gap: var(--space);
  }
</style>
