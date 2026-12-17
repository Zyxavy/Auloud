import { defineConfig } from "@playwright/test";

export default defineConfig({
  testDir: "tests",
  testMatch: "**/*.spec.ts",
  forbidOnly: true,
  reporter: [["list"], ["html", { open: "never" }]],
  use: {
    screenshot: "on",
    trace: "retain-on-failure",
    baseURL: "http://localhost:1420",
    colorScheme: process.env.AULOUD_TEST_THEME === "dark" ? "dark" : "light",
    reducedMotion: "reduce",
  },
  projects: [{ name: "chromium", use: { browserName: "chromium" } }],
  webServer: {
    command: "npm run build && npx --no-install vite preview --port 1420 --strictPort",
    url: "http://localhost:1420",
    reuseExistingServer: false,
  },
});
