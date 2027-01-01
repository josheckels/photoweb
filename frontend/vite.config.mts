import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import tailwindcss from '@tailwindcss/vite';
import { execFileSync } from 'child_process';
import { resolve } from 'path';

// What the Spring Boot server answers rather than the SPA. Forwarding these in development gives the browser one
// origin, as in production, so the unlock cookie works and nothing needs CORS. They match by prefix. Written as
// objects because the string shorthand would rewrite the Host header.
const SERVER_PATHS = ['/api', '/img', '/unlock', '/rss', '/feed', '/categoryRSS', '/photoDetail'];

function git(...args: string[]): string {
  return execFileSync('git', args, {
    cwd: import.meta.dirname, encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'],
  }).trim();
}

// The commit being built, with a + if anything in frontend/ differs from it. Changes elsewhere don't count, because
// they aren't in the bundle. A build outside a git checkout still works.
function getCommit(): string {
  try {
    return git('rev-parse', '--short', 'HEAD') + (git('status', '--porcelain', '--', '.') ? '+' : '');
  } catch {
    return 'unknown';
  }
}

// https://vitejs.dev/config/
export default defineConfig(({ command }) => {
  // Null under the development server, which always serves the current source
  const buildInfo = command === 'build' ? { commit: getCommit(), time: new Date().toISOString() } : null;

  return {
    define: {
      __BUILD_INFO__: JSON.stringify(buildInfo),
    },
    plugins: [
      react(),
      tailwindcss(),
      {
        // So that curl can tell which build a server has
        name: 'build-meta',
        transformIndexHtml: () => [{
          tag: 'meta',
          attrs: { name: 'build', content: buildInfo ? `${buildInfo.commit} ${buildInfo.time}` : 'development' },
          injectTo: 'head',
        }],
      },
    ],
    resolve: {
      alias: {
        '@': resolve(import.meta.dirname, './'),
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
  };
});
