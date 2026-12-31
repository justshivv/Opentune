/** What the TDLib build lists beside tdweb.js (third_party/tdlib/build-web.sh writes it as manifest.json). */
export interface TdwebManifest {
  tdlib: string;
  commit: string;
  /** The wrapper's file name, e.g. tdweb.js. */
  entry: string;
  /** Every file's size together: what a first visit downloads. */
  bytes: number;
  files: { name: string; bytes: number; sha256: string }[];
}

export function parseManifest(value: unknown): TdwebManifest | null {
  const m = value as Partial<TdwebManifest> | null;
  if (!m || typeof m !== 'object' || typeof m.entry !== 'string' || !/^[\w.-]+\.js$/.test(m.entry)) return null;
  if (typeof m.bytes !== 'number' || !Number.isFinite(m.bytes) || !Array.isArray(m.files)) return null;
  return { tdlib: String(m.tdlib ?? ''), commit: String(m.commit ?? ''), entry: m.entry, bytes: m.bytes, files: m.files };
}
