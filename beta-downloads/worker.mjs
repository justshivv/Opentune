// Beta APKs for testers, from the R2 bucket the Beta workflow uploads to.
//
// A file is at /<link>/<name>, where <link> is 32 random hex characters made for
// each beta and posted only in the private Discord channel. Nothing is listed,
// anything else is "not found", and a beta older than KEEP_DAYS is gone (the
// bucket's own rule deletes it too).

const LINK = /^\/([0-9a-f]{32})\/(NepTune-[0-9A-Za-z.\-]+\.(?:apk|txt))$/;
const DAY_MS = 24 * 60 * 60 * 1000;

export default {
  async fetch(request, env) {
    if (request.method !== "GET" && request.method !== "HEAD") {
      return text(405, "Only downloads here.", { Allow: "GET, HEAD" });
    }
    const match = LINK.exec(new URL(request.url).pathname);
    if (!match) return text(404, "Not found.");
    const key = `${match[1]}/${match[2]}`;
    const head = await env.BETAS.head(key);
    if (!head) return text(404, "Not found.");
    const keepDays = Number(env.KEEP_DAYS) || 30;
    if (Date.now() - head.uploaded.getTime() > keepDays * DAY_MS) {
      return text(410, "This beta has expired. Ask in the beta channel for the latest one.");
    }
    const object = request.method === "HEAD"
      ? head
      : await env.BETAS.get(key, { range: request.headers, onlyIf: request.headers });
    if (!object) return text(404, "Not found.");
    const headers = new Headers();
    object.writeHttpMetadata(headers);
    headers.set("ETag", object.httpEtag);
    headers.set("Accept-Ranges", "bytes");
    headers.set("Cache-Control", "private, no-store");
    headers.set("X-Robots-Tag", "noindex");
    headers.set("Content-Disposition", `attachment; filename="${match[2]}"`);
    if (match[2].endsWith(".apk")) headers.set("Content-Type", "application/vnd.android.package-archive");
    // onlyIf matched nothing new: the copy the phone has is current.
    if (request.method === "GET" && !("body" in object)) return new Response(null, { status: 304, headers });
    const range = object.range;
    if (request.method === "GET" && range && request.headers.has("Range")) {
      const start = range.offset ?? object.size - range.suffix;
      const length = range.length ?? object.size - start;
      headers.set("Content-Range", `bytes ${start}-${start + length - 1}/${object.size}`);
      headers.set("Content-Length", String(length));
      return new Response(object.body, { status: 206, headers });
    }
    headers.set("Content-Length", String(object.size));
    return new Response(request.method === "HEAD" ? null : object.body, { status: 200, headers });
  },
};

function text(status, body, extra = {}) {
  return new Response(body, {
    status,
    headers: { "Content-Type": "text/plain; charset=utf-8", "X-Robots-Tag": "noindex", ...extra },
  });
}
