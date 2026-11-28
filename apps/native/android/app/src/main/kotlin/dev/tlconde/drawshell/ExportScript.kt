package dev.tlconde.drawshell

/**
 * The page side of [ExportBridge] (SPEC.md section 7.2). It is a document-start script limited
 * to the origin `https://www.tldraw.com`, and it returns at once in any frame but the top one.
 *
 * Everything lives in one closure; nothing is added to `window`. The only thing the page can see
 * is the `drawshellExport` object that `addWebMessageListener` injects, which the script captures
 * at document start, together with the original `fetch`, `URL.createObjectURL`, and
 * `HTMLAnchorElement.prototype.click`.
 *
 * The script owns every export, from the click to the last byte. When a download link
 * (`<a download>`) is activated in the top document, by the user or by a programmatic `click()`,
 * and its URL is one of these, the browser's own download is stopped (the default action is
 * prevented, and `click()` does not call through) and the script transfers the bytes itself:
 * - `blob:` of this page's origin: the Blob the page created, remembered while its URL is alive
 *   (or, for a URL made elsewhere, read back with `fetch`).
 * - `data:`: exact decoded payload bytes are counted (handling UTF-8 multi-byte characters,
 *   percent escapes, and base64 padding) before `fetch` is called; payloads over
 *   [FileRules.MAX_EXPORT_BYTES] fail before `fetch` sees them.
 * - `https:` on tldraw.com or a subdomain: fetched with credentials. `Content-Length` over the cap
 *   is refused before reading, the body is read as a stream and reading stops once the count
 *   passes the cap, and the final URL after redirects must still be on the site.
 * Any other URL is left alone, so the browser's normal handling and the navigation policy apply.
 *
 * Bytes go to native in base64 chunks in the [ExportWire] format; each message waits for native's
 * `ack`. An `abort` from native for the transfer's id is handled at any time: it cancels the fetch
 * or stream through an `AbortController` and releases the transfer. The script also gives up on
 * its own when native stays silent for [REPLY_TIMEOUT_MILLIS] or the source makes no progress for
 * [IDLE_TIMEOUT_MILLIS]. One transfer at a time; a second activation meanwhile only says `busy`.
 *
 * It reads nothing else, and sends nothing unless the user activated a download link.
 */
internal object ExportScript {

    /** How long the page waits for one reply from native before it gives up. */
    private const val REPLY_TIMEOUT_MILLIS = 30_000

    /** How long a transfer may go without progress (bytes read or a reply) before it gives up. */
    private const val IDLE_TIMEOUT_MILLIS = 60_000

    /** Longest `https:` download URL taken over. */
    private const val MAX_URL_CHARS = 8192

