<script lang="ts">
  let { title, author, compact = false }: {
    title: string;
    author?: string | null;
    compact?: boolean;
  } = $props();

  // Match Kotlin String.hashCode so the same title gets the same cover on Player.
  function isSecondary(text: string): boolean {
    let hash = 0;
    for (let i = 0; i < text.length; i++) hash = (31 * hash + text.charCodeAt(i)) | 0;
    return (hash & 1) === 1;
  }

  let secondary = $derived(isSecondary(title));
</script>

<span
  class={["cover", { secondary, compact }]}
  data-cover-tone={secondary ? "secondary" : "primary"}
  aria-hidden="true"
>
  <span class="title" data-text={title}></span>
  {#if author}<span class="author" data-text={author}></span>{/if}
</span>

<style>
  .cover {
    display: flex;
    flex-direction: column;
    justify-content: space-between;
    gap: var(--space);
    flex: none;
    inline-size: 6rem;
    block-size: 8rem;
    padding: 0.65rem;
    border-radius: var(--radius);
    border: 1px solid var(--outline);
    background: var(--primary-container);
    color: var(--on-primary-container);
    text-align: start;
    overflow: hidden;
  }
  .compact {
    inline-size: 4.25rem;
    block-size: 5.75rem;
    gap: var(--space-xs);
    padding: 0.4rem;
  }
  .secondary {
    background: var(--secondary-container);
    color: var(--on-secondary-container);
  }
  .title,
  .author {
    display: -webkit-box;
    -webkit-box-orient: vertical;
    overflow: hidden;
    overflow-wrap: break-word;
  }
  .title::before,
  .author::before {
    content: attr(data-text);
  }
  .title {
    font: 600 0.96rem/1.12 var(--display-font);
    -webkit-line-clamp: 4;
    line-clamp: 4;
  }
  .compact .title {
    font: 600 0.72rem/1.12 var(--display-font);
    -webkit-line-clamp: 3;
    line-clamp: 3;
  }
  .author {
    font: 700 0.6875rem/1.2 var(--cue-font);
    text-transform: uppercase;
    letter-spacing: 0.06em;
    -webkit-line-clamp: 2;
    line-clamp: 2;
  }
  .compact .author {
    font-size: 0.5625rem;
    -webkit-line-clamp: 1;
    line-clamp: 1;
  }
</style>
