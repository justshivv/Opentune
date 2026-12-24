import { randomBytes, timingSafeEqual } from 'node:crypto';
import { createServer, type IncomingMessage, type Server, type ServerResponse } from 'node:http';
import type { LocalApiState } from '@opentune/shared/bridge';
import type { JsonStore } from './store.ts';

/**
 * Opt-in loopback-only HTTP control API (`127.0.0.1`) for NepTune Desktop (Electron):
 * - Disabled by default until enabled in Settings.
 * - Strictly bound to `127.0.0.1`.
 * - Requires `Authorization: Bearer <token>` verified with `timingSafeEqual`.
 * - Rejects requests carrying an `Origin` header (`403`) or non-loopback `Host` header (`403`).
 * - Never emits CORS headers; caps request bodies at 16 KiB (`413`).
 */

export const DEFAULT_LOCAL_API_PORT = 27842;
export const MIN_LOCAL_API_PORT = 1024;
export const MAX_LOCAL_API_PORT = 65535;
export const MAX_BODY_BYTES = 16 * 1024;
export const MAX_QUERY_LEN = 200;
const YOUTUBE_ID = /^[A-Za-z0-9_-]{11}$/;
const TOKEN_VAULT_KEY = 'localApi.token';

export interface LocalApiConfig {
  enabled: boolean;
  port: number;
}

export const NO_LOCAL_API: LocalApiConfig = {
  enabled: false,
  port: DEFAULT_LOCAL_API_PORT,
};

export interface LocalApiTrack {
  videoId: string;
  title: string;
  artist: string;
  album: string | null;
  duration: string | null;
  thumbnailUrl: string | null;
}

export interface LocalApiStatusPayload {
  app: string;
  playing: boolean;
  wantsPlay: boolean;
  loading: boolean;
  positionMs: number;
  durationMs: number;
  volume: number;
  shuffle: boolean;
  repeat: 'off' | 'all' | 'one';
  track: LocalApiTrack | null;
  queue: LocalApiTrack[];
}

export type LocalApiOp =
  | { op: 'status' }
  | { op: 'lyrics' }
  | { op: 'search'; query: string; limit: number }
  | {
      op: 'play';
      videoId?: string;
      query?: string;
      title?: string;
      artist?: string;
      album?: string;
      duration?: string;
      thumbnailUrl?: string;
      radio: boolean;
      replaceQueue: boolean;
    }
  | {
      op: 'queue';
      videoId?: string;
      query?: string;
      title?: string;
      artist?: string;
      album?: string;
      duration?: string;
      thumbnailUrl?: string;
      mode: 'next' | 'end';
    }
  | { op: 'control'; action: string; value?: unknown };

export type LocalApiDispatchResult =
  | { status: number; body: Record<string, unknown> };

export interface LocalApiDeps {
  config: JsonStore<LocalApiConfig>;
  secrets: { get(name: string): string | null; set(name: string, value: string | null): Promise<void> };
  dispatch(op: LocalApiOp): Promise<LocalApiDispatchResult>;
  copyToClipboard(text: string): void;
  changed(state: LocalApiState): void;
}

export function generateLocalApiToken(): string {
  return randomBytes(32).toString('base64url');
}

export function maskToken(token: string | null): string | null {
  if (!token) return null;
  if (token.length <= 10) return '••••••••';
  return `${token.slice(0, 4)}••••••••••••${token.slice(-4)}`;
}

export function isLoopbackHost(hostHeader: string | undefined): boolean {
  if (!hostHeader) return false;
  const normalized = hostHeader.trim().toLowerCase();
  const host = normalized.startsWith('[') ? `${normalized.split(']')[0]}]` : normalized.split(':')[0] ?? '';
  return host === '127.0.0.1' || host === 'localhost' || host === '[::1]';
}

export function isAuthorizedBearer(authHeader: string | undefined, expected: string): boolean {
  if (!authHeader || !expected) return false;
  const trimmed = authHeader.trim();
  if (!trimmed.toLowerCase().startsWith('bearer ')) return false;
  const provided = trimmed.slice(7).trim();
  if (!provided) return false;
  const a = Buffer.from(expected, 'utf8');
  const b = Buffer.from(provided, 'utf8');
  if (a.length !== b.length) return false;
  return timingSafeEqual(a, b);
}

export function isValidYouTubeId(id: string): boolean {
  return YOUTUBE_ID.test(id);
}

