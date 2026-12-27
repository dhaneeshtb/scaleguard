import { defineConfig } from 'vitest/config';
import react from '@vitejs/plugin-react';

// PUBLIC_URL is where the UI is served: /adminui inside the server (build.sh), the site root otherwise.
const publicUrl = (process.env.PUBLIC_URL || '').replace(/\/$/, '');

export default defineConfig({
  base: publicUrl + '/',
  plugins: [react()],
  define: {
    'process.env.PUBLIC_URL': JSON.stringify(publicUrl),
    'process.env.REACT_APP_HASH_ROUTER': JSON.stringify(process.env.REACT_APP_HASH_ROUTER || ''),
  },
  server: { port: 3000, strictPort: true, open: true },
  build: {
    outDir: process.env.BUILD_PATH || 'build',
    emptyOutDir: true,
    sourcemap: process.env.GENERATE_SOURCEMAP !== 'false',
    chunkSizeWarningLimit: 2500,
    // make-release.sh, build-preview.sh and the server's cache headers rely on static/{js,css}/main.*
    rollupOptions: {
      input: { main: 'index.html' },
      output: {
        entryFileNames: 'static/js/main.[hash].js',
        chunkFileNames: 'static/js/[name].[hash].chunk.js',
        assetFileNames: (a) => (a.names?.[0]?.endsWith('.css') ? 'static/css/[name].[hash][extname]' : 'static/media/[name].[hash][extname]'),
      },
    },
  },
  test: { environment: 'jsdom', globals: true, setupFiles: './src/setupTests.ts' },
});
