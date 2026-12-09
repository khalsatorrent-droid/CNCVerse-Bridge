#!/usr/bin/env node
/**
 * Fantastic decrypt server — runs alongside CNCVerse Bridge.
 * Loads hook.wasm (FairPlay) and media.wasm (Widevine/defrag) to decrypt
 * Apple Music streams fetched via a Fantastic server instance.
 *
 * Usage: node decrypt-server.mjs --port 17395 --server https://music.1412520.xyz --cache /tmp/fantastic-cache
 *
 * Endpoints:
 *   GET /health                → { ok: true }
 *   GET /decrypt/:adamId       → streams decrypted M4A (query: ?quality=best|aac)
 *   GET /info/:adamId          → returns variant info without downloading
 */

import { createServer } from 'node:http';
import { readFile, writeFile, mkdir, stat, unlink, readdir } from 'node:fs/promises';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { createReadStream } from 'node:fs';
import { randomUUID } from 'node:crypto';

const execFileAsync = promisify(execFile);
const __dirname = dirname(fileURLToPath(import.meta.url));

// ── CLI args ──────────────────────────────────────────────────────────────
const args = process.argv.slice(2);
function arg(name, fallback) {
  const i = args.indexOf('--' + name);
  return i >= 0 && i + 1 < args.length ? args[i + 1] : fallback;
}
const PORT = parseInt(arg('port', '17395'), 10);
const SERVER = arg('server', 'https://music.1412520.xyz').replace(/\/+$/, '');
const CACHE_DIR = arg('cache', join(__dirname, '.fantastic-cache'));
const MAX_CACHE = parseInt(arg('max-cache', '50'), 10); // max cached songs
function flag(name) {
  return args.includes('--' + name);
}
// Path to an ffmpeg binary we can exec. On Android there is none: ffmpeg-kit runs
// FFmpeg in-process via a Java API and ships no executable, so the host passes
// --no-remux and we skip the remux step rather than failing with ENOENT per track.
const NO_REMUX = flag('no-remux');
const FFMPEG_BIN = arg('ffmpeg', 'ffmpeg');

// ── WASM loading ──────────────────────────────────────────────────────────
let hookWasm = null;   // hook.wasm exports (FairPlay decrypt)
let mediaWasm = null;  // media.wasm exports (Widevine/defrag)

async function loadHookWasm() {
  if (hookWasm) return hookWasm;
  const bytes = await readFile(join(__dirname, 'hook.wasm'));
  const { instance } = await WebAssembly.instantiate(bytes, {});
  hookWasm = instance.exports;
  return hookWasm;
}

async function loadMediaWasm() {
  if (mediaWasm) return mediaWasm;
  const bytes = await readFile(join(__dirname, 'media.wasm'));
  const imports = { env: {
    random_fill: (ptr, len) => {
      const arr = new Uint8Array(mediaWasm.memory.buffer, ptr, len);
      globalThis.crypto.getRandomValues(arr);
    },
    // File I/O stubs — we use ffmpeg for defrag instead
    file_size: () => 0,
    file_read: () => 0,
    file_write: () => 0,
  }};
  const { instance } = await WebAssembly.instantiate(bytes, imports);
  mediaWasm = instance.exports;
  return mediaWasm;
}

// ── WASM helpers (hook.wasm) ──────────────────────────────────────────────

function wasmLastError(w) {
  return new TextDecoder().decode(
    new Uint8Array(w.memory.buffer, w.hook_error_ptr(), w.hook_error_len())
  );
}

/** Copy bytes into WASM memory, call fn(ptr, len), copy back. Buffer is modified in-place. */
function inWasm(w, bytes, fn) {
  const ptr = w.hook_alloc(bytes.length);
  try {
    new Uint8Array(w.memory.buffer, ptr, bytes.length).set(bytes);
    fn(ptr, bytes.length);
    bytes.set(new Uint8Array(w.memory.buffer, ptr, bytes.length));
  } finally {
    w.hook_free(ptr, bytes.length);
  }
}