export class LocalApiService {
  private server: Server | null = null;
  private boundPort: number | null = null;
  private error: string | null = null;
  private lifecycle: Promise<void> = Promise.resolve();
  private readonly deps: LocalApiDeps;

  constructor(deps: LocalApiDeps) {
    this.deps = deps;
  }

  private enqueue<T>(work: () => Promise<T>): Promise<T> {
    const run = this.lifecycle.then(work, work);
    this.lifecycle = run.then(
      () => undefined,
      () => undefined,
    );
    return run;
  }

  get state(): LocalApiState {
    const cfg = this.deps.config.get();
    const token = this.deps.secrets.get(TOKEN_VAULT_KEY);
    return {
      enabled: cfg.enabled,
      port: this.safePort(cfg.port),
      boundPort: this.boundPort,
      tokenPreview: maskToken(token),
      error: this.error,
    };
  }

  startIfEnabled(): Promise<LocalApiState> {
    return this.enqueue(async () => {
      const cfg = this.deps.config.get();
      if (!cfg.enabled) return this.state;
      await this.ensureToken();
      if (!this.deps.config.get().enabled) return this.emit();
      await this.startServer(this.safePort(this.deps.config.get().port), true);
      return this.emit();
    });
  }

  setEnabled(enabled: boolean): Promise<LocalApiState> {
    const port = this.safePort(this.deps.config.get().port);
    this.deps.config.set({ enabled, port });
    return this.enqueue(async () => {
      const current = this.deps.config.get();
      if (current.enabled) {
        await this.ensureToken();
        if (!this.deps.config.get().enabled) {
          await this.closeServer();
          this.error = null;
          return this.emit();
        }
        await this.startServer(this.safePort(this.deps.config.get().port), true);
      } else {
        await this.closeServer();
        this.error = null;
      }
      return this.emit();
    });
  }

  setPort(port: number): Promise<LocalApiState> {
    if (!Number.isInteger(port) || port < MIN_LOCAL_API_PORT || port > MAX_LOCAL_API_PORT) {
      return Promise.reject(Object.assign(new Error(`Port must be between ${MIN_LOCAL_API_PORT} and ${MAX_LOCAL_API_PORT}`), { code: 'protocol' }));
    }
    this.deps.config.set({ port });
    return this.enqueue(async () => {
      const current = this.deps.config.get();
      if (current.enabled) {
        await this.startServer(this.safePort(current.port), true);
      }
      return this.emit();
    });
  }

  async regenerateToken(): Promise<LocalApiState> {
    const fresh = generateLocalApiToken();
    await this.deps.secrets.set(TOKEN_VAULT_KEY, fresh);
    return this.emit();
  }

  copyToken(): { copied: boolean } {
    const token = this.deps.secrets.get(TOKEN_VAULT_KEY);
    if (!token) return { copied: false };
    this.deps.copyToClipboard(token);
    return { copied: true };
  }

  stop(): Promise<void> {
    return this.enqueue(() => this.closeServer());
  }

  /** Used by tests to bind an ephemeral port (0) directly. */
  startOnPortForTest(port: number): Promise<number> {
    return this.enqueue(async () => {
      await this.ensureToken();
      await this.startServer(port, false);
      return this.boundPort ?? -1;
    });
  }

  private async closeServer(): Promise<void> {
    const current = this.server;
    this.server = null;
    this.boundPort = null;
    if (!current) return;
    await new Promise<void>((resolve) => {
      current.close(() => resolve());
      current.closeAllConnections?.();
    });
  }

  private safePort(p: number): number {
    return Number.isInteger(p) && p >= MIN_LOCAL_API_PORT && p <= MAX_LOCAL_API_PORT ? p : DEFAULT_LOCAL_API_PORT;
  }

  private async ensureToken(): Promise<string> {
    const existing = this.deps.secrets.get(TOKEN_VAULT_KEY)?.trim();
    if (existing && existing.length >= 32) return existing;
    const fresh = generateLocalApiToken();
    await this.deps.secrets.set(TOKEN_VAULT_KEY, fresh);
    return fresh;
  }

  private emit(): LocalApiState {
    const s = this.state;
    this.deps.changed(s);
    return s;
  }

