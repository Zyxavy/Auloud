<script lang="ts">
  import SymbolIcon from "./Symbol.svelte";
  import { onDestroy } from "svelte";
  import { get } from "../lib/api/client.ts";
  import type { Job } from "../lib/api/types.ts";
  import { loadClip, playBlob } from "../lib/audition.ts";

  const voice = "af_heart";
  let playback = $state<"idle" | "preparing" | "playing">("idle");
  let note = $state("");
  let request = 0;
  let stopAudio: (() => void) | undefined;

  function stop() {
    request++;
    stopAudio?.();
    stopAudio = undefined;
    playback = "idle";
    note = "";
  }

  onDestroy(stop);

  async function play() {
    const current = ++request;
    playback = "preparing";
    note = "Preparing sample…";
    try {
      let clip = await loadClip(voice, "kokoro");
      if (current !== request) return;
      if (clip.kind === "queued") {
        if (!clip.jobId) throw new Error("Scribe did not return a sample job.");
        const path = `/api/jobs/${encodeURIComponent(clip.jobId)}`;
        while (current === request) {
          const job = await get<Job>(path);
          if (current !== request) return;
          if (job.state === "done") break;
          if (job.state !== "queued" && job.state !== "running") {
            throw new Error(job.error?.message ?? "The sample job did not finish.");
          }
          await new Promise((resolve) => setTimeout(resolve, 750));
        }
        if (current !== request) return;
        clip = await loadClip(voice, "kokoro");
        if (current !== request) return;
      }
      if (clip.kind !== "clip") throw new Error("Scribe could not load the sample audio.");
      playback = "playing";
      note = "Playing sample.";
      const player = playBlob(clip.blob, (failed) => {
        if (current !== request) return;
        stopAudio = undefined;
        playback = "idle";
        note = failed ? "Could not play the sample. Try again." : "Sample finished.";
      });
      stopAudio = player.stop;
      await player.started;
    } catch (err) {
      if (current !== request) return;
      playback = "idle";
      note = `Could not play the sample. ${err instanceof Error ? err.message : "Try again."}`;
    }
  }
</script>

<button type="button" class="primary" onclick={() => playback === "idle" ? play() : stop()}>
  <SymbolIcon name={playback === "idle" ? "play_arrow" : "stop"} />{playback === "idle" ? "Play sample" : playback === "preparing" ? "Stop waiting" : "Stop sample"}
</button>
<p role="status">{note}</p>
