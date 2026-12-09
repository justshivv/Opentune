package com.opentune.desktop

import com.opentune.data.Http
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.security.PublicKey
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Request

/**
 * Downloads the update [Updates] found and starts it (docs/desktop-updates.md). The file only
 * runs once the release's checksum list is signed with the key built into the app and the
 * file's SHA-256 is the list's entry for its name; otherwise nothing runs and the release page
 * is offered instead.
 */
internal object UpdateInstaller {
    /** Passed to a relaunched AppImage, which then waits for this one to quit instead of handing over to it. */
    const val AFTER_UPDATE = "--after-update"
    private const val MAX_FILE = 1L shl 30
    private val SAFE_NAME = Regex("""[A-Za-z0-9._\-]+""")

    sealed interface Step {
        val version: String?

        data object Idle : Step { override val version: String? = null }
        /** [total] is 0 when the size isn't known. */
        data class Downloading(override val version: String, val done: Long, val total: Long) : Step
        /** Downloaded and checked: [sha256] is the signed list's entry, checked again before it runs. */
        data class Ready(override val version: String, val file: File, val kind: UpdateFiles.Kind, val sha256: String) : Step
        /** The installer is open (a disk image or a package), for the person to finish. */
        data class Opened(override val version: String, val message: String) : Step
        data class Failed(override val version: String, val message: String) : Step
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client by lazy { Http.client.newBuilder().readTimeout(60, TimeUnit.SECONDS).build() }
    private val folder get() = File(appContext.getCacheDir(), "updates")
    private var job: Job? = null

    private val _step = MutableStateFlow<Step>(Step.Idle)
    val step: StateFlow<Step> = _step.asStateFlow()

    private class Problem(message: String) : Exception(message)

    private const val NOT_HERE = "This update isn't available for this system yet."
    private const val UNSIGNED = "This release's files aren't signed for in-app updates, so nothing was installed."

    /**
     * Why this copy can't install an update itself, in one plain line, or null when it can: it
     * needs the key built in, a build for this system, and to be an installed release (a copy
     * run from the source would install a second one beside it).
     */
    fun blocker(
        key: PublicKey? = UpdateFiles.builtInKey,
        machine: UpdateFiles.Machine = UpdateFiles.Machine.current(),
        appPath: String? = System.getProperty("jpackage.app-path"),
    ): String? = when {
        key == null -> "This build can't check update signatures, so it opens the release page."
        UpdateFiles.fileFor("v1.0.0", machine) == null -> "There's no build for this system to update to, so it opens the release page."
        machine.appImage == null && appPath == null -> "This copy wasn't installed from a release, so it opens the release page."
        else -> null
    }

    fun download(found: Updates.Found) {
        if (_step.value is Step.Downloading) return
        _step.value = Step.Downloading(found.version, 0, 0)
        job = scope.launch {
            _step.value = try {
                fetch(found)
            } catch (e: Problem) {
                Step.Failed(found.version, e.message.orEmpty())
            } catch (e: kotlinx.coroutines.CancellationException) {
                clearFolder()
                Step.Idle
            } catch (e: Exception) {
                System.err.println("[updates] download failed: $e")
                Step.Failed(found.version, "The download didn't finish. Check your connection and try again.")
            }
        }
    }

    fun cancel() {
        job?.cancel()
    }

    /** Back to the start, after a failure. */
    fun reset() {
        if (_step.value !is Step.Downloading) _step.value = Step.Idle
    }

    private suspend fun fetch(found: Updates.Found): Step {
        blocker()?.let { throw Problem(it) }
        val key = UpdateFiles.builtInKey ?: throw Problem(blocker().orEmpty())
        val pick = UpdateFiles.pick(found.tag, found.assets, UpdateFiles.Machine.current()) ?: throw Problem(NOT_HERE)
        val name = pick.file.name
        if (!SAFE_NAME.matches(name)) throw Problem(NOT_HERE)
        val sums = bytes(pick.sums ?: throw Problem(NOT_HERE), 1 shl 20) ?: throw Problem(NOT_HERE)
        val sig = bytes(pick.sig ?: throw Problem(UNSIGNED), 4096)?.decodeToString() ?: throw Problem(UNSIGNED)
        if (!UpdateFiles.verify(sums, sig, key)) {
            throw Problem("The release's checksum list isn't signed with NepTune's key, so nothing was installed.")
        }
        val expected = UpdateFiles.parseSums(sums.decodeToString())[name]
            ?: throw Problem("The signed checksum list has no entry for this system's file, so nothing was installed.")

        // One download kept at a time: older ones go.
        clearFolder()
        folder.mkdirs()
        val part = File(folder, "$name.part")
        val digest = MessageDigest.getInstance("SHA-256")
        val request = Request.Builder().url(https(pick.file.url)).build()
        client.newCall(request).execute().use { r ->
            if (r.code == 404) throw Problem(NOT_HERE)
            if (!r.isSuccessful) throw Exception("HTTP ${r.code}")
            val body = r.body ?: throw Exception("No body")
            val total = body.contentLength().takeIf { it > 0 } ?: pick.file.bytes
            if (total > MAX_FILE) throw Problem(NOT_HERE)
            var done = 0L
            var shown = 0L
            body.byteStream().use { input ->
                part.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        kotlin.coroutines.coroutineContext.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        done += n
                        if (done > MAX_FILE) throw Problem(NOT_HERE)
                        out.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        // A step about every half a megabyte, not every read.
                        if (done - shown >= 512 * 1024) {
                            shown = done
                            _step.value = Step.Downloading(found.version, done, total)
                        }
                    }
                }
            }
        }
        val got = digest.digest().joinToString("") { "%02x".format(it) }
        if (got != expected) {
            part.delete()
            throw Problem("The download doesn't match the signed checksum, so it was deleted and nothing was installed.")
        }
        val file = File(folder, name)
        Files.move(part.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        return Step.Ready(found.version, file, pick.kind, expected)
    }

