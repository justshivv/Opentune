import { getCACertificates, setDefaultCACertificates } from 'node:tls';
import { fetch as undiciFetch, ProxyAgent, type Dispatcher } from 'undici';

/**
 * Requests made by the main process (YouTube sign-in, add-ons, lyrics, Spotify, Last.fm) go
 * the way the system sends them. Chromium already follows the system's proxy settings for
 * the page; Node's fetch doesn't, so each request asks the session where its URL should go
 * (`session.resolveProxy`, the same answer Chromium uses, PAC scripts included) and goes
 * through that proxy when there is one.
 */

/** Electron's user agent without the app's and Electron's own tokens: the Chrome it runs. */
export function chromeAgent(agent: string): string {
  return agent.replace(/\s(?:Electron|NepTune|neptune|@opentune\/desktop)\/\S+/g, '').trim();
}

/**
 * Trusts the system's own certificates beside Node's built-in list, as Chromium does for the
 * page: an antivirus or a company proxy that re-signs HTTPS adds its certificate there, and
 * without it every request made here failed while the page loaded. Call before any request.
 */
export function trustSystemCertificates(): void {
  try {
    const system = getCACertificates('system');
    if (system.length) setDefaultCACertificates([...new Set([...getCACertificates('default'), ...system])]);
  } catch (error) {
    console.error('[tls] system certificates not read:', error);
  }
}

/** Where a URL should go: straight there, or through an HTTP(S) proxy at this address. */
export type Route = { direct: true } | { direct: false; proxy: string };

const DIRECT: Route = { direct: true };

/**
 * The first usable entry of a PAC-style answer ("PROXY host:port; DIRECT"). HTTP and HTTPS
 * proxies are followed. SOCKS isn't something Node's fetch can speak, so an answer that
 * offers only SOCKS goes direct, as does one that can't be read.
 */
export function routeOf(pac: string): Route {
  for (const entry of pac.split(';')) {
    const [kind = '', address = ''] = entry.trim().split(/\s+/, 2);
    const type = kind.toUpperCase();
    if (type === 'DIRECT') return DIRECT;
    if ((type === 'PROXY' || type === 'HTTP' || type === 'HTTPS') && /^[A-Za-z0-9.\-[\]:]+:\d{1,5}$/.test(address)) {
      return { direct: false, proxy: `${type === 'HTTPS' ? 'https' : 'http'}://${address}` };
    }
  }
  return DIRECT;
}

const ROUTE_TTL_MS = 60_000;
const routes = new Map<string, { route: Route; at: number }>();
const agents = new Map<string, Dispatcher>();

function agentFor(proxy: string): Dispatcher {
  let agent = agents.get(proxy);
  if (!agent) {
    agent = new ProxyAgent(proxy);
    agents.set(proxy, agent);
  }
  return agent;
}

/**
 * Sends the main process's fetches through the system's proxy, as [resolve] (the session's
 * `resolveProxy`) reports it for each origin; answers are kept for a minute. Call once,
 * before any request.
 */
export function useSystemProxy(resolve: (url: string) => Promise<string>): void {
  const plain = globalThis.fetch.bind(globalThis);
  const routeFor = async (url: URL): Promise<Route> => {
    const key = url.origin;
    const kept = routes.get(key);
    if (kept && Date.now() - kept.at < ROUTE_TTL_MS) return kept.route;
    const route = await resolve(url.href).then(routeOf, () => DIRECT);
    routes.set(key, { route, at: Date.now() });
    return route;
  };
  globalThis.fetch = async (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
    // A Request object carries its own method and body: those few go as they are.
    if (typeof input !== 'string' && !(input instanceof URL)) return plain(input, init);
    const href = typeof input === 'string' ? input : input.href;
    let url: URL;
    try {
      url = new URL(href);
    } catch {
      return plain(input, init);
    }
    if (url.protocol !== 'https:' && url.protocol !== 'http:') return plain(input, init);
    const route = await routeFor(url);
    if (route.direct) return plain(input, init);
    // undici's own fetch with its own agent: Node's built-in fetch is a different undici,
    // and a dispatcher from one doesn't reliably work with the other.
    return (await undiciFetch(href, { ...(init as object), dispatcher: agentFor(route.proxy) } as never)) as unknown as Response;
  };
}