  private async startServer(port: number, requireEnabled: boolean): Promise<void> {
    await this.closeServer();
    if (requireEnabled && !this.deps.config.get().enabled) return;
    this.error = null;
    const srv = createServer((req, res) => {
      void this.handleRequest(req, res).catch((err: unknown) => {
        console.error('[local-api] unhandled error:', err);
        if (!res.headersSent) sendJson(res, 500, { error: 'internal_error' });
      });
    });
    await new Promise<void>((resolve) => {
      srv.once('error', (err: NodeJS.ErrnoException) => {
        this.error = err.code === 'EADDRINUSE' ? `Port ${port} on 127.0.0.1 is already in use.` : err.message;
        this.server = null;
        this.boundPort = null;
        resolve();
      });
      srv.listen(port, '127.0.0.1', () => {
        if (requireEnabled && !this.deps.config.get().enabled) {
          srv.close(() => resolve());
          srv.closeAllConnections?.();
          return;
        }
        const addr = srv.address();
        this.server = srv;
        this.boundPort = typeof addr === 'object' && addr ? addr.port : port;
        resolve();
      });
    });
  }

  private async handleRequest(req: IncomingMessage, res: ServerResponse): Promise<void> {
    // 1) Reject browser cross-origin & DNS rebinding attempts before reading the body.
    const origin = req.headers.origin;
    if (typeof origin === 'string' && origin.trim().length > 0) {
      sendJson(res, 403, { error: 'forbidden_origin' });
      return;
    }
    if (!isLoopbackHost(req.headers.host)) {
      sendJson(res, 403, { error: 'forbidden_host' });
      return;
    }

    // 2) Authenticate Bearer token in constant time.
    const expected = this.deps.secrets.get(TOKEN_VAULT_KEY)?.trim() ?? '';
    if (!isAuthorizedBearer(req.headers.authorization, expected)) {
      res.setHeader('WWW-Authenticate', 'Bearer realm="NepTune Local API"');
      sendJson(res, 401, { error: 'unauthorized' });
      return;
    }

    const method = (req.method ?? 'GET').toUpperCase();
    let url: URL;
    try {
      url = new URL(req.url ?? '/', 'http://127.0.0.1');
    } catch {
      sendJson(res, 400, { error: 'bad_url' });
      return;
    }
    const path = url.pathname.replace(/\/+$/, '') || '/';

    if (path === '/status') {
      if (method !== 'GET') return sendMethodNotAllowed(res, 'GET');
      const result = await this.deps.dispatch({ op: 'status' });
      return sendJson(res, result.status, result.body);
    }

    if (path === '/lyrics') {
      if (method !== 'GET') return sendMethodNotAllowed(res, 'GET');
      const result = await this.deps.dispatch({ op: 'lyrics' });
      return sendJson(res, result.status, result.body);
    }

    if (path === '/search') {
      if (method !== 'GET') return sendMethodNotAllowed(res, 'GET');
      const query = (url.searchParams.get('q') ?? '').trim();
      if (!query || query.length > MAX_QUERY_LEN) return sendJson(res, 400, { error: 'invalid_query' });
      const rawLimit = Number.parseInt(url.searchParams.get('limit') ?? '10', 10);
      const limit = Number.isFinite(rawLimit) ? Math.min(25, Math.max(1, rawLimit)) : 10;
      const result = await this.deps.dispatch({ op: 'search', query, limit });
      return sendJson(res, result.status, result.body);
    }

    if (path === '/play') {
      if (method !== 'POST') return sendMethodNotAllowed(res, 'POST');
      const body = await readJsonBody(req, res);
      if (!body) return;
      const parsed = parseTrackRequest(body, res);
      if (!parsed) return;
      const result = await this.deps.dispatch({
        op: 'play',
        ...parsed,
        radio: body.radio === true,
        replaceQueue: body.replaceQueue === true,
      });
      return sendJson(res, result.status, result.body);
    }

    if (path === '/queue') {
      if (method !== 'POST') return sendMethodNotAllowed(res, 'POST');
      const body = await readJsonBody(req, res);
      if (!body) return;
      const rawMode = typeof body.mode === 'string' ? body.mode.trim().toLowerCase() : 'end';
      const mode: 'next' | 'end' | null =
        rawMode === 'next' ? 'next' : rawMode === '' || rawMode === 'end' || rawMode === 'last' || rawMode === 'append' ? 'end' : null;
      if (!mode) return sendJson(res, 400, { error: 'invalid_mode' });
      const parsed = parseTrackRequest(body, res);
      if (!parsed) return;
      const result = await this.deps.dispatch({ op: 'queue', ...parsed, mode });
      return sendJson(res, result.status, result.body);
    }

    if (path === '/control') {
      if (method !== 'POST') return sendMethodNotAllowed(res, 'POST');
      const body = await readJsonBody(req, res);
      if (!body) return;
      const action = typeof body.action === 'string' ? body.action.trim().toLowerCase() : '';
      if (!action) return sendJson(res, 400, { error: 'missing_action' });
      const value = body.value !== undefined ? body.value : action === 'seek' ? body.positionMs : undefined;
      const result = await this.deps.dispatch({ op: 'control', action, value });
      return sendJson(res, result.status, result.body);
    }

    sendJson(res, 404, { error: 'not_found' });
  }
}