/** Load a key template JSON string → WASM handle */
function loadTemplate(w, jsonStr) {
  const encoded = new TextEncoder().encode(jsonStr);
  let handle = 0;
  inWasm(w, encoded, (ptr, len) => { handle = w.hook_template_load(ptr, len); });
  if (!handle) throw new Error('Failed to load template: ' + wasmLastError(w));
  return handle;
}

/** Patch the init segment in-place */
function patchInit(w, buf) {
  const bytes = new Uint8Array(buf);
  inWasm(w, bytes, (ptr, len) => w.hook_patch_init(ptr, len));
  return bytes.buffer;
}

/** Decrypt a fragment in-place using a template handle */
function decryptFragment(w, handle, buf, initBuf) {
  const bytes = new Uint8Array(buf);
  inWasm(w, bytes, (ptr, len) => {
    if (!w.hook_decrypt_fragment(handle, ptr, len))
      throw new Error('Decrypt failed: ' + wasmLastError(w));
    // ALAC repair if we have init data
    if (initBuf) {
      inWasm(w, new Uint8Array(initBuf), (initPtr, initLen) => {
        w.hook_repair_alac(ptr, len, initPtr, initLen);
        // repair failure is non-fatal
      });
    }
  });
  return bytes.buffer;
}

/** Decrypt a CENC fragment in-place using content key + raw init */
function decryptCenc(w, rawInit, contentKey, buf) {
  const bytes = new Uint8Array(buf);
  inWasm(w, new Uint8Array(rawInit), (initPtr, initLen) =>
    inWasm(w, new Uint8Array(contentKey), (keyPtr) =>
      inWasm(w, bytes, (ptr, len) => {
        if (!w.hook_decrypt_cenc(initPtr, initLen, keyPtr, ptr, len))
          throw new Error('CENC decrypt failed: ' + wasmLastError(w));
      })
    )
  );
  return bytes.buffer;
}

// ── WASM helpers (media.wasm) ─────────────────────────────────────────────

function mediaInvoke(w, fn, ...args) {
  const encoder = new TextEncoder();
  const decoder = new TextDecoder();
  const held = [];
  const flat = args.flatMap(a => {
    if (typeof a === 'string') a = encoder.encode(a);
    if (!(a instanceof Uint8Array)) return [a];
    const ptr = w.media_alloc(a.length);
    new Uint8Array(w.memory.buffer).set(a, ptr);
    held.push([ptr, a.length]);
    return [ptr, a.length];
  });
  try {
    if (!w[fn](...flat)) {
      const ePtr = w.media_error_ptr();
      throw new Error(decoder.decode(
        new Uint8Array(w.memory.buffer).subarray(ePtr, ePtr + w.media_error_len())
      ));
    }
    const rPtr = w.media_result_ptr();
    return new Uint8Array(w.memory.buffer).slice(rPtr, rPtr + w.media_result_len());
  } finally {
    for (const [ptr, len] of held) w.media_free(ptr, len);
  }
}

/** Generate Widevine challenge for a CENC key URI */
async function widevineChallenge(uri) {
  const w = await loadMediaWasm();
  const result = mediaInvoke(w, 'media_challenge', 1, uri, Math.floor(Date.now() / 1000));
  return JSON.parse(new TextDecoder().decode(result));
}

/** Extract content key from Widevine license */
async function widevineLicense(session, license) {
  const w = await loadMediaWasm();
  return mediaInvoke(w, 'media_license', session, new Uint8Array(license));
}

async function widevineCloseSession(session) {
  const w = await loadMediaWasm();
  try { mediaInvoke(w, 'media_close_session', session); } catch {}
}

// ── HTTP helpers ──────────────────────────────────────────────────────────

const UA = 'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 Chrome/131.0 Safari/537.36';

async function fetchJson(url) {
  const res = await fetch(url, {
    headers: { 'User-Agent': UA, Origin: SERVER, Referer: SERVER + '/' },
  });
  if (!res.ok) throw new Error(`HTTP ${res.status} from ${url}`);
  return res.json();
}

