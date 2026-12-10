/**
 * Telegram as a music source, shared by the desktop app (web/desktop/src/main/telegram, TDLib
 * through tdl) and the web player (web/app/src/telegram/browser, TDLib as WebAssembly through
 * tdweb): TDLib's JSON calls (read-only), signing in, the library and how it's kept in step.
 * Plain TypeScript with no Node or DOM-only APIs, so both can run it; each module is also
 * importable on its own as `@opentune/shared/telegram/<module>`.
 */
export * from './types.ts';
export { READ_ONLY_METHODS, EXECUTE_METHODS, ForbiddenTdlibCall, assertReadOnly, typeOf, type TdObject } from './tdjson.ts';
export { TdlTelegramClient, type TdTransport } from './client.ts';
export * from './auth.ts';
export * from './validate.ts';
export * from './formats.ts';
export * from './metadata.ts';
export * from './store.ts';
export * from './libraryView.ts';
export * from './sync.ts';
export * from './cache.ts';
export * from './files.ts';
export * from './range.ts';
export * from './session.ts';
export * from './service.ts';
export * from './bytes.ts';