    fun source(bridgeName: String): String = """
        (function () {
          'use strict';
          if (window.top !== window) return;
          var BRIDGE = '$bridgeName', SEP = '${ExportWire.SEPARATOR}';
          var CHUNK = ${ExportWire.CHUNK_BYTES}, MAX_BYTES = ${FileRules.MAX_EXPORT_BYTES};
          var MAX_NAME = ${ExportWire.MAX_NAME_CHARS}, MAX_MIME = ${ExportWire.MAX_MIME_CHARS};
          var MAX_URL = $MAX_URL_CHARS, MAX_REPLY = ${ExportWire.MAX_REPLY_CHARS};
          var DATA_HEADER = ${FileRules.MAX_DATA_URL_HEADER_CHARS}, DATA_ALL = ${FileRules.MAX_DATA_URL_CHARS};
          var REPLY_MS = $REPLY_TIMEOUT_MILLIS, IDLE_MS = $IDLE_TIMEOUT_MILLIS;
          var origFetch = window.fetch, Abort = window.AbortController, cryptoObj = window.crypto;
          var origCreate = URL.createObjectURL, origRevoke = URL.revokeObjectURL;
          var origClick = HTMLAnchorElement.prototype.click;
          var origin = location.origin;
          var live = new Map();
          var transfer = null;
          var port = null;
          var inClick = false;

          function getPort() {
            if (port) return port;
            var p = window[BRIDGE];
            if (!p || typeof p.postMessage !== 'function') return null;
            port = p;
            if (typeof p.addEventListener === 'function') p.addEventListener('message', onReply);
            else p.onmessage = onReply;
            return port;
          }

          function post(text) {
            var p = getPort();
            if (p) p.postMessage(text);
          }

          URL.createObjectURL = function (obj) {
            var url = origCreate.apply(URL, arguments);
            try { if (obj instanceof Blob) live.set(url, obj); } catch (e) {}
            return url;
          };
          URL.revokeObjectURL = function (url) {
            try { live.delete(String(url)); } catch (e) {}
            return origRevoke.apply(URL, arguments);
          };

          function siteHttps(href) {
            try {
              var u = new URL(href), h = u.hostname;
              if (u.protocol !== 'https:' || (u.port !== '' && u.port !== '443')) return false;
              // Same host rules as the navigation policy: the MCP check ignores every trailing
              // dot, the allow check ignores one.
              var bare = h;
              while (bare.slice(-1) === '.') bare = bare.slice(0, -1);
              if (bare === 'mcp.tldraw.com' || bare.slice(-15) === '.mcp.tldraw.com') return false;
              if (h.slice(-1) === '.') h = h.slice(0, -1);
              return h === 'tldraw.com' || h.slice(-11) === '.tldraw.com';
            } catch (e) { return false; }
          }

          // What to do with an activated link: a plan to take it over, or null to leave it alone.
          function plan(a) {
            if (!a || typeof a.hasAttribute !== 'function' || !a.hasAttribute('download')) return null;
            if (!getPort()) return null;
            var name = String(a.getAttribute('download') || '');
            // A data: link is taken from the attribute, never from a.href: the property makes the
            // browser serialise the whole URL again, before any size check can run.
            var raw = String(a.getAttribute('href') || '');
            var start = 0;
            while (start < raw.length && raw.charCodeAt(start) <= 0x20) start++;
            if (raw.slice(start, start + 5).toLowerCase() === 'data:') {
              return { kind: 'data', href: raw, start: start, name: name };
            }
            var href = String(a.href || '');
            var head = href.slice(0, 6).toLowerCase();
            if (head.slice(0, 5) === 'blob:') {
              if (href.indexOf('blob:' + origin + '/') !== 0) return null;
              return { kind: 'blob', href: href, name: name, blob: live.get(href) || null };
            }
            if (head === 'https:' && href.length <= MAX_URL && siteHttps(href)) {
              if (!name) {
                try { name = decodeURIComponent(new URL(href).pathname.split('/').pop() || ''); } catch (e) { name = ''; }
              }
              return { kind: 'https', href: href, name: name };
            }
            return null;
          }

          HTMLAnchorElement.prototype.click = function () {
            var p = null;
            try { p = plan(this); } catch (e) { p = null; }
            if (p) { begin(p); return; }
            inClick = true;
            try { return origClick.apply(this, arguments); } finally { inClick = false; }
          };
          document.addEventListener('click', function (e) {
            if (inClick || e.defaultPrevented) return;
            var p = null;
            try {
              var t = e.target;
              p = plan(t && t.closest ? t.closest('a[download]') : null);
            } catch (x) { p = null; }
            if (p) { e.preventDefault(); begin(p); }
          }, true);

          function newId() {
            var bytes = new Uint8Array(16), out = '';
            cryptoObj.getRandomValues(bytes);
            for (var i = 0; i < bytes.length; i++) out += (bytes[i] < 16 ? '0' : '') + bytes[i].toString(16);
            return out;
          }

          function enc(text, max) {
            var s = String(text || '').slice(0, max);
            if (/[\ud800-\udbff]$/.test(s)) s = s.slice(0, -1);
            try { return encodeURIComponent(s); } catch (e) { return ''; }
          }

          function base64(bytes, length) {
            var parts = [], step = 0x8000;
            for (var i = 0; i < length; i += step) {
              parts.push(String.fromCharCode.apply(null, bytes.subarray(i, Math.min(i + step, length))));
            }
            return btoa(parts.join(''));
          }

          function Failure(reason) { this.reason = reason; }

          function touch(tr) {
            clearTimeout(tr.idle);
            tr.idle = setTimeout(function () { finish(tr, 'error'); }, IDLE_MS);
          }

          // Ends the transfer once. A reason means the script gave up and tells native; null means
          // native ended it (abort) or it completed.
          function finish(tr, reason) {
            if (tr.over) return;
            tr.over = true;
            clearTimeout(tr.idle);
            if (transfer === tr) transfer = null;
            try { tr.ctrl.abort(); } catch (e) {}
            if (tr.reader) { try { tr.reader.cancel().catch(function () {}); } catch (e) {} }
            var w = tr.waiting;
            tr.waiting = null;
            if (w) w('abort');
            if (reason) post('fail' + SEP + tr.id + SEP + reason);
          }

          function send(tr, text) {
            return new Promise(function (resolve) {
              if (tr.over) { resolve('abort'); return; }
              var timer = setTimeout(function () {
                if (tr.waiting === w) { tr.waiting = null; resolve('timeout'); }
              }, REPLY_MS);
              function w(r) { clearTimeout(timer); resolve(r); }
              tr.waiting = w;
              post(text);
            });
          }

          // Native's replies: exactly two fields, for the current transfer only.
          function onReply(e) {
            var d = e && e.data;
            if (typeof d !== 'string' || d.length > MAX_REPLY) return;
            var f = d.split(SEP);
            var tr = transfer;
            if (f.length !== 2 || !tr || f[1] !== tr.id) return;
            if (f[0] === 'abort') { finish(tr, null); return; }
            if ((f[0] === 'ack' || f[0] === 'done') && tr.waiting) {
              touch(tr);
              var w = tr.waiting;
              tr.waiting = null;
              w(f[0]);
            }
          }

          function begin(p) {
            if (transfer) { post('busy'); return; }
            var tr = { id: newId(), ctrl: new Abort(), waiting: null, reader: null, idle: 0, over: false };
            transfer = tr;
            touch(tr);
            run(tr, p).catch(function (e) {
              finish(tr, e instanceof Failure ? e.reason : (p.kind === 'https' ? 'net' : 'error'));
            });
          }

          // Stops the transfer unless native answered [want]; a reply timeout is the script's failure.
          function expect(tr, r, want) {
            if (r === want) return true;
            finish(tr, r === 'timeout' ? 'error' : null);
            return false;
          }

          function hexVal(c) {
            if (c >= 0x30 && c <= 0x39) return c - 0x30;
            if (c >= 0x41 && c <= 0x46) return c - 0x37;
            if (c >= 0x61 && c <= 0x66) return c - 0x57;
            return -1;
          }

          // Counts the decoded bytes of a data: URL (matching FileRules.dataUrlDecodedSize) before
          // submitting it to fetch, so multi-byte UTF-8 and unpadded base64 cannot slip past.
          // Tab, LF and CR are stripped by the URL standard but kept by Chromium in a data: URL (as
          // %09, %0A, %0D), so the count is never below either reading: refused before the comma,
          // one byte each (and no escape across them) in a plain payload, whitespace in base64.
          function checkDataUrl(href, start) {
            var end = href.length;
            while (end > start + 5 && href.charCodeAt(end - 1) <= 0x20) end--;
            if (end - start > DATA_ALL) throw new Failure('large');
            var headerLimit = Math.min(end, start + DATA_HEADER + 1);
            var comma = -1;
            for (var k = start + 5; k < headerLimit; k++) {
              var ch = href.charCodeAt(k);
              // A query changes how URL parsing encodes spaces around the base64 marker.
              if (ch === 0x23 || ch === 0x3F || ch === 0x09 || ch === 0x0A || ch === 0x0D) throw new Failure('error');
              if (ch === 0x2C) { comma = k; break; }
            }
            if (comma < 0) throw new Failure('error');
            var header = href.slice(start + 5, comma);
            // URL parsing percent-encodes \f (0x0C) to %0C, so Fetch treats ;\fbase64 as non-base64.
            // Only literal space (0x20) may surround base64.
            if (header.startsWith('/')) throw new Failure('error'); // Hierarchical URL path normalization.
            var isBase64 = /; *base64 *${'$'}/i.test(header);

            // The value of a percent escape whose two hex digits directly follow the % at pos, or -1.
            function escapeAt(pos) {
              if (pos + 2 >= end) return -1;
              var hi = hexVal(href.charCodeAt(pos + 1)), lo = hexVal(href.charCodeAt(pos + 2));
              return hi >= 0 && lo >= 0 ? (hi << 4) | lo : -1;
            }

            if (isBase64) {
              var digits = 0, pad = 0, i = comma + 1;
              while (i < end) {
                var c = href.charCodeAt(i), b;
                if (c === 0x23) break;
                if (c === 0x25) {
                  b = escapeAt(i);
                  if (b < 0) throw new Failure('error');
                  i += 3;
                } else if (c < 0x80) {
                  b = c; i++;
                } else {
                  throw new Failure('error');
                }
                if (b === 0x09 || b === 0x0A || b === 0x0C || b === 0x0D || b === 0x20) continue;
                if (b === 0x3D) {
                  pad++;
                  if (pad > 2) throw new Failure('error');
                } else if ((b >= 0x41 && b <= 0x5A) || (b >= 0x61 && b <= 0x7A) ||
                    (b >= 0x30 && b <= 0x39) || b === 0x2B || b === 0x2F) {
                  if (pad > 0) throw new Failure('error');
                  digits++;
                  if (Math.floor((digits * 3) / 4) >= MAX_BYTES) throw new Failure('large');
                } else {
                  throw new Failure('error');
                }
              }
              if (digits % 4 === 1) throw new Failure('error');
              if (pad > 0 && (digits + pad) % 4 !== 0) throw new Failure('error');
              if (Math.floor((digits * 3) / 4) >= MAX_BYTES) throw new Failure('large');
              return;
            }

            var bytes = 0, j = comma + 1;
            while (j < end) {
              var u = href.charCodeAt(j);
              if (u === 0x23) break;
              if (u === 0x25 && escapeAt(j) >= 0) {
                bytes += 1; j += 3;
              } else if (u < 0x80) {
                bytes += 1; j++;
              } else if (u < 0x800) {
                bytes += 2; j++;
              } else if (u >= 0xD800 && u <= 0xDBFF && j + 1 < end &&
                  (href.charCodeAt(j + 1) & 0xFC00) === 0xDC00) {
                bytes += 4; j += 2;
              } else {
                bytes += 3; j++;
              }
              if (bytes >= MAX_BYTES) throw new Failure('large');
            }
            if (bytes >= MAX_BYTES) throw new Failure('large');
          }

          async function openSource(tr, p) {
            if (p.kind === 'blob' && p.blob) {
              if (p.blob.size > MAX_BYTES) throw new Failure('large');
              return { stream: p.blob.stream(), mime: p.blob.type };
            }
            var init = { signal: tr.ctrl.signal };
            if (p.kind === 'data') {
              checkDataUrl(p.href, p.start);
            } else if (p.kind === 'https') {
              init.credentials = 'include';
              // A redirect is refused before it is followed, so the request (and any cookies the
              // browser would attach) never reaches a host that was not checked.
              init.redirect = 'error';
            }
            var r = await origFetch.call(window, p.href, init);
            if (!r.ok || (p.kind === 'https' && !siteHttps(r.url))) throw new Failure(p.kind === 'https' ? 'net' : 'error');
            var length = r.headers.get('content-length');
            if (length !== null && Number(length) > MAX_BYTES) throw new Failure('large');
            return { stream: r.body, mime: r.headers.get('content-type') || '' };
          }

          async function run(tr, p) {
            if (!expect(tr, await send(tr, 'open' + SEP + tr.id), 'ack')) return;
            var src = await openSource(tr, p);
            if (tr.over) return;
            touch(tr);
            var buf = new Uint8Array(CHUNK), used = 0, total = 0;
            var reader = src.stream ? src.stream.getReader() : null;
            tr.reader = reader;
            while (reader) {
              var step = await reader.read();
              if (tr.over) return;
              if (step.done) break;
              var v = step.value;
              touch(tr);
              total += v.byteLength;
              if (total > MAX_BYTES) throw new Failure('large');
              for (var off = 0; off < v.byteLength;) {
                var n = Math.min(CHUNK - used, v.byteLength - off);
                buf.set(v.subarray(off, off + n), used);
                used += n;
                off += n;
                if (used === CHUNK) {
                  if (!expect(tr, await send(tr, 'chunk' + SEP + tr.id + SEP + base64(buf, used)), 'ack')) return;
                  used = 0;
                }
              }
            }
            if (used > 0 && !expect(tr, await send(tr, 'chunk' + SEP + tr.id + SEP + base64(buf, used)), 'ack')) return;
            var end = ['end', tr.id, total, enc(p.name, MAX_NAME), enc(src.mime, MAX_MIME)].join(SEP);
            if (expect(tr, await send(tr, end), 'done')) finish(tr, null);
          }

          getPort();
        })();
    """.trimIndent()
}
