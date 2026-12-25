import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { preview } from 'vite';

const port = 5000;
const host = '127.0.0.1';
const server = await preview({ preview: { host, port, strictPort: true } });
try {
  const axe = spawn(
    process.execPath,
    [
      fileURLToPath(
        new URL(
          '../node_modules/@axe-core/cli/dist/src/bin/cli.js',
          import.meta.url
        )
      ),
      `http://${host}:${port}/index.html`,
      `http://${host}:${port}/play.html`,
      ...(process.env.CHROMEDRIVER_PATH
        ? ['--chromedriver-path', process.env.CHROMEDRIVER_PATH]
        : []),
      ...(process.env.CHROME_PATH ? ['--chrome-path', process.env.CHROME_PATH] : []),
      '--chrome-options=--no-sandbox',
      '--exit',
    ],
    { stdio: 'inherit' }
  );
  process.exitCode = await new Promise((resolve, reject) => {
    axe.once('error', reject);
    axe.once('close', (code) => resolve(code ?? 1));
  });
} finally {
  await server.close();
}
