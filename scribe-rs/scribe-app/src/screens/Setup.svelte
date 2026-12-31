<script lang="ts">
  import { tick } from "svelte";
  import { models } from "../lib/native.svelte.ts";
  import Models from "./Models.svelte";
  import SetupSample from "./SetupSample.svelte";

  let { page, onclose, onresume, showRecovery }: {
    page: "Wizard" | "Models" | null;
    onclose: () => void;
    onresume: () => void;
    showRecovery: boolean;
  } = $props();

  let step = $state<"welcome" | "voices" | "book">("welcome");
  let skipped = $state(false);
  let heading = $state<HTMLHeadingElement>();
  const verified = $derived(!models.error && models.report?.files.length === 2 &&
    models.report.files.every((file) => file.status === "pinned"));
  const ready = $derived(verified && !models.operation);
  const title = $derived(step === "welcome" ? "Welcome to Auloud Scribe"
    : step === "book" && verified ? "Add your first book"
    : ready ? "Play a sample" : "Set up voices");

  $effect(() => {
    if (page === "Wizard") heading?.focus();
  });

  function close(skip: boolean) {
    skipped = skip;
    step = "welcome";
    onclose();
  }

  async function addBook() {
    if (!ready) return;
    await models.run({ action: "verify" });
    if (!ready || page !== "Wizard" || step !== "book") return;
    close(false);
    await tick();
    document.getElementById("add-book")?.click();
  }
</script>

{#if page === "Models"}
  <Models />
{:else if page === "Wizard"}
  <section aria-label="First-run setup">
    {#key title}
      <h2 bind:this={heading} tabindex="-1">{title}</h2>
    {/key}
    {#if step === "welcome"}
      <p>Turn an EPUB or PDF into an audiobook with voices that run on your computer.</p>
    {:else if step === "book" && verified}
      <p>Choose an EPUB or PDF to start your audiobook.</p>
    {:else if ready}
      <SetupSample />
    {:else}
      <Models onboarding />
    {/if}
    <div class="actions">
      {#if step === "welcome"}
        <button type="button" class="primary" onclick={() => (step = "voices")}>Continue</button>
      {:else if step === "book" && verified}
        <button type="button" onclick={() => (step = "voices")}>Back</button>
        <button type="button" class="primary" disabled={!ready} onclick={addBook}>Add book</button>
      {:else}
        <button type="button" onclick={() => (step = "welcome")}>Back</button>
        <button type="button" class="primary" disabled={!ready} onclick={() => (step = "book")}>Next</button>
      {/if}
      <button type="button" onclick={() => close(true)}>Skip for now</button>
    </div>
  </section>
{:else if showRecovery && skipped && !verified}
  <aside>
    Set up voices before making audio.
    <button type="button" onclick={onresume}>Resume setup</button>
  </aside>
{/if}

<style>
  .actions { display: flex; flex-wrap: wrap; gap: var(--space); margin-block: var(--space); }
</style>
