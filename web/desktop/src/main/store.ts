import { mkdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs';
import { dirname } from 'node:path';

/**
 * A small JSON file of settings (never secrets: those go through vault.ts). Written whole,
 * through a temporary file, so a crash mid-write leaves the old copy.
 */
export class JsonStore<T extends object> {
  private value: T;
  private readonly file: string;

  constructor(file: string, defaults: T) {
    this.file = file;
    this.value = { ...defaults, ...this.read() };
  }

  private read(): Partial<T> {
    try {
      const parsed = JSON.parse(readFileSync(this.file, 'utf8')) as unknown;
      return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? (parsed as Partial<T>) : {};
    } catch {
      return {};
    }
  }

  get(): T {
    return this.value;
  }

  set(change: Partial<T>): T {
    this.value = { ...this.value, ...change };
    mkdirSync(dirname(this.file), { recursive: true });
    const temp = `${this.file}.tmp`;
    writeFileSync(temp, JSON.stringify(this.value, null, 2), { mode: 0o600 });
    renameSync(temp, this.file);
    return this.value;
  }
}