async function fetchText(url) {
  const res = await fetch(url, { headers: { 'User-Agent': UA } });
  if (!res.ok) throw new Error(`HTTP ${res.status} from ${url}`);
  return { text: await res.text(), finalUrl: res.url || url };
}

async function fetchBytes(url, start, end) {
  const res = await fetch(url, {
    headers: { 'User-Agent': UA, Range: `bytes=${start}-${end}` },
  });
  if (!res.ok && res.status !== 206) throw new Error(`HTTP ${res.status} fetching segment`);
  let buf = await res.arrayBuffer();
  const expected = end - start + 1;
  if (res.status === 200 && buf.byteLength > expected) buf = buf.slice(start, end + 1);
  if (buf.byteLength !== expected)
    throw new Error(`Segment size mismatch: got ${buf.byteLength}, want ${expected}`);
  return buf;
}

// ── HLS m3u8 parsing ─────────────────────────────────────────────────────

function parseAttributes(line) {
  const result = {};
  for (const m of line.matchAll(/([A-Z0-9-]+)=("[^"]*"|[^,\r\n]+)/g))
    result[m[1]] = m[2].replace(/^"(.*)"$/, '$1');
  return result;
}

function parseMasterPlaylist(text, masterUrl) {
  const groups = new Map();
  const variants = [];
  let stream = null;
  for (const raw of text.split(/\r?\n/)) {
    const line = raw.trim();
    if (line.startsWith('#EXT-X-MEDIA:')) {
      const a = parseAttributes(line.slice(13));
      if (a.TYPE === 'AUDIO' && a['GROUP-ID']) groups.set(a['GROUP-ID'], a);
    } else if (line.startsWith('#EXT-X-STREAM-INF:')) {
      stream = parseAttributes(line.slice(18));
    } else if (line && !line.startsWith('#') && line.endsWith('.m3u8')) {
      const a = stream || {};
      stream = null;
      const groupId = a.AUDIO || '';
      const group = groups.get(groupId);
      const int = s => (s != null && /^\d+$/.test(s) ? Number(s) : null);
      variants.push({
        uri: line,
        url: new URL(line, masterUrl).href,
        groupId,
        audio: (group && group.NAME) || '',
        codecs: a.CODECS || null,
        bandwidth: int(a['AVERAGE-BANDWIDTH']) ?? int(a.BANDWIDTH),
        channels: (group && group.CHANNELS) || null,
        sampleRate: group ? int(group['SAMPLE-RATE']) : null,
        bitDepth: group ? int(group['BIT-DEPTH']) : null,
      });
    }
  }
  return variants;
}

const PREFETCH_KEY_URI = 'skd://itunes.apple.com/P000000000/s1/e1';
const WIDEVINE_KEYFORMAT = 'urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed';

function parseMediaPlaylist(text, playlistUrl, adamIdHint) {
  const fileName = new URL(playlistUrl).pathname.split('/').pop();
  const adamId = adamIdHint || (/_A(\d+)[._]/.exec(fileName) || [])[1] || '';
  let init = null, keyUri = null, currentKey = null;
  let duration = 0, pendingDuration = null, next = 0;
  const segments = [];

  const byterange = (value, fallbackOffset) => {
    const [len, off] = value.replace(/"/g, '').trim().split('@');
    const start = off === undefined ? fallbackOffset : Number(off);
    return { start, end: start + Number(len) - 1 };
  };

  for (const raw of text.split(/\r?\n/)) {
    const line = raw.trim();
    if (line.startsWith('#EXT-X-KEY:')) {
      const method = (/METHOD=([^,]+)/.exec(line) || [])[1];
      const uri = (/URI="([^"]+)"/.exec(line) || [])[1];
      const format = (/KEYFORMAT="([^"]*)"/.exec(line) || [])[1];
      if (uri && uri.startsWith('data:') && format && format.toLowerCase() !== WIDEVINE_KEYFORMAT) continue;
      currentKey = method === 'NONE' || !uri ? null : uri;
      if (currentKey && currentKey !== PREFETCH_KEY_URI && !keyUri) keyUri = currentKey;
    } else if (line.startsWith('#EXT-X-MAP:')) {
      const uri = /URI="([^"]+)"/.exec(line);
      const range = /BYTERANGE="([^"]+)"/.exec(line);
      if (!uri || !range) throw new Error('Invalid EXT-X-MAP');
      init = { url: new URL(uri[1], playlistUrl).href, ...byterange(range[1], 0), init: true };
      next = init.end + 1;
    } else if (line.startsWith('#EXTINF:')) {
      pendingDuration = parseFloat(line.slice(8));
    } else if (line.startsWith('#EXT-X-BYTERANGE:')) {
      const r = byterange(line.slice(17), next);
      next = r.end + 1;
      const dur = pendingDuration || 0;
      const key = currentKey === PREFETCH_KEY_URI ? 'prefetch' : currentKey ? 'track' : null;
      segments.push({ ...r, time: duration, duration: dur, key });
      duration += dur;
      pendingDuration = null;
    }
  }
  if (!init || segments.length === 0) throw new Error('Empty or invalid media playlist');
  const cenc = !!keyUri && keyUri.startsWith('data:');
  return { url: init.url, adamId, keyUri, cenc, init, segments, duration,
           size: segments[segments.length - 1].end + 1 };
}

