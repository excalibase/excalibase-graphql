import react from '@vitejs/plugin-react';
import { defineConfig } from 'vitest/config';
import type { Plugin } from 'vite';
import { gzipAssets } from './vite.gzip.ts';

const OUT_DIR = 'dist';

// GraphiQL's stylesheet carries its typefaces as data: URLs, which the console's policy (font-src 'self') refuses.
// They are dropped, so the editor falls back to the console's own fonts instead of asking the policy for a hole.
const dropInlineFonts = (): Plugin => ({
  name: 'drop-inline-fonts',
  enforce: 'pre',
  transform(code, id) {
    return id.endsWith('.css') && code.includes('data:font') ? code.replace(/@font-face\s*\{[^}]*data:font[^}]*\}/g, '') : null;
  },
});

// The engine serves the build under /console, so every asset URL starts there. No sourcemaps and nothing inlined:
// the page the engine serves may not hold a script or a data: URL the policy would have to allow.
export default defineConfig({
  base: '/console/',
  plugins: [dropInlineFonts(), react(), gzipAssets(OUT_DIR)],
  build: {
    outDir: OUT_DIR,
    emptyOutDir: true,
    manifest: true,
    sourcemap: false,
    assetsInlineLimit: 0,
    modulePreload: { polyfill: false },
    // the editor is most of the size and the page needs it; a console served from the engine's own disk is not a download
    chunkSizeWarningLimit: 1000,
  },
  test: {
    environment: 'jsdom',
    include: ['src/**/*.test.{ts,tsx}'],
    setupFiles: ['./src/test/setup.ts'],
    restoreMocks: true,
  },
});
