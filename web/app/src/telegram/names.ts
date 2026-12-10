/**
 * Names the web player's Telegram keeps its data under, in the page's IndexedDB: read by the
 * small part loaded with the player (host.ts) as well as by the part loaded with Telegram.
 */

/** NepTune's own database: the sealed keys, the library, covers, when files were played. */
export const NEPTUNE_DB = 'neptune-telegram';
/** The store of sealed values; a key starting with SEALED_PREFIX is one. */
export const SECRETS_STORE = 'secrets';
export const SEALED_PREFIX = 'entry:';
/** tdweb's instance: its databases are this (files) and /<this>/dbfs (TDLib's database). */
export const TDWEB_INSTANCE = 'neptune-tdlib';
/** Where the TDLib build is served, under the player's base URL. */
export const TDLIB_DIR = 'tdlib/';