// ── Variant selection ─────────────────────────────────────────────────────

function pickVariant(variants, quality) {
  if (!variants.length) throw new Error('No variants');
  if (quality === 'aac') {
    return variants.find(v => v.codecs && v.codecs.startsWith('mp4a')) || variants[variants.length - 1];
  }
  // "best" — prefer ALAC highest sample rate/bit depth, then highest bandwidth
  return [...variants].sort((a, b) => {
    const aAlac = a.codecs === 'alac' ? 1 : 0;
    const bAlac = b.codecs === 'alac' ? 1 : 0;
    if (aAlac !== bAlac) return bAlac - aAlac;
    if ((a.sampleRate || 0) !== (b.sampleRate || 0)) return (b.sampleRate || 0) - (a.sampleRate || 0);
    if ((a.bitDepth || 0) !== (b.bitDepth || 0)) return (b.bitDepth || 0) - (a.bitDepth || 0);
    return (b.bandwidth || 0) - (a.bandwidth || 0);
  })[0];
}

// ── Full decrypt pipeline ─────────────────────────────────────────────────

async function decryptSong(adamId, quality = 'best', onProgress) {
  const w = await loadHookWasm();
  const templateHandles = new Map();

  try {
    // 1. Get master m3u8 URL from wrapper-lite via Fantastic server
    onProgress?.('Getting stream URL...');
    const parseResp = await fetchJson(`${SERVER}/parse/song/${adamId}`);
    let masterUrl = parseResp?.data?.masterUrl;
    let isCenc = false;
    let playlist;

    if (masterUrl && /\.m3u8$/i.test(new URL(masterUrl).pathname)) {
      // 2. Fetch and parse master m3u8
      onProgress?.('Fetching master playlist...');
      const { text: masterText, finalUrl } = await fetchText(masterUrl);
      masterUrl = finalUrl;
      const variants = parseMasterPlaylist(masterText, masterUrl);
      if (!variants.length) throw new Error('No variants in master');
      const variant = pickVariant(variants, quality);
      onProgress?.(`Selected: ${variant.codecs || 'unknown'} ${variant.sampleRate || '?'}Hz ${variant.bitDepth || '?'}bit ${Math.round((variant.bandwidth || 0) / 1000)}kbps`);

      // 3. Fetch and parse media m3u8
      const { text: mediaText, finalUrl: mediaFinalUrl } = await fetchText(variant.url);
      playlist = parseMediaPlaylist(mediaText, mediaFinalUrl, adamId);
    } else {
      // No master — Widevine AAC-LC fallback
      onProgress?.('No master m3u8, trying Widevine AAC-LC...');
      const wpResp = await fetchJson(`${SERVER}/mv/webplayback/${adamId}`);
      const wpUrl = wpResp?.data?.m3u8;
      if (!wpUrl) throw new Error('No stream available for this track');
      const target = new URL(wpUrl);
      target.hash = `adamId=${adamId}`;
      const { text: mediaText, finalUrl: mediaFinalUrl } = await fetchText(target.href);
      playlist = parseMediaPlaylist(mediaText, mediaFinalUrl, adamId);
      isCenc = playlist.cenc;
    }

    // 4. Get decryption keys
    let contentKey = null;
    let rawInitBuf = null;

    if (playlist.cenc && playlist.keyUri) {
      // Widevine path: generate challenge → get license → extract key
      onProgress?.('Acquiring Widevine content key...');
      let challenge;
      try {
        challenge = await widevineChallenge(playlist.keyUri);
        const licenseResp = await fetchJson(`${SERVER}/mv/license`).catch(() => null);
        // POST to /mv/license with the challenge
        const licRes = await fetch(`${SERVER}/mv/license`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', 'User-Agent': UA },
          body: JSON.stringify({
            adamId: playlist.adamId,
            uri: challenge.uri,
            challenge: challenge.challenge,
          }),
        });
        const licData = await licRes.json();
        if (!licData?.data?.license) throw new Error('No license in response');
        contentKey = await widevineLicense(challenge.session,
          Uint8Array.from(atob(licData.data.license), c => c.charCodeAt(0)));
      } finally {
        if (challenge) await widevineCloseSession(challenge.session);
      }
    } else if (playlist.keyUri) {
      // FairPlay path: get template
      onProgress?.('Fetching decryption template...');
      const keyUrl = `${SERVER}/key?adamId=${playlist.adamId}&uri=${encodeURIComponent(playlist.keyUri)}`;
      const keyRes = await fetch(keyUrl, {
        headers: { 'User-Agent': UA, Origin: SERVER, Referer: SERVER + '/' },
      });
      const templateJson = await keyRes.text();
      // Parse as JSON to validate, then load into WASM
      JSON.parse(templateJson); // throws if invalid
      const handle = loadTemplate(w, templateJson);
      templateHandles.set(playlist.keyUri, handle);
    }

    // 5. Download and decrypt init segment
    onProgress?.('Downloading init segment...');
    const initBuf = await fetchBytes(playlist.init.url, playlist.init.start, playlist.init.end);
    if (playlist.cenc) rawInitBuf = new Uint8Array(initBuf).slice().buffer; // keep raw copy for CENC
    const decryptedInit = patchInit(w, initBuf);

    // 6. Download and decrypt all data segments
    const totalSegs = playlist.segments.length;
    const decryptedSegments = [];

    // Download in batches of 4 for speed
    const BATCH = 4;
    for (let i = 0; i < totalSegs; i += BATCH) {
      const batch = playlist.segments.slice(i, Math.min(i + BATCH, totalSegs));
      onProgress?.(`Decrypting segments ${i + 1}-${Math.min(i + BATCH, totalSegs)}/${totalSegs}...`);

      const results = await Promise.all(batch.map(async (seg) => {
        const buf = await fetchBytes(playlist.url || playlist.init.url, seg.start, seg.end);

        if (playlist.cenc && seg.key === 'track' && contentKey) {
          return decryptCenc(w, rawInitBuf, contentKey, buf);
        } else if (seg.key === 'prefetch') {
          const bytes = new Uint8Array(buf);
          const prefetchHandle = w.hook_prefetch_template();
          inWasm(w, bytes, (ptr, len) => {
            w.hook_decrypt_fragment(prefetchHandle, ptr, len);
          });
          // ALAC repair
          if (decryptedInit) {
            inWasm(w, bytes, (ptr, len) => {
              inWasm(w, new Uint8Array(decryptedInit), (iPtr, iLen) => {
                w.hook_repair_alac(ptr, len, iPtr, iLen);
              });
            });
          }
          return bytes.buffer;
        } else if (seg.key === 'track') {
          let handle = templateHandles.get(playlist.keyUri);
          if (!handle) {
            // Fetch template if not cached
            const keyUrl = `${SERVER}/key?adamId=${playlist.adamId}&uri=${encodeURIComponent(playlist.keyUri)}`;
            const keyRes = await fetch(keyUrl, {
              headers: { 'User-Agent': UA, Origin: SERVER, Referer: SERVER + '/' },
            });
            const templateJson = await keyRes.text();
            handle = loadTemplate(w, templateJson);
            templateHandles.set(playlist.keyUri, handle);
          }
          return decryptFragment(w, handle, buf, decryptedInit);
        }
        return buf; // unencrypted segment
      }));

      decryptedSegments.push(...results);
    }

    // 7. Write fragmented MP4 (init + segments)
    onProgress?.('Writing fragmented MP4...');
    const tempId = randomUUID();
    const fmp4Path = join(CACHE_DIR, `${tempId}.fmp4`);
    const outputPath = join(CACHE_DIR, `${adamId}.m4a`);

    // Calculate total size and write
    let totalSize = decryptedInit.byteLength;
    for (const seg of decryptedSegments) totalSize += seg.byteLength;

    const combined = new Uint8Array(totalSize);
    let offset = 0;
    combined.set(new Uint8Array(decryptedInit), offset); offset += decryptedInit.byteLength;
    for (const seg of decryptedSegments) {
      combined.set(new Uint8Array(seg), offset); offset += seg.byteLength;
    }
    await writeFile(fmp4Path, combined);

    // 8. Remux with ffmpeg (fMP4 → regular MP4/M4A)
    if (NO_REMUX) {
      // No ffmpeg binary available to exec (normal on Android, where ffmpeg-kit runs
      // in-process and ships no executable). The fMP4 is playable as-is by most
      // players, so promote it rather than attempting a spawn that can only fail.
      onProgress?.('Skipping remux (no ffmpeg binary); serving fMP4 directly');
      const { rename } = await import('node:fs/promises');
      await rename(fmp4Path, outputPath);
      return outputPath;
    }
    onProgress?.(`Remuxing with ffmpeg (${FFMPEG_BIN})...`);
    try {
      await execFileAsync(FFMPEG_BIN, [
        '-y', '-i', fmp4Path, '-c', 'copy', '-movflags', '+faststart', outputPath,
      ], { timeout: 60_000 });
      onProgress?.('Remux complete');
    } catch (e) {
      // If ffmpeg fails, the fMP4 itself is still playable by most players.
      // ffmpeg reports the real reason on stderr, so surface that too.
      const detail = (e.stderr || '').toString().trim().split('\n').slice(-5).join(' | ');
      console.error(
        `ffmpeg remux failed (bin=${FFMPEG_BIN}, code=${e.code ?? '?'}): ${e.message}` +
        (detail ? ` — stderr: ${detail}` : '') +
        ' — falling back to fMP4'
      );
      const { rename } = await import('node:fs/promises');
      await rename(fmp4Path, outputPath);
    }

    // Cleanup temp
    try { await unlink(fmp4Path); } catch {}

    return outputPath;
  } finally {
    // Free WASM template handles
    for (const handle of templateHandles.values()) {
      try { w.hook_template_free(handle); } catch {}
    }
  }
}

