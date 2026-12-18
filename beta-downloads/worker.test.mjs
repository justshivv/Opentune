import { test } from "node:test";
import assert from "node:assert/strict";
import worker from "./worker.mjs";

const LINK = "0123456789abcdef0123456789abcdef";
const NAME = "NepTune-v1.3.0-beta.1-arm64-v8a.apk";
const DATA = new TextEncoder().encode("apk bytes here");

function bucket(uploaded = new Date()) {
  const stored = new Map([[`${LINK}/${NAME}`, DATA]]);
  const meta = (key) => ({
    key, size: stored.get(key).length, uploaded, httpEtag: '"e1"',
    writeHttpMetadata() {},
  });
  return {
    async head(key) { return stored.has(key) ? meta(key) : null; },
    async get(key, opts) {
      if (!stored.has(key)) return null;
      const bytes = stored.get(key);
      const range = opts?.range?.get?.("Range");
      if (range) {
        const [, a, b] = /bytes=(\d+)-(\d*)/.exec(range);
        const offset = Number(a);
        const length = (b ? Number(b) + 1 : bytes.length) - offset;
        return { ...meta(key), body: bytes.slice(offset, offset + length), range: { offset, length } };
      }
      return { ...meta(key), body: bytes };
    },
  };
}

const env = (uploaded) => ({ BETAS: bucket(uploaded), KEEP_DAYS: "30" });
const get = (path, init) => worker.fetch(new Request(`https://beta.example${path}`, init), env());

test("serves a beta APK at its link", async () => {
  const r = await get(`/${LINK}/${NAME}`);
  assert.equal(r.status, 200);
  assert.equal(r.headers.get("Content-Type"), "application/vnd.android.package-archive");
  assert.match(r.headers.get("Content-Disposition"), /attachment/);
  assert.equal(await r.text(), "apk bytes here");
});

test("answers a byte range, so a download can resume", async () => {
  const r = await get(`/${LINK}/${NAME}`, { headers: { Range: "bytes=4-8" } });
  assert.equal(r.status, 206);
  assert.equal(r.headers.get("Content-Range"), `bytes 4-8/${DATA.length}`);
  assert.equal(await r.text(), "bytes");
});

test("lists nothing and finds nothing without the exact link", async () => {
  for (const path of ["/", `/${LINK}`, `/${LINK}/`, `/${"f".repeat(32)}/${NAME}`, `/${LINK}/../${NAME}`, `/${LINK}/other.zip`]) {
    assert.equal((await get(path)).status, 404, path);
  }
});

test("refuses anything but downloads", async () => {
  assert.equal((await get(`/${LINK}/${NAME}`, { method: "PUT", body: "x" })).status, 405);
});

test("a beta past its days is gone", async () => {
  const old = new Date(Date.now() - 31 * 24 * 60 * 60 * 1000);
  const r = await worker.fetch(new Request(`https://beta.example/${LINK}/${NAME}`), env(old));
  assert.equal(r.status, 410);
});
