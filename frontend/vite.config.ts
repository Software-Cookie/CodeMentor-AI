// Vite build configuration: React + Tailwind v4 plugin; Vitest runs unit tests in a Node environment.
import { defineConfig } from "vitest/config";
import react from "@vitejs/plugin-react";
import tailwindcss from "@tailwindcss/vite";

export default defineConfig({
  plugins: [react(), tailwindcss()],
  server: { port: 5173 },
  test: { environment: "node", include: ["src/**/*.test.ts"] },
});
