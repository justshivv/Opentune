package com.opentune.desktop

import java.io.File
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * What an in-app update needs to know, kept apart from the network and the window so it can be
 * tested: which of a release's files is for this computer, the signed checksum list, and the
 * public key built into the app (docs/desktop-updates.md). Nothing downloaded runs unless the
 * list's signature checks out with that key and the file's SHA-256 is the one the list gives.
 */
internal object UpdateFiles {
    private const val DOWNLOADS = "https://github.com/justshivv/Opentune/releases/download"
    /** Where the build puts keys/desktop-update-ed25519.pem, when the repository has it. */
    private const val KEY_RESOURCE = "/update/desktop-update-ed25519.pem"

    /** One file attached to a release; [bytes] is 0 when not known. */
    data class Asset(val name: String, val url: String, val bytes: Long = 0)

    /** How a downloaded file is installed. */
    enum class Kind { WINDOWS_SETUP, MAC_DMG, APPIMAGE, DEB, RPM }

    /** This computer, as far as choosing a file goes. */
    data class Machine(val os: String, val arch: String, val appImage: String?, val hasDpkg: Boolean) {
        companion object {
            fun current() = Machine(
                os = System.getProperty("os.name").orEmpty(),
                arch = System.getProperty("os.arch").orEmpty(),
                appImage = System.getenv("APPIMAGE")?.takeIf { it.isNotBlank() },
                hasDpkg = File("/usr/bin/dpkg").exists(),
            )
        }
    }

    /** The file of release [tag] (like "v1.2.0") for [machine], and how it installs; null when there's no build for it. */
    fun fileFor(tag: String, machine: Machine): Pair<String, Kind>? {
        val os = machine.os.lowercase()
        return when {
            os.startsWith("windows") -> "NepTune-Classic-$tag-windows-x64-setup.exe" to Kind.WINDOWS_SETUP
            os.startsWith("mac") -> {
                val arch = if (machine.arch == "aarch64" || machine.arch == "arm64") "arm64" else "x64"
                "NepTune-Classic-$tag-macos-$arch.dmg" to Kind.MAC_DMG
            }
            os.startsWith("linux") -> when {
                // Releases carry Linux builds for x86_64 only.
                machine.arch != "amd64" && machine.arch != "x86_64" -> null
                machine.appImage != null -> "NepTune-Classic-$tag-linux-x86_64.AppImage" to Kind.APPIMAGE
                machine.hasDpkg -> "NepTune-Classic-$tag-linux-amd64.deb" to Kind.DEB
                else -> "NepTune-Classic-$tag-linux-x86_64.rpm" to Kind.RPM
            }
            else -> null
        }
    }

    /** The checksum list's name, and its signature's. */
    fun sumsName(tag: String) = "NepTune-Classic-$tag-desktop-SHA256SUMS.txt"
    fun sigName(tag: String) = sumsName(tag) + ".sig"

    /** What an update for [machine] takes from a release's [assets]: the file, the list and its signature. */
    data class Pick(val file: Asset, val kind: Kind, val sums: Asset?, val sig: Asset?)

    /** The files an update for [machine] needs from [assets]; null when the release has no file for it. */
    fun pick(tag: String, assets: List<Asset>, machine: Machine): Pick? {
        val (name, kind) = fileFor(tag, machine) ?: return null
        val file = assets.firstOrNull { it.name == name } ?: return null
        return Pick(file, kind, assets.firstOrNull { it.name == sumsName(tag) }, assets.firstOrNull { it.name == sigName(tag) })
    }

    /**
     * A release's files as every release names them, for when only its tag is known (GitHub's
     * API was busy). Whether one is really there shows when it's downloaded.
     */
    fun expectedAssets(tag: String): List<Asset> {
        val names = listOf(
            "NepTune-Classic-$tag-windows-x64-setup.exe",
            "NepTune-Classic-$tag-macos-arm64.dmg",
            "NepTune-Classic-$tag-macos-x64.dmg",
            "NepTune-Classic-$tag-linux-x86_64.AppImage",
            "NepTune-Classic-$tag-linux-amd64.deb",
            "NepTune-Classic-$tag-linux-x86_64.rpm",
            sumsName(tag),
            sigName(tag),
        )
        return names.map { Asset(it, "$DOWNLOADS/$tag/$it") }
    }

    /**
     * A sha256sum list ("<hex>  <name>" a line; a "*" before the name marks binary mode) as
     * name to lower-case hex. Lines that aren't such an entry are passed over.
     */
    fun parseSums(text: String): Map<String, String> {
        val line = Regex("""^([0-9a-fA-F]{64}) [ *](.+)$""")
        return text.lineSequence()
            .mapNotNull { line.find(it.trimEnd('\r'))?.groupValues }
            .associate { (_, hex, name) -> name to hex.lowercase() }
    }

    /** The public key in an X.509 "BEGIN PUBLIC KEY" PEM, or null when it isn't an Ed25519 one. */
    fun readKey(pem: String): PublicKey? = runCatching {
        val body = pem.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("-----") }.joinToString("")
        KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(body)))
    }.getOrNull()

    /** The key built into this app, or null when it was built without one. */
    val builtInKey: PublicKey? by lazy {
        UpdateFiles::class.java.getResourceAsStream(KEY_RESOURCE)?.use { readKey(it.readBytes().decodeToString()) }
    }

    /** Whether [signature] (base64, as the release's .sig file holds it) is [key]'s signature over exactly [sums]. */
    fun verify(sums: ByteArray, signature: String, key: PublicKey?): Boolean {
        if (key == null) return false
        return runCatching {
            val raw = Base64.getDecoder().decode(signature.trim())
            Signature.getInstance("Ed25519").run {
                initVerify(key)
                update(sums)
                verify(raw)
            }
        }.getOrDefault(false)
    }

    /**
     * The SHA-256 the signed list gives for [name], or null when the signature doesn't check
     * out with [key] (or there's no key) or the list has no entry for exactly that name.
     */
    fun expectedHash(sums: ByteArray, signature: String, key: PublicKey?, name: String): String? {
        if (!verify(sums, signature, key)) return null
        return parseSums(sums.decodeToString())[name]
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** A release's notes cut to one short line: the first line that's words, without Markdown's marks. */
    fun shortNotes(body: String, max: Int = 140): String {
        val line = body.lineSequence()
            .map { it.trim().trimStart('#', '-', '*', '>', ' ').replace("**", "").replace("`", "").trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("<!--") }
            .orEmpty()
        return if (line.length <= max) line else line.take(max - 1).trimEnd() + "…"
    }
}
