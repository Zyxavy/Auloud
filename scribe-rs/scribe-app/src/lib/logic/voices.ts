// Friendly voice display labels from describe_voice metadata (display only; wire IDs stay raw).
import type { VoiceDetail } from "../api/types.ts";

const KOKORO_LOCALES: Record<string, string> = {
  a: "American",
  b: "British",
  e: "Spanish",
  h: "Hindi",
  i: "Italian",
  j: "Japanese",
  p: "Portuguese",
  z: "Chinese",
};

const KOKORO_GENDERS: Record<string, string> = {
  f: "female",
  m: "male",
};

const KOKORO_PREFIX = /^([abehijpz]|f)([fm])_(.+)$/i;
const PIPER_STEM = /^([A-Za-z]{2})_([A-Za-z]{2})-(.+)$/;
const PIPER_QUALITIES: Record<string, string> = {
  x_low: "Extra low",
  low: "Low",
  medium: "Medium",
  high: "High",
};

function titleCase(text: string): string {
  return text
    .split(/[_\-\s]+/)
    .filter(Boolean)
    .map((part) => part.charAt(0).toUpperCase() + part.slice(1).toLowerCase())
    .join(" ");
}

function parsePiper(voiceId: string): { display: string; locale: string; quality: string | null } | null {
  const match = PIPER_STEM.exec(voiceId);
  if (!match) return null;
  const locale = `${match[1]}-${match[2]}`;
  const rest = match[3];
  const segments = rest.split("-");
  const last = segments.at(-1)?.toLowerCase() ?? "";
  let quality: string | null = null;
  if (segments.length > 1 && last in PIPER_QUALITIES) {
    quality = PIPER_QUALITIES[last];
    segments.pop();
  }
  const display = titleCase(segments.join(" ")) || voiceId;
  return { display, locale, quality };
}

/** Fallback metadata mirroring Python describe_voice when the catalog has not loaded yet. */
export function describeVoiceFallback(voiceId: string): VoiceDetail {
  const piper = parsePiper(voiceId);
  if (piper) return { name: voiceId, locale: piper.locale, gender: "unknown" };
  const kokoro = KOKORO_PREFIX.exec(voiceId);
  if (kokoro) {
    const lang = kokoro[1].toLowerCase();
    const sex = kokoro[2].toLowerCase();
    return {
      name: voiceId,
      locale: KOKORO_LOCALES[lang] ?? "unknown",
      gender: KOKORO_GENDERS[sex] ?? "unknown",
    };
  }
  return { name: voiceId, locale: "unknown", gender: "unknown" };
}

function formatLocale(locale: string | undefined): string | null {
  if (!locale || locale.toLowerCase() === "unknown") return null;
  if (locale === "American") return "American English";
  if (locale === "British") return "British English";
  return locale.replace("_", "-");
}

function formatGender(gender: string | undefined): string | null {
  if (!gender) return null;
  const lower = gender.toLowerCase();
  if (lower === "female") return "Female";
  if (lower === "male") return "Male";
  return null;
}

/** Short human name for a voice ID (e.g. "af_bella" -> "Bella", "en_US-ryan-low" -> "Ryan"). */
export function voiceDisplayName(voiceId: string): string {
  const piper = parsePiper(voiceId);
  if (piper) return piper.display;
  const kokoro = KOKORO_PREFIX.exec(voiceId);
  if (kokoro) return titleCase(kokoro[3]);
  return voiceId;
}

/** Secondary metadata parts (locale, gender, Piper quality), joined with middle dots. */
export function formatVoiceMeta(voiceId: string, detail?: VoiceDetail): string {
  const info = detail ?? describeVoiceFallback(voiceId);
  const piper = parsePiper(voiceId);
  const parts: string[] = [];
  const locale = formatLocale(info.locale);
  if (locale) parts.push(locale);
  const gender = formatGender(info.gender);
  if (gender) parts.push(gender);
  if (piper?.quality) parts.push(piper.quality);
  return parts.join(" · ");
}

/** Full display label for dropdowns and playback notices (e.g. "Bella · American English · Female"). */
export function formatVoiceLabel(voiceId: string, detail?: VoiceDetail): string {
  const name = voiceDisplayName(voiceId);
  const meta = formatVoiceMeta(voiceId, detail);
  return meta ? `${name} · ${meta}` : name;
}
