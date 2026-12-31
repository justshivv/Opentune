/**
 * Base64 as TDLib's JSON writes bytes, in Node (the desktop app's main process) and in a
 * browser (the web player) alike: Node's Buffer when it's there, atob/btoa otherwise.
 */

interface BufferLike {
  from(data: Uint8Array | string, encoding?: string): Uint8Array & { toString(encoding: string): string };
}

const nodeBuffer = (globalThis as { Buffer?: BufferLike }).Buffer ?? null;

export function toBase64(bytes: Uint8Array): string {
  if (nodeBuffer) return nodeBuffer.from(bytes).toString('base64');
  let text = '';
  for (let at = 0; at < bytes.length; at += 0x8000) text += String.fromCharCode(...bytes.subarray(at, at + 0x8000));
  return btoa(text);
}

/** Throws on text that isn't base64 (in a browser; Node's Buffer skips what it can't read). */
export function fromBase64(text: string): Uint8Array {
  if (nodeBuffer) return new Uint8Array(nodeBuffer.from(text, 'base64'));
  const binary = atob(text);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
  return bytes;
}

/** [count] random bytes from the platform's CSPRNG (WebCrypto, in Node and browsers). */
export function randomBytes(count: number): Uint8Array {
  return globalThis.crypto.getRandomValues(new Uint8Array(count));
}
