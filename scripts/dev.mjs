import { spawn } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import http from 'node:http';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const rootDir = path.resolve(__dirname, '..');
const backendDir = path.join(rootDir, 'backend');
const frontendDir = path.join(rootDir, 'frontend');

const isWin = process.platform === 'win32';

function resolveMavenCmd() {
  if (isWin) {
    const knownWinMvn = 'C:\\Program Files\\apache-maven-3.9.11\\bin\\mvn.cmd';
    if (fs.existsSync(knownWinMvn)) return `"${knownWinMvn}"`;
    const mvnw = path.join(backendDir, 'mvnw.cmd');
    if (fs.existsSync(mvnw)) return `"${mvnw}"`;
    return 'mvn.cmd';
  }
  const mvnw = path.join(backendDir, 'mvnw');
  return fs.existsSync(mvnw) ? './mvnw' : 'mvn';
}

function checkUrl(url) {
  return new Promise((resolve) => {
    const req = http.get(url, { timeout: 2000 }, (res) => {
      res.resume();
      resolve(res.statusCode >= 200 && res.statusCode < 400);
    });
    req.on('error', () => resolve(false));
    req.on('timeout', () => {
      req.destroy();
      resolve(false);
    });
  });
}

async function waitForUrl(url, label, timeoutMs = 120000) {
  const start = Date.now();
  while (Date.now() - start < timeoutMs) {
    if (await checkUrl(url)) return true;
    await new Promise((r) => setTimeout(r, 1000));
  }
  throw new Error(`Timed out waiting for ${label} at ${url}`);
}

function pipePrefixed(stream, prefix, target) {
  let buffer = '';
  stream.on('data', (chunk) => {
    buffer += chunk.toString();
    const lines = buffer.split(/\r?\n/);
    buffer = lines.pop() ?? '';
    for (const line of lines) {
      if (line.length > 0) target.write(`${prefix} ${line}\n`);
    }
  });
  stream.on('end', () => {
    if (buffer.length > 0) target.write(`${prefix} ${buffer}\n`);
  });
}

function killTree(child) {
  if (!child || !child.pid) return;
  try {
    if (isWin) {
      spawn('taskkill', ['/pid', String(child.pid), '/T', '/F'], { stdio: 'ignore', shell: true });
    } else {
      child.kill('SIGTERM');
    }
  } catch {}
}

let backendProc = null;
let frontendProc = null;
let shuttingDown = false;

function shutdown(exitCode = 0) {
  if (shuttingDown) return;
  shuttingDown = true;
  console.log('\n[AEGIS] Stopping frontend and backend servers...');
  killTree(frontendProc);
  killTree(backendProc);
  setTimeout(() => process.exit(exitCode), 500);
}

process.on('SIGINT', () => shutdown(0));
process.on('SIGTERM', () => shutdown(0));

async function main() {
  console.log('===================================================');
  console.log(' AEGIS DISPATCH • Full-Stack Production Dev Launcher');
  console.log('===================================================');

  const backendAlreadyUp = await checkUrl('http://127.0.0.1:8080/api/health');
  if (backendAlreadyUp) {
    console.log('[BACKEND] Already running on http://localhost:8080');
  } else {
    console.log('[BACKEND] Starting Spring Boot on port 8080...');
    const mvnCmd = resolveMavenCmd();
    backendProc = spawn(`${mvnCmd} spring-boot:run`, {
      cwd: backendDir,
      shell: true,
      stdio: ['ignore', 'pipe', 'pipe'],
    });
    pipePrefixed(backendProc.stdout, '[BACKEND]', process.stdout);
    pipePrefixed(backendProc.stderr, '[BACKEND]', process.stderr);

    backendProc.on('exit', (code) => {
      if (!shuttingDown) {
        console.error(`[BACKEND] Exited unexpectedly with code ${code}`);
        shutdown(code || 1);
      }
    });

    await waitForUrl('http://127.0.0.1:8080/api/health', 'Backend API');
    console.log('[BACKEND] Health UP at http://localhost:8080/api/health');
  }

  const frontendAlreadyUp = await checkUrl('http://127.0.0.1:5173/');
  if (frontendAlreadyUp) {
    console.log('[FRONTEND] Already running on http://localhost:5173');
  } else {
    console.log('[FRONTEND] Starting Vite dev server on port 5173...');
    const npmCmd = isWin ? 'npm.cmd' : 'npm';
    frontendProc = spawn(`${npmCmd} run dev -- --host 0.0.0.0 --port 5173`, {
      cwd: frontendDir,
      shell: true,
      stdio: ['ignore', 'pipe', 'pipe'],
    });
    pipePrefixed(frontendProc.stdout, '[FRONTEND]', process.stdout);
    pipePrefixed(frontendProc.stderr, '[FRONTEND]', process.stderr);

    frontendProc.on('exit', (code) => {
      if (!shuttingDown) {
        console.error(`[FRONTEND] Exited unexpectedly with code ${code}`);
        shutdown(code || 1);
      }
    });

    await waitForUrl('http://127.0.0.1:5173/', 'Frontend UI');
  }

  console.log('\n===================================================');
  console.log(' AEGIS DISPATCH IS LIVE');
  console.log(' Web Application:  http://localhost:5173/');
  console.log(' Admin Console:    http://localhost:5173/admin/login');
  console.log(' Backend API:      http://localhost:8080/api');
  console.log(' Health Endpoint:  http://localhost:8080/api/health');
  console.log(' Swagger API Docs: http://localhost:8080/swagger-ui.html');
  console.log(' Press Ctrl+C to stop both servers.');
  console.log('===================================================\n');
}

main().catch((err) => {
  console.error('[AEGIS] Startup failed:', err.message);
  shutdown(1);
});
