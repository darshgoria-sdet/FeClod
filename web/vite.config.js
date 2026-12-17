import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

// The build goes into the studio's own static files and is kept with the source, so running
// the tool needs no Node. Fixed names: the server tells the browser never to store them.
export default defineConfig({
    plugins: [react()],
    publicDir: false,
    build: {
        outDir: '../src/main/resources/static/app',
        emptyOutDir: true,
        rollupOptions: {
            input: 'src/main.tsx',
            output: { entryFileNames: 'app.js', chunkFileNames: '[name].js', assetFileNames: 'app[extname]' },
        },
    },
    server: { proxy: { '/api': 'http://127.0.0.1:8787', '/css': 'http://127.0.0.1:8787', '/js': 'http://127.0.0.1:8787', '/fonts': 'http://127.0.0.1:8787' } },
});
