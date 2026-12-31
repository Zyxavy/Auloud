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
  const chapters = [...reader.children];
  const lines = [...reader.querySelectorAll("button")];
  const segments = document.querySelectorAll(".rail span");
  const previous = document.querySelector("#previous");
  const next = document.querySelector("#next");
  const position = document.querySelector("#position");
  let current = lines.findIndex(line => line.matches('[aria-pressed="true"]'));

  function selectSentence(index) {
    if (!lines[index]) return;
    lines[current].setAttribute("aria-pressed", false);
    current = index;
    const line = lines[index];
    line.setAttribute("aria-pressed", true);
    const chapter = chapters.indexOf(line.parentElement);
    chapters.forEach((group, i) => {
      group.hidden = i !== chapter;
      segments[i].className = i < chapter ? "heard" : i === chapter ? "current" : "";
    });
    const excerpt = [...line.parentElement.children];
    position.textContent = `Chapter ${chapter + 1} of ${chapters.length} \u00b7 ${excerpt.indexOf(line) + 1}/${excerpt.length}`;
    previous.setAttribute("aria-disabled", index === 0);
    next.setAttribute("aria-disabled", index === lines.length - 1);
  }

  chapters.forEach((group, i) => {
    const sentences = [...group.children].map(line => line.lastElementChild.textContent);
    segments[i].style.flexGrow = sentences.join(" ").length;
  });
  lines.forEach((line, i) => line.onclick = () => selectSentence(i));
  previous.onclick = () => selectSentence(current - 1);
  next.onclick = () => selectSentence(current + 1);
  selectSentence(current);
  document.querySelector(".transport").hidden = false;
  modes.forEach(button => button.onclick = () => setPaper(button.dataset.mode));
  document.querySelector("#cues").onchange = event => {
    reader.classList.toggle("no-cues", !event.target.checked);
  };
}

const gallery = document.querySelector("#gallery");
if (gallery?.showModal) {
  for (const link of document.querySelectorAll("figure a")) {
    link.onclick = event => {
      if (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
      event.preventDefault();
      const image = gallery.querySelector("img");
      image.src = link.href;
      image.alt = link.querySelector("img").alt;
      gallery.querySelector("#original").href = link.href;
      gallery.querySelector("#caption").textContent = link.nextElementSibling.textContent;
      gallery.showModal();
    };
  }
}

const topics = [...document.querySelectorAll(".guides nav a")];
if (topics.length) {
  const sections = topics.map(link => document.querySelector(link.hash));
  let activeTopic;
  function updateTopic() {
    const atEnd = window.scrollY + innerHeight >= root.scrollHeight - 1;
    const index = atEnd ? topics.length - 1 : sections.findLastIndex(section =>
      section.getBoundingClientRect().top <= innerHeight * 0.35);
    const topic = topics[Math.max(0, index)];
    if (topic === activeTopic) return;
    activeTopic?.removeAttribute("aria-current");
    activeTopic = topic;
    activeTopic.setAttribute("aria-current", "location");
  }
  updateTopic();
  window.addEventListener("scroll", updateTopic, { passive: true });
  window.addEventListener("resize", updateTopic);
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
  if (!Array.isArray(release?.assets) || !release.published_at) return;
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
      if (id === "sums") link.textContent = "Check release notes for hashes";
      else link.textContent = "Check release for " + (id === "windows" ? "Windows" : "Player " + id);
      continue;
    }
    link.href = asset.browser_download_url;
    if (id === "sums") link.textContent = asset.name;
    const size = asset.size < 1048576 ? Math.ceil(asset.size / 1024) + " KB" : (asset.size / 1048576).toFixed(1) + " MB";
    if (id === "windows") link.textContent = "Download Windows installer";
    const sizeCell = document.getElementById(id + "-size");
    if (sizeCell) sizeCell.textContent = size;
    else link.textContent += " · " + size;
    if (id === "windows") {
      document.querySelector("#feedback").textContent = "";
      command.textContent = "Get-FileHash -LiteralPath '.\\" + asset.name.replaceAll("'", "''") + "' -Algorithm SHA256";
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
      summary.textContent = (first || item.name || "Published release")
        .replace(/\[([^\]]+)\]\([^)]+\)/g, "$1")
        .replace(/[*\x60]|\p{Extended_Pictographic}|\uFE0F/gu, "")
        .replace(/\u002D>|[\u2013\u2014\u2190-\u21FF]|:\s+/g, " ").slice(0, 420);
      card.append(title, summary);
    }
    const link = card.querySelector("a") || document.createElement("a");
    link.href = item.html_url;
    link.textContent = "Full release notes";
    link.setAttribute("aria-label", "Full release notes for " + item.tag_name);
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
