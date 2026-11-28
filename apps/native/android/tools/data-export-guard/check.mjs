#!/usr/bin/env node
// Checks the page-side size guard for data: exports (checkDataUrl in ExportScript.kt) against
// the fetch() of real engines. See "Check the data: export guard against real browsers" in
// docs/android.md.
//
//   node android/tools/data-export-guard/check.mjs [--engine node|chrome|both] [--negative-control]
//
// Exit 0: the property holds in every engine that ran.
// Exit 1: a finding. The guard under-counts, refuses an ordinary export, or is not called.
// Exit 2: the check could not run or no longer describes the code.

import { spawn } from 'node:child_process';
import { existsSync, mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';

const here = dirname(fileURLToPath(import.meta.url));
const sources = resolve(here, '../../app/src/main/kotlin/dev/tlconde/drawshell');
const SCRIPT = join(sources, 'ExportScript.kt');
const RULES = join(sources, 'FileRules.kt');

class CannotRun extends Error {}

function need(condition, message) {
  if (!condition) throw new CannotRun(message);
}

// The guard text, exactly as the app ships it. Only Kotlin's `${'$'}` escape is resolved.
function readGuard() {
  const kotlin = readFileSync(SCRIPT, 'utf8');
  const from = kotlin.indexOf('function hexVal(c) {');
  const to = kotlin.indexOf('async function openSource(tr, p) {');
  need(from >= 0 && to > from, 'ExportScript.kt no longer has hexVal() followed by openSource(); update readGuard().');
  const guard = kotlin.slice(from, to).split("${'$'}").join('$');
  need(guard.includes('function checkDataUrl(href, start) {'), 'checkDataUrl(href, start) was renamed or moved; update readGuard().');
  need(!/\$\{|\$[A-Za-z_]/.test(guard), 'The guard now uses a Kotlin template; resolve it in readGuard().');

  // core.js repeats these two lines of plan(). If they change, makeGuard() must change with them.
  for (const line of [
    'while (start < raw.length && raw.charCodeAt(start) <= 0x20) start++;',
    "if (raw.slice(start, start + 5).toLowerCase() === 'data:') {",
  ]) need(kotlin.includes(line), `plan() no longer contains: ${line}\nUpdate makeGuard() in core.js to match plan().`);

  const opener = kotlin.slice(to);
  const call = opener.indexOf('checkDataUrl(p.href, p.start);');
  const fetchCall = opener.indexOf('origFetch.call(window, p.href, init)');
  need(fetchCall >= 0, 'openSource() no longer calls origFetch.call(window, p.href, init); update readGuard().');
  return { guard, calledBeforeFetch: call >= 0 && call < fetchCall };
}

function readConstants() {
  const kotlin = readFileSync(RULES, 'utf8');
  const cap = kotlin.match(/const val MAX_EXPORT_BYTES: Long = (\d+)L \* (\d+) \* (\d+)\n/);
  const header = kotlin.match(/const val MAX_DATA_URL_HEADER_CHARS = (\d+)\n/);
  const ceiling = kotlin.includes('const val MAX_DATA_URL_CHARS: Long = MAX_DATA_URL_HEADER_CHARS + MAX_EXPORT_BYTES * 3L\n');
  need(cap && header && ceiling, 'FileRules.kt no longer declares the three data: size constants in the expected form; update readConstants().');
  return { cap: cap[1] * cap[2] * cap[3], headerLimit: Number(header[1]) };
}

function loadCore() {
  const text = readFileSync(join(here, 'core.js'), 'utf8');
  return { text, ...new Function(`${text}\nreturn { runGuardCheck, makeGuard };`)() };
}

function findChrome() {
  const candidates = [
    process.env.CHROME_BIN,
    '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
    '/Applications/Chromium.app/Contents/MacOS/Chromium',
    '/usr/bin/google-chrome',
    '/usr/bin/chromium',
    '/usr/bin/chromium-browser',
  ];
  return candidates.find((path) => path && existsSync(path));
}

// Chrome loads the page from a local server and posts its result back, so the run ends when the
// page says it has, not when a timer guesses.
function runInChrome(coreText, guard, headerLimit) {
  const chrome = findChrome();
  need(chrome, 'Chrome was not found. Set CHROME_BIN to a Chrome or Chromium binary, or pass --engine node (which leaves Chromium unchecked).');
  need(!coreText.includes('</script'), 'core.js must not contain a closing script tag.');
  const inline = (value) => JSON.stringify(value).replace(/</g, '\\u003c');
  const page = `<!doctype html><meta charset="utf-8">
<script>${coreText}</script>
<script>
function report(value) { fetch('/result', { method: 'POST', body: JSON.stringify(value) }); }
runGuardCheck(${inline(guard)}, ${headerLimit}).then(
  function (result) { result.engine = navigator.userAgent; report(result); },
  function (error) { report({ error: String(error) }); });
</script>`;
  const profile = mkdtempSync(join(tmpdir(), 'data-export-guard-'));

  return new Promise((done, fail) => {
    let child = null;
    let settled = false;
    const settle = (finish, value) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      server.close();
      if (child && child.exitCode === null) child.kill();
      finish(value);
    };
    const timer = setTimeout(() => settle(fail, new CannotRun('Chrome did not report a result within 10 minutes.')), 10 * 60 * 1000);

    const server = createServer((request, response) => {
      if (request.method === 'GET') {
        response.writeHead(request.url === '/' ? 200 : 404, { 'content-type': 'text/html; charset=utf-8' });
        response.end(request.url === '/' ? page : '');
        return;
      }
      let body = '';
      request.setEncoding('utf8');
      request.on('data', (chunk) => { body += chunk; });
      request.on('end', () => {
        response.end();
        const result = JSON.parse(body);
        if (result.error) return settle(fail, new CannotRun(`The page failed in Chrome: ${result.error}`));
        const version = /Chrome\/([\d.]+)/.exec(result.engine);
        result.engine = `chrome ${version ? version[1] : result.engine}`;
        settle(done, result);
      });
    });
    server.listen(0, '127.0.0.1', () => {
      child = spawn(chrome, [
        '--headless=new', '--disable-gpu', '--no-first-run', '--no-default-browser-check',
        `--user-data-dir=${profile}`, `http://127.0.0.1:${server.address().port}/`,
      ], { stdio: 'ignore' });
      child.on('error', (error) => settle(fail, new CannotRun(`Chrome could not start: ${error.message}`)));
      child.on('exit', () => {
        rmSync(profile, { recursive: true, force: true, maxRetries: 5 });
        settle(fail, new CannotRun('Chrome exited before it reported a result.'));
      });
    });
  });
}

// The guard alone, at the cap the app ships, on payloads one step under and at the cap.
// Each URL is built only when it is checked: together they would not fit in the heap.
function productionBoundary(makeGuard, guardSource, { cap, headerLimit }) {
  const guard = makeGuard(guardSource, cap, headerLimit);
  let digits = Math.ceil((cap * 4) / 3);
  while (Math.floor((digits * 3) / 4) >= cap || digits % 4 === 1) digits--;
  let refusedDigits = digits + 1;
  while (refusedDigits % 4 === 1) refusedDigits++;
  const euros = Math.floor((cap - 1) / 3);
  const cases = [
    ['base64, largest payload under the cap', () => `data:application/octet-stream;base64,${'A'.repeat(digits)}`, 'ok'],
    ['base64, smallest payload at the cap', () => `data:application/octet-stream;base64,${'A'.repeat(refusedDigits)}`, 'large'],
    ['plain ASCII, one byte under the cap', () => `data:text/plain,${'a'.repeat(cap - 1)}`, 'ok'],
    ['plain ASCII, at the cap', () => `data:text/plain,${'a'.repeat(cap)}`, 'large'],
    ['3-byte characters, under the cap', () => `data:text/plain,${'€'.repeat(euros)}`, 'ok'],
    ['3-byte characters, at or over the cap', () => `data:text/plain,${'€'.repeat(euros + 1)}`, 'large'],
    ['tabs, one byte under the cap', () => `data:text/plain,${'\t'.repeat(cap - 2)}a`, 'ok'],
    ['tabs, at the cap', () => `data:text/plain,${'\t'.repeat(cap - 1)}a`, 'large'],
    ['a tab beside the base64 marker, at the cap', () => `data:text/plain;\tbase64,${'A'.repeat(cap)}`, 'error'],
    ['a query before the comma, at the cap', () => `data:text/plain?x; base64,${'A'.repeat(cap)}`, 'error'],
  ];
  const failures = [];
  for (const [name, build, expected] of cases) {
    const got = guard(build());
    if (got !== expected) failures.push(`${name}: expected ${expected}, got ${got}`);
  }
  return { total: cases.length, failures };
}

function line(result) {
  const count = (n) => n.toLocaleString('en-US');
  return `[${result.engine}] ${count(result.urls)} URLs, ${count(result.delivered)} delivered a payload: ` +
    `${count(result.underCounted)} under-counted, ${count(result.overCounted)} refused early, ` +
    `ordinary exports ${result.ordinary - result.ordinaryFailures.length}/${result.ordinary}`;
}

async function main() {
  const usage = 'Usage: check.mjs [--engine node|chrome|both] [--negative-control]';
  let options;
  try {
    options = parseArgs({ options: {
      engine: { type: 'string', default: 'both' },
      'negative-control': { type: 'boolean', default: false },
    } }).values;
  } catch (error) {
    throw new CannotRun(`${error.message}\n${usage}`);
  }
  const engine = options.engine;
  need(['node', 'chrome', 'both'].includes(engine), usage);

  const { guard: source, calledBeforeFetch } = readGuard();
  let guard = source;
  if (options['negative-control']) {
    const entry = 'function checkDataUrl(href, start) {';
    need(source.indexOf(entry) === source.lastIndexOf(entry), 'Ambiguous checkDataUrl entry point for negative control.');
    guard = source.replace(entry, entry + "\nif (MAX_BYTES === 1 && href === 'data:text/plain,A') return;");
    console.log('NEGATIVE CONTROL: in-memory guard accepts a one-byte fixture at a one-byte cap.');
  }
  const constants = readConstants();
  const core = loadCore();
  const findings = [];

  if (!calledBeforeFetch) {
    findings.push('openSource() in ExportScript.kt does not call checkDataUrl(p.href, p.start) before origFetch: the guard never runs.');
  }

  const results = [];
  if (engine !== 'chrome') {
    const result = await core.runGuardCheck(guard, constants.headerLimit);
    result.engine = `node ${process.version}`;
    results.push(result);
  }
  if (engine !== 'node') results.push(await runInChrome(core.text, guard, constants.headerLimit));

  for (const result of results) {
    console.log(line(result));
    if (result.underCounted > 0) {
      findings.push(`${result.engine}: the guard accepts ${result.underCounted} data: URLs whose payload reaches the cap. First cases:\n` +
        result.examples.map((e) => `    ${e.url}\n      fetch delivered ${e.bytes} bytes; the guard with a ${e.bytes}-byte cap accepted it`).join('\n'));
    }
    for (const f of result.ordinaryFailures) {
      findings.push(`${result.engine}: an ordinary export is handled wrongly: ${f.url} (${f.bytes} bytes) was "${f.belowCap}" one byte under the cap and "${f.atCap}" at the cap; expected "ok" and "large".`);
    }
  }

  const boundary = productionBoundary(core.makeGuard, guard, constants);
  console.log(`[guard at the ${constants.cap.toLocaleString('en-US')}-byte cap] ${boundary.total - boundary.failures.length}/${boundary.total} boundary cases`);
  for (const failure of boundary.failures) findings.push(`At the production cap: ${failure}`);

  if (engine === 'node') console.log('Chromium was not checked (--engine node). Android WebView is Chromium.');
  if (findings.length > 0) {
    console.log(`\nFAIL\n${findings.map((f) => `- ${f}`).join('\n')}`);
    return 1;
  }
  console.log('PASS');
  return 0;
}

main().then((code) => { process.exitCode = code; }, (error) => {
  if (!(error instanceof CannotRun)) throw error;
  console.error(`CANNOT RUN: ${error.message}`);
  process.exitCode = 2;
});