function parseHttpsThumbnail(raw: unknown): string | null | undefined {
  if (raw === undefined || raw === null) return undefined;
  if (typeof raw !== 'string') return null;
  const trimmed = raw.trim();
  if (!trimmed) return undefined;
  if (trimmed.length > 1024) return null;
  try {
    const parsed = new URL(trimmed);
    if (parsed.protocol !== 'https:' || parsed.username || parsed.password) return null;
    return parsed.href;
  } catch {
    return null;
  }
}

function parseTrackRequest(
  body: Record<string, unknown>,
  res: ServerResponse,
): { videoId?: string; query?: string; title?: string; artist?: string; album?: string; duration?: string; thumbnailUrl?: string } | null {
  const videoId = typeof body.videoId === 'string' ? body.videoId.trim() : '';
  const query = typeof body.query === 'string' ? body.query.trim() : '';
  if (videoId) {
    if (!isValidYouTubeId(videoId)) {
      sendJson(res, 400, { error: 'invalid_video_id' });
      return null;
    }
    const thumbnailUrl = parseHttpsThumbnail(body.thumbnailUrl);
    if (thumbnailUrl === null) {
      sendJson(res, 400, { error: 'invalid_thumbnail_url' });
      return null;
    }
    return {
      videoId,
      ...(typeof body.title === 'string' && body.title.trim() ? { title: body.title.trim().slice(0, 300) } : {}),
      ...(typeof body.artist === 'string' && body.artist.trim() ? { artist: body.artist.trim().slice(0, 300) } : {}),
      ...(typeof body.album === 'string' && body.album.trim() ? { album: body.album.trim().slice(0, 300) } : {}),
      ...(typeof body.duration === 'string' && body.duration.trim() ? { duration: body.duration.trim().slice(0, 32) } : {}),
      ...(thumbnailUrl ? { thumbnailUrl } : {}),
    };
  }
  if (query) {
    if (query.length > MAX_QUERY_LEN) {
      sendJson(res, 400, { error: 'invalid_query' });
      return null;
    }
    return { query };
  }
  sendJson(res, 400, { error: 'missing_video_id_or_query' });
  return null;
}

async function readJsonBody(req: IncomingMessage, res: ServerResponse): Promise<Record<string, unknown> | null> {
  const chunks: Buffer[] = [];
  let total = 0;
  for await (const chunk of req) {
    const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
    total += buf.length;
    if (total > MAX_BODY_BYTES) {
      sendJson(res, 413, { error: 'payload_too_large' });
      return null;
    }
    chunks.push(buf);
  }
  const text = Buffer.concat(chunks).toString('utf8').trim();
  if (!text) {
    sendJson(res, 400, { error: 'empty_body' });
    return null;
  }
  try {
    const parsed = JSON.parse(text) as unknown;
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      sendJson(res, 400, { error: 'invalid_json' });
      return null;
    }
    return parsed as Record<string, unknown>;
  } catch {
    sendJson(res, 400, { error: 'invalid_json' });
    return null;
  }
}

function sendMethodNotAllowed(res: ServerResponse, allow: string): void {
  res.setHeader('Allow', allow);
  sendJson(res, 405, { error: 'method_not_allowed' });
}

function sendJson(res: ServerResponse, status: number, payload: Record<string, unknown>): void {
  const body = Buffer.from(JSON.stringify(payload), 'utf8');
  res.statusCode = status;
  res.setHeader('Content-Type', 'application/json; charset=utf-8');
  res.setHeader('Cache-Control', 'no-store');
  res.setHeader('X-Content-Type-Options', 'nosniff');
  res.setHeader('Content-Length', String(body.length));
  res.end(body);
}
