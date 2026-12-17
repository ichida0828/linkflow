import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import path from 'node:path';

// 版の分け方: LINKFLOW_EDITION=store で Store 版（β版機能を出さない）。既定は git
const edition = process.env.LINKFLOW_EDITION?.trim().toLowerCase() === 'store' ? 'store' : 'git';

export default defineConfig({
  plugins: [react()],
  base: './',
  define: {
    __LINKFLOW_EDITION__: JSON.stringify(edition)
  },
  build: {
    outDir: 'dist',
    emptyOutDir: true
  },
  resolve: {
    alias: {
      '@': path.resolve(__dirname, 'src')
    }
  },
  server: {
    port: 5173,
    strictPort: true
  }
});