// ── Cache management ──────────────────────────────────────────────────────

async function ensureCacheDir() {
  try { await mkdir(CACHE_DIR, { recursive: true }); } catch {}
}

async function getCached(adamId) {
  const path = join(CACHE_DIR, `${adamId}.m4a`);
  try {
    const s = await stat(path);
    if (s.size > 0) return path;
  } catch {}
  return null;
}

async function pruneCache() {
  try {
    const files = (await readdir(CACHE_DIR))
      .filter(f => f.endsWith('.m4a'))
      .map(f => join(CACHE_DIR, f));
    if (files.length <= MAX_CACHE) return;
    const stats = await Promise.all(files.map(async f => ({ f, t: (await stat(f)).mtimeMs })));
    stats.sort((a, b) => a.t - b.t);
    const toRemove = stats.slice(0, stats.length - MAX_CACHE);
    await Promise.all(toRemove.map(({ f }) => unlink(f).catch(() => {})));
  } catch {}
}

// ── HTTP server ───────────────────────────────────────────────────────────

const inFlight = new Map(); // adamId → Promise<path>

async function handleRequest(req, res) {
  const url = new URL(req.url, `http://localhost:${PORT}`);

  if (url.pathname === '/health') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end('{"ok":true}');
    return;
  }

  const infoMatch = url.pathname.match(/^\/info\/(\d+)$/);
  if (infoMatch) {
    const adamId = infoMatch[1];
    try {
      const parseResp = await fetchJson(`${SERVER}/parse/song/${adamId}`);
      const masterUrl = parseResp?.data?.masterUrl;
      if (!masterUrl || !/\.m3u8$/i.test(new URL(masterUrl).pathname)) {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ adamId, type: 'widevine', quality: 'AAC-LC 256kbps' }));
        return;
      }
      const { text, finalUrl } = await fetchText(masterUrl);
      const variants = parseMasterPlaylist(text, finalUrl);
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ adamId, type: 'fairplay', variants }));
    } catch (e) {
      res.writeHead(500, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ error: e.message }));
    }
    return;
  }

  const decryptMatch = url.pathname.match(/^\/decrypt\/(\d+)$/);
  if (decryptMatch) {
    const adamId = decryptMatch[1];
    const quality = url.searchParams.get('quality') || 'best';

    const startedAt = Date.now();
    try {
      // Check cache
      let filePath = await getCached(adamId);
      if (filePath) {
        console.log(`[${adamId}] cache hit: ${filePath}`);
      } else {
        console.log(`[${adamId}] cache miss, starting decrypt (quality=${quality})`);
        // Deduplicate concurrent requests for same song
        if (!inFlight.has(adamId)) {
          inFlight.set(adamId, decryptSong(adamId, quality, (msg) => {
            console.log(`[${adamId}] ${msg}`);
          }));
        } else {
          console.log(`[${adamId}] joining in-flight decrypt`);
        }
        try {
          filePath = await inFlight.get(adamId);
        } finally {
          inFlight.delete(adamId);
        }
        console.log(`[${adamId}] decrypt finished in ${Date.now() - startedAt}ms`);
        pruneCache().catch(() => {}); // async cleanup
      }

      const s = await stat(filePath);
      console.log(`[${adamId}] serving ${s.size} bytes (total ${Date.now() - startedAt}ms)`);
      res.writeHead(200, {
        'Content-Type': 'audio/mp4',
        'Content-Length': s.size,
        'Cache-Control': 'public, max-age=3600',
        'Accept-Ranges': 'bytes',
      });
      createReadStream(filePath).pipe(res);
    } catch (e) {
      // Full stack, not just the message — the bridge log is often the only artifact
      // available when the decrypt pipeline fails on a device.
      console.error(`[${adamId}] Error after ${Date.now() - startedAt}ms: ${e.stack || e.message}`);
      res.writeHead(500, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ error: e.message }));
    }
    return;
  }

  res.writeHead(404);
  res.end('Not found');
}

// ── Main ──────────────────────────────────────────────────────────────────

await ensureCacheDir();

// Pre-load WASM modules
console.log('Loading WASM modules...');
await loadHookWasm();
console.log('  hook.wasm loaded (FairPlay decryption)');
// media.wasm loaded on demand (only for Widevine songs)

const server = createServer(handleRequest);
server.listen(PORT, '127.0.0.1', () => {
  console.log(`Fantastic decrypt server listening on http://127.0.0.1:${PORT}`);
  console.log(`  Fantastic server: ${SERVER}`);
  console.log(`  Cache: ${CACHE_DIR} (max ${MAX_CACHE} songs)`);
  // Signal readiness to parent process
  if (process.send) process.send({ ready: true, port: PORT });
});