    /** The file at [asset], up to [max] bytes; null when the release doesn't have it. */
    private fun bytes(asset: UpdateFiles.Asset, max: Int): ByteArray? =
        client.newCall(Request.Builder().url(https(asset.url)).build()).execute().use { r ->
            if (r.code == 404) return null
            if (!r.isSuccessful) throw Exception("HTTP ${r.code}")
            val body = r.body ?: return null
            if (body.contentLength() > max) throw Problem(UNSIGNED)
            body.byteStream().use { it.readNBytes(max + 1) }.also { if (it.size > max) throw Problem(UNSIGNED) }
        }

    private fun https(url: String): String {
        if (!url.startsWith("https://")) throw Problem(NOT_HERE)
        return url
    }

    private fun clearFolder() {
        folder.listFiles()?.forEach { it.delete() }
    }

    /** Starts the update that's [Step.Ready]: the installer, the disk image or the package, or the new AppImage. */
    fun install() {
        val ready = _step.value as? Step.Ready ?: return
        scope.launch {
            try {
                // Checked again right before it runs: it sat in a folder since it was downloaded.
                if (UpdateFiles.sha256(ready.file) != ready.sha256) {
                    ready.file.delete()
                    throw Problem("The downloaded file changed since it was checked, so nothing was installed.")
                }
                when (ready.kind) {
                    UpdateFiles.Kind.WINDOWS_SETUP -> {
                        try {
                            start(listOf(ready.file.absolutePath))
                        } catch (e: java.io.IOException) {
                            // An installer that asks for administrator rights can't be started directly
                            // (error 740); Windows' own "open" asks for them.
                            if (e.message?.contains("740") != true) throw e
                            java.awt.Desktop.getDesktop().open(ready.file)
                        }
                        quit()
                    }
                    UpdateFiles.Kind.MAC_DMG -> {
                        start(listOf("open", ready.file.absolutePath))
                        _step.value = Step.Opened(
                            ready.version,
                            "The update opened in Finder. Drag the app into Applications, replacing this one, then open it again.",
                        )
                    }
                    UpdateFiles.Kind.DEB, UpdateFiles.Kind.RPM -> {
                        start(listOf("xdg-open", ready.file.absolutePath))
                        _step.value = Step.Opened(
                            ready.version,
                            "The update opened in your system's software installer. Install it there, then restart NepTune.",
                        )
                    }
                    UpdateFiles.Kind.APPIMAGE -> replaceAppImage(ready)
                }
            } catch (e: Problem) {
                _step.value = Step.Failed(ready.version, e.message.orEmpty())
            } catch (e: Exception) {
                System.err.println("[updates] install failed: $e")
                _step.value = Step.Failed(ready.version, "The update couldn't be started, so nothing was installed.")
            }
        }
    }

    /**
     * Puts the new AppImage where the running one is: written beside it, made runnable, moved over
     * it in one step (the running one carries on from the file it opened), then started.
     */
    private fun replaceAppImage(ready: Step.Ready) {
        val running = System.getenv("APPIMAGE")?.takeIf { it.isNotBlank() } ?: throw Problem(NOT_HERE)
        val target = File(running).toPath().toRealPath()
        val dir = target.parent
        if (!Files.isWritable(dir)) throw Problem("NepTune can't write to $dir, so it can't replace itself there.")
        val temp = dir.resolve(".${target.fileName}.update")
        try {
            Files.copy(ready.file.toPath(), temp, StandardCopyOption.REPLACE_EXISTING)
            if (UpdateFiles.sha256(temp.toFile()) != ready.sha256) throw Problem("The new AppImage didn't copy whole, so nothing was installed.")
            val permissions = runCatching { Files.getPosixFilePermissions(target) }.getOrDefault(emptySet()) +
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)
            Files.setPosixFilePermissions(temp, permissions)
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
        ready.file.delete()
        start(listOf(target.toString(), AFTER_UPDATE)) { env ->
            // The new AppImage sets its own; this one's would point inside the old.
            listOf("APPIMAGE", "APPDIR", "ARGV0", "OWD").forEach(env::remove)
        }
        quit()
    }

    /** Starts [command] directly, not through a shell, detached from this app's output so it outlives it. */
    private fun start(command: List<String>, env: (MutableMap<String, String>) -> Unit = {}) {
        ProcessBuilder(command)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .apply { env(environment()) }
            .start()
    }

    /** Quits so the installer or the new copy can take over; the shutdown hooks save what's open. */
    private fun quit() {
        Thread({ kotlin.system.exitProcess(0) }, "update-quit").start()
    }
}
