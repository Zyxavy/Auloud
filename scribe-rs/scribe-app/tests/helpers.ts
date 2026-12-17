import { readFileSync } from "node:fs";
import type { Page } from "@playwright/test";

const API = "http://127.0.0.1:8137";

/** Two seconds of silence, long enough to exercise the playback controls. */
export function silentWav(): Buffer {
  const wav = Buffer.alloc(44 + 32000);
  wav.write("RIFF", 0);
  wav.writeUInt32LE(36 + 32000, 4);
  wav.write("WAVEfmt ", 8);
  wav.writeUInt32LE(16, 16);
  wav.writeUInt16LE(1, 20);
  wav.writeUInt16LE(1, 22);
  wav.writeUInt32LE(8000, 24);
  wav.writeUInt32LE(16000, 28);
  wav.writeUInt16LE(2, 32);
  wav.writeUInt16LE(16, 34);
  wav.write("data", 36);
  wav.writeUInt32LE(32000, 40);
  return wav;
}

/** ~2.1 seconds of silent MPEG1 Layer 3 mono audio (128 kbps, 44.1 kHz). */
export function silentMp3(frames = 80): Buffer {
  const frameSize = 417;
  const mp3 = Buffer.alloc(frameSize * frames);
  for (let i = 0; i < frames; i++) {
    const off = i * frameSize;
    mp3[off] = 0xff;
    mp3[off + 1] = 0xfb;
    mp3[off + 2] = 0x90;
    mp3[off + 3] = 0xc4;
  }
  return mp3;
}

/** A fixture file name, or an inline answer. Error fixtures ({status, body}) set the status. */
export type Answer = string | { status?: number; body: unknown };

const defaults: Record<string, Answer> = {
  "GET /api/health": "health.json",
  "GET /api/version": "version.json",
  "GET /api/books": "books-empty.json",
  "GET /api/settings": "settings.json",
  "GET /api/jobs": "jobs-empty.json",
  "GET /api/gpu": { body: {
    detected: false, name: null, overlay: "none", overlay_dir: null, active: false,
    restart_required: false, license_url: "https://docs.nvidia.com/cuda/eula/index.html",
  } },
};

function load(answer: Answer): { status: number; body: unknown } {
  if (typeof answer !== "string") return { status: answer.status ?? 200, body: answer.body };
  const json = JSON.parse(readFileSync(new URL(`./fixtures/${answer}`, import.meta.url), "utf8"));
  return answer.startsWith("error-") ? json : { status: 200, body: json };
}

/** Serve `${API}/api/**` from fixtures. Keys are "METHOD /api/path"; unknown routes give 404 {detail}. */
export async function installApi(page: Page, overrides: Record<string, Answer> = {}): Promise<void> {
  const answers = { ...defaults, ...overrides };
  await page.route(`${API}/api/**`, async (route) => {
    const req = route.request();
    const cors = {
      "Access-Control-Allow-Origin": req.headers()["origin"] ?? "*",
      "Access-Control-Allow-Headers": "X-Auloud-Token, Content-Type, Last-Event-ID",
      "Access-Control-Allow-Methods": "GET, POST, PUT, PATCH, DELETE",
      Vary: "Origin",
    };
    if (req.method() === "OPTIONS") return route.fulfill({ status: 204, headers: cors });
    const key = `${req.method()} ${new URL(req.url()).pathname}`;
    const answer = answers[key];
    const { status, body } = answer ? load(answer) : { status: 404, body: { detail: "Not Found" } };
    await route.fulfill({ status, headers: cors, contentType: "application/json", body: JSON.stringify(body) });
  });
}
