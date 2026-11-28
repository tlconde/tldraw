// Shared by check.mjs (Node) and the page it writes for Chrome. A classic script with no imports,
// so the same text runs in both engines.
//
// The property: when the engine's own fetch() delivers n bytes (n >= 1) for a data: URL, the guard
// run with a cap of n bytes refuses that URL. The guard source is passed in as text and run as is.

function makeGuard(guardSource, cap, headerLimit) {
  function Failure(reason) { this.reason = reason; }
  var check = new Function('MAX_BYTES', 'DATA_HEADER', 'DATA_ALL', 'Failure',
    '"use strict";\n' + guardSource + '\nreturn checkDataUrl;')(cap, headerLimit, headerLimit + cap * 3, Failure);
  // The lines of plan() in ExportScript.kt that decide a link is a data: export. check.mjs
  // refuses to run when those lines are no longer in the script.
  return function (raw) {
    var start = 0;
    while (start < raw.length && raw.charCodeAt(start) <= 0x20) start++;
    if (raw.slice(start, start + 5).toLowerCase() !== 'data:') return 'not-taken';
    try { check(raw, start); return 'ok'; } catch (e) {
      if (e instanceof Failure) return e.reason;
      throw e;
    }
  };
}

// Every sequence of 0..maxLength tokens.
function* sequences(tokens, maxLength) {
  yield '';
  if (maxLength === 0) return;
  for (var i = 0; i < tokens.length; i++) {
    for (var rest of sequences(tokens, maxLength - 1)) yield tokens[i] + rest;
  }
}

var HEADER_TOKENS = ['text/plain', ';', 'base64', ' ', '\t', '\n', '\f', '?', '#', '/', '"', '%20', '=', 'x'];
var HEADER_SCOPE_PAYLOADS = ['AAAA', 'AAAAAAAA==', 'a b?c'];
var PAYLOAD_TOKENS = ['A', '=', '%41', '%', '4', '\t', '\n', ' ', '#', '?', '€', '\uD83D', '\uDE00', '%3D', '%0A'];
var PAYLOAD_SCOPE_PREFIXES = ['data:text/plain,', 'data:text/plain;base64,', 'data:text/plain;base64,AA'];
var SEQUENCE_LENGTH = 4;

// The three bounded scopes. Each is complete inside its bound.
function* scope() {
  // 1. Every header of up to 4 header tokens, with three payloads that decode to different sizes
  //    as base64 and as plain text.
  for (var header of sequences(HEADER_TOKENS, SEQUENCE_LENGTH)) {
    for (var p = 0; p < HEADER_SCOPE_PAYLOADS.length; p++) yield 'data:' + header + ',' + HEADER_SCOPE_PAYLOADS[p];
  }
  // 2. Every payload of up to 4 payload tokens, as plain text and as base64.
  for (var payload of sequences(PAYLOAD_TOKENS, SEQUENCE_LENGTH)) {
    for (var q = 0; q < PAYLOAD_SCOPE_PREFIXES.length; q++) yield PAYLOAD_SCOPE_PREFIXES[q] + payload;
  }
  // 3. Every UTF-16 code unit, at four places in the header and one place in each kind of payload.
  for (var unit = 0; unit <= 0xFFFF; unit++) {
    var x = String.fromCharCode(unit);
    yield 'data:text/plain' + x + '; base64,AAAA';
    yield 'data:text/plain;' + x + 'base64,AAAA';
    yield 'data:text/plain;base64' + x + ',AAAA';
    yield 'data:' + x + 'text/plain;base64,AAAA';
    yield 'data:text/plain,a' + x + 'b';
    yield 'data:text/plain;base64,AA' + x + 'AA';
  }
}

// The shapes real exports use. They must be accepted one byte under the cap and refused as too
// large at the cap, so a guard that refuses everything does not pass.
var ORDINARY_EXPORTS = [
  'data:image/png;base64,iVBORw0KGgo=',
  'data:application/json;base64,eyJhIjoxfQ==',
  'data:application/octet-stream;base64,AAECAw',
  'data:image/svg+xml;charset=utf-8,%3Csvg%20xmlns%3D%22http%3A%2F%2Fwww.w3.org%2F2000%2Fsvg%22%2F%3E',
  'data:image/svg+xml,<svg xmlns="http://www.w3.org/2000/svg"/>',
  'data:text/plain;charset=utf-8,hello%20w%C3%B6rld',
  'DATA:IMAGE/PNG;BASE64,AAAA',
  'data:;base64,AAAA',
  'data:,x',
];

async function deliveredBytes(url) {
  try {
    var response = await fetch(url);
    if (!response.ok) return -1;
    return (await response.arrayBuffer()).byteLength;
  } catch (e) { return -1; }
}

function printable(text) {
  return JSON.stringify(text).replace(/[\u007f-￿]/g, function (c) {
    return '\\u' + ('000' + c.charCodeAt(0).toString(16)).slice(-4);
  });
}

async function runGuardCheck(guardSource, headerLimit) {
  var guards = new Map();
  function guard(cap, url) {
    var g = guards.get(cap);
    if (!g) { g = makeGuard(guardSource, cap, headerLimit); guards.set(cap, g); }
    return g(url);
  }

  var result = {
    urls: 0, delivered: 0, underCounted: 0, overCounted: 0, refusedHeader: 0,
    examples: [], ordinaryFailures: [],
  };

  async function settle(batch) {
    var sizes = await Promise.all(batch.map(deliveredBytes));
    for (var i = 0; i < batch.length; i++) {
      var n = sizes[i], url = batch[i];
      result.urls++;
      if (n < 1) continue;
      result.delivered++;
      var atCap = guard(n, url);
      if (atCap === 'ok') {
        result.underCounted++;
        if (result.examples.length < 25) result.examples.push({ url: printable(url), bytes: n });
        continue;
      }
      var underCap = guard(n + 1, url);
      if (underCap === 'error') result.refusedHeader++;
      else if (underCap !== 'ok') result.overCounted++;
    }
  }

  var batch = [];
  for (var url of scope()) {
    batch.push(url);
    if (batch.length === 1000) { await settle(batch); batch = []; }
  }
  await settle(batch);

  for (var k = 0; k < ORDINARY_EXPORTS.length; k++) {
    var export_ = ORDINARY_EXPORTS[k];
    var bytes = await deliveredBytes(export_);
    var below = bytes > 0 ? guard(bytes + 1, export_) : 'no bytes';
    var at = bytes > 0 ? guard(bytes, export_) : 'no bytes';
    if (below !== 'ok' || at !== 'large') {
      result.ordinaryFailures.push({ url: printable(export_), bytes: bytes, belowCap: below, atCap: at });
    }
  }
  result.ordinary = ORDINARY_EXPORTS.length;
  return result;
}
