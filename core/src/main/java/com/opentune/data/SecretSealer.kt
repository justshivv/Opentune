package com.opentune.data

/**
 * Seals a secret for storage and opens it again. [open] throws when the text
 * can't be opened (no key, a changed key, altered text); callers then forget
 * what they stored rather than keep anything readable.
 */
interface SecretSealer {
    fun seal(plain: String): String
    fun open(sealed: String): String
    /** Drops the key, so nothing it sealed opens again; the next [seal] makes a new one. */
    fun forget()
}
