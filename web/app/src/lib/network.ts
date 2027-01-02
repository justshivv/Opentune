/** Nothing could be reached at all: a verdict on the connection, not on what was asked for. */
export class NetworkError extends Error {
  override readonly name = 'NetworkError';

  constructor() {
    super('Couldn’t reach YouTube. Check the internet connection.');
  }
}

/** Whether [error] is the connection failing rather than a server answering no. */
export function isNetworkFailure(error: unknown): boolean {
  if (error instanceof NetworkError || globalThis.navigator?.onLine === false) return true;
  // Chrome, Firefox and Safari, in that order.
  return error instanceof TypeError && /failed to fetch|networkerror|load failed/i.test(error.message);
}
