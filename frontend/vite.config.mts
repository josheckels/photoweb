import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import tsconfigPaths from 'vite-tsconfig-paths';
import { resolve } from 'path';

// What the Spring Boot server answers rather than the SPA. Forwarding these in development gives the browser one
// origin, as in production, so the unlock cookie works and nothing needs CORS. They match by prefix. Written as
// objects because the string shorthand would rewrite the Host header.
const SERVER_PATHS = ['/api', '/img', '/unlock', '/rss', '/feed', '/categoryRSS', '/photoDetail'];

// https://vitejs.dev/config/
export default defineConfig({
  plugins: [
    react(),
    tsconfigPaths(),
  ],
  resolve: {
    alias: {
      '@': resolve(__dirname, './'),
    },
  },
  server: {
    port: 3000,
    // The server takes longer to start, so a page opened straight away would only show an error
    open: false,
    proxy: Object.fromEntries(
      SERVER_PATHS.map((path) => [path, { target: 'http://localhost:8080', changeOrigin: false }]),
    ),
  },
  build: {
    outDir: 'dist',
    emptyOutDir: true,
    sourcemap: true,
  },
});