const root = document.documentElement;
const system = matchMedia("(prefers-color-scheme: dark)");
const toggle = document.querySelector("#theme");
const reader = document.querySelector("#reader");
const modes = document.querySelectorAll("[data-mode]");
let preference;
try {
  preference = localStorage.getItem("auloud-theme");
} catch { /* Storage may be disabled. */ }

function setPaper(mode) {
  reader.dataset.theme = mode;
  modes.forEach(button => button.setAttribute("aria-pressed", button.dataset.mode === mode));
}

function applyTheme() {
  const dark = preference ? preference === "dark" : system.matches;
  root.dataset.theme = dark ? "dark" : "light";
  toggle.textContent = dark ? "Light mode" : "Dark mode";
  if (reader) setPaper(root.dataset.theme);
}
applyTheme();
system.addEventListener("change", applyTheme);
toggle.hidden = false;
toggle.onclick = () => {
  preference = root.dataset.theme === "dark" ? "light" : "dark";
  applyTheme();
  try {
    localStorage.setItem("auloud-theme", preference);
  } catch { /* Keep the selection for this page. */ }
};

if (reader) {
  for (const line of reader.children) {
    line.onclick = () => {
      reader.querySelector('[aria-pressed="true"]').setAttribute("aria-pressed", false);
      line.setAttribute("aria-pressed", true);
    };
  }
  modes.forEach(button => button.onclick = () => setPaper(button.dataset.mode));
  document.querySelector("#cues").onchange = event => {
    reader.classList.toggle("no-cues", !event.target.checked);
  };
}

const api = "https://api.github.com/repos/Zyxavy/Auloud/releases";
const latest = document.querySelector("#latest");
const releases = document.querySelector("#releases");
const command = document.querySelector("#command");

async function load(path) {
  const response = await fetch(api + path);
  if (!response.ok) throw new Error("Release data unavailable");
  return response.json();
}

function downloads(release) {
  latest.textContent = release.tag_name + " · " + release.published_at.slice(0, 10);
  latest.href = release.html_url;
  const files = {
    windows: /scribe.*\.exe$/i,
    core: /core.*\.apk$/i,
    full: /full.*\.apk$/i,
    sums: /^SHA256SUMS\.txt$/i
  };
  for (const [id, pattern] of Object.entries(files)) {
    const link = document.getElementById(id);
    const asset = release.assets.find(file => pattern.test(file.name) && !/testsigned/i.test(file.name));
    if (!asset) {
      link.href = release.html_url;
      if (id !== "sums") link.textContent = "Check release for " + (id === "windows" ? "Windows" : "Player " + id);
      continue;
    }
    link.href = asset.browser_download_url;
    if (id === "sums") link.textContent = asset.name;
    const size = asset.size < 1048576 ? Math.ceil(asset.size / 1024) + " KB" : (asset.size / 1048576).toFixed(1) + " MB";
    link.textContent += " · " + size;
    if (id === "windows") {
      command.textContent = "Get-FileHash -Algorithm SHA256 -LiteralPath '.\\" + asset.name.replaceAll("'", "''") + "'";
    }
  }
}

function historyCards(items) {
  const cards = new Map([...releases.children].map(card => [card.dataset.tag, card]));
  const published = document.createDocumentFragment();
  for (const item of items) {
    if (item.draft || !item.published_at) continue;
    const card = cards.get(item.tag_name) || document.createElement("article");
    card.className = "panel";
    card.querySelector(".label")?.remove();
    const date = document.createElement("span");
    date.className = "label";
    date.textContent = item.published_at.slice(0, 10) + (item.prerelease ? " · Preview" : "");
    card.prepend(date);
    if (!card.querySelector("h2")) {
      const title = document.createElement("h2");
      title.textContent = item.tag_name;
      const summary = document.createElement("p");
      const first = item.body?.split(/\r?\n\s*\r?\n/).find(block => !/^[#|]/.test(block.trim()));
      summary.textContent = (first || item.name || "Published release").replace(/\[([^\]]+)\]\([^)]+\)/g, "$1")
        .replace(/[*\x60]/g, "").replace(/->|[\u2013\u2014\u2192]/g, " ").slice(0, 420);
      card.append(title, summary);
    }
    const link = card.querySelector("a") || document.createElement("a");
    link.href = item.html_url;
    link.textContent = "Full release notes";
    card.append(link);
    published.append(card);
  }
  const upcoming = releases.querySelector('[data-tag="v4.1.0"]');
  if (upcoming) upcoming.after(published);
  else releases.prepend(published);
}

// The HTML includes the last known links and notes for offline and rate-limited visits.
if (latest) {
  const copy = document.querySelector("#copy");
  copy.hidden = false;
  copy.onclick = async () => {
    const feedback = document.querySelector("#feedback");
    try {
      await navigator.clipboard.writeText(command.textContent);
      feedback.textContent = "Copied";
    } catch {
      window.getSelection().selectAllChildren(command);
      feedback.textContent = "Copy the selected command.";
    }
  };
  load("/latest").then(downloads).catch(() => {});
}
if (releases) load("?per_page=10").then(historyCards).catch(() => {});
