import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { defineConfig } from 'vitest/config';

const __dirname = path.dirname(fileURLToPath(import.meta.url));

export default defineConfig({
  resolve: {
    alias: {
      // Node 上の Vitest で RelayRoom を単体テストするための cloudflare:workers シム
      'cloudflare:workers': path.resolve(__dirname, 'tests/cfWorkersMock.ts'),
    },
  },
  test: {
    environment: 'node',
    include: ['tests/**/*.test.ts'],
  },
});
