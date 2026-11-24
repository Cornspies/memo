import { svelte } from "@sveltejs/vite-plugin-svelte";
import { defineConfig } from "vite";

export default defineConfig({
  plugins: [svelte()],
  build: {
    target: "es2022",
    // Disabled to comply with the server CSP.
    modulePreload: { polyfill: false },
    assetsInlineLimit: 0,
  },
  worker: { format: "es" },
  // Proxy /api to local memo-server during dev.
  server: { proxy: { "/api": "http://127.0.0.1:8080" } },
});
