package com.opentune.desktop

import com.sun.jna.Callback
import com.sun.jna.CallbackReference
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.LongByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * WinRT SMTC bound to our HWND (not to an extra audio player). All calls and close must
 * run on the same MTA thread. ABI slots/IIDs follow Microsoft's Windows.Media and
 * ISystemMediaTransportControlsInterop definitions. Only JNA, already bundled, is needed.
 * https://learn.microsoft.com/windows/win32/api/systemmediatransportcontrolsinterop/
 */
internal class WindowsMediaSession(hwnd: Long, onButton: (Int) -> Unit, onSeek: (Long) -> Unit, onShuffle: (Boolean) -> Unit, onRepeat: (Int) -> Unit) : AutoCloseable {
    private val runtime = Native.load("combase", RuntimeApi::class.java)
	private val shell by lazy {
		Native.load("shlwapi", StreamApi::class.java)
	}

	private val core by lazy {
		Native.load("shcore", StreamInterop::class.java)
	}
    private var initialized = false
    private var controls: Com? = null
    private var updater: Com? = null
	
	private var controls2: Com? = null
	private var timelineProperties: Com? = null
	
    private var handler: EventHandler? = null
    private val extraEvents = mutableListOf<Pair<Int, Pair<Long, EventHandler>>>()
    private var token: Long? = null

    init {
        try {
            checkHr(runtime.RoInitialize(1)) // RO_INIT_MULTITHREADED
            initialized = true
            factory("Windows.Media.SystemMediaTransportControls", "ddb0472d-c911-4a1f-86d9-dc3d71a95f5a").use { interop ->
                controls = interop.objectAt(6, Pointer(hwnd), guid("99fa3ff4-1742-42a6-902e-087d41f965ec"))
            }
            val c = controls!!
            updater = c.objectAt(8)
			controls2 = guid(
				"ea98d2f6-7f3c-4af2-a586-72889808efb1"
			).use { iid ->
				c.objectAt(0, iid)
			}

			timelineProperties = activate(
				"Windows.Media.SystemMediaTransportControlsTimelineProperties"
			)
            c.call(11, 0.toByte()) // IsEnabled: only advertise once a song is selected.
            for (slot in listOf(13, 15, 17, 25, 27)) c.call(slot, 1.toByte())
            handler = EventHandler("SystemMediaTransportControlsButtonPressedEventArgs", "b7f47116-a56f-4dc8-9e11-92031f4a87c2") { args ->
                val button = IntByReference()
                checkHr(function(args, 6).invokeInt(arrayOf(args, button)))
                onButton(button.value)
            }
            val eventToken = LongByReference()
            c.call(32, handler!!.pointer, eventToken)
            token = eventToken.value
            registerEvent(13, "PlaybackPositionChangeRequestedEventArgs", "b4493f88-eb28-4961-9c14-335e44f3e125") { args ->
                val value = LongByReference()
                checkHr(function(args, 6).invokeInt(arrayOf(args, value)))
                onSeek(value.value / 10_000L)
            }
            registerEvent(17, "ShuffleEnabledChangeRequestedEventArgs", "49b593fe-4fd0-4666-a314-c0e01940d302") { args ->
                Memory(1).use { value ->
                    checkHr(function(args, 6).invokeInt(arrayOf(args, value)))
                    onShuffle(value.getByte(0).toInt() != 0)
                }
            }
            registerEvent(19, "AutoRepeatModeChangeRequestedEventArgs", "ea137efa-d852-438e-882b-c990109a78f4") { args ->
                val value = IntByReference()
                checkHr(function(args, 6).invokeInt(arrayOf(args, value)))
                onRepeat(value.value)
            }
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    private fun registerEvent(slot: Int, name: String, iid: String, action: (Pointer) -> Unit) {
        val c = checkNotNull(controls2)
        val delegate = EventHandler(name, iid, action)
        val eventToken = LongByReference()
        try {
            c.call(slot, delegate.pointer, eventToken)
            extraEvents.add((slot + 1) to (eventToken.value to delegate))
        } catch (error: Throwable) {
            delegate.releaseOwner()
            throw error
        }
    }

    fun playbackModes(shuffled: Boolean, repeat: Int) {
        controls2?.call(9, if (shuffled) 1.toByte() else 0.toByte())
        controls2?.call(7, repeat)
    }

    fun metadata(title: String, artist: String, album: String?) {
        val display = updater ?: return
        display.call(16) // ClearAll prevents the previous track's cover/album leaking.
        display.call(7, 1) // MediaPlaybackType.Music
        display.objectAt(12).use { music ->
            string(title) { music.call(7, it) }
            string(artist) { music.call(11, it) }
            music.objectAt(0, guid("00368462-97d3-44b9-b00f-008afcefaf18")).use { music2 ->
                string(album.orEmpty()) { music2.call(7, it) }
            }
        }
        display.call(17) // Update
    }

    /** Give Windows the actual bytes: remote URI references can yield an empty system thumbnail. */
    fun artwork(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val display = updater ?: return
        
        Com(checkNotNull(shell.SHCreateMemStream(bytes, bytes.size))).use { stream ->
            val out = PointerByReference()
            checkHr(core.CreateRandomAccessStreamOverStream(stream.pointer, 0, guid("905a0fe1-bc53-11df-8c49-001e4fc686da"), out))
            Com(out.value).use { random ->
                factory("Windows.Storage.Streams.RandomAccessStreamReference", "857309dc-3fbf-4e7d-986f-ef3b1a07a964").use { streams ->
                    streams.objectAt(8, random.pointer).use { cover -> display.call(11, cover.pointer) }
                }
            }
        }
        display.call(17)
    }

    fun playback(status: Int, enabled: Boolean) {
        controls?.call(7, status)
        controls?.call(11, if (enabled) 1.toByte() else 0.toByte())
    }

	fun timeline(positionMs: Long, durationMs: Long) {
		val controls = controls2 ?: return
		val properties = timelineProperties ?: return

		val duration = durationMs.coerceAtLeast(0L)
		val position = positionMs.coerceIn(0L, duration)

		// Windows TimeSpan utiliza unidades de 100 nanosegundos.
		val endTicks = duration * 10_000L
		val positionTicks = position * 10_000L

		properties.call(7, 0L)              // StartTime
		properties.call(9, endTicks)        // EndTime
		properties.call(11, 0L)             // MinSeekTime
		properties.call(13, endTicks)       // MaxSeekTime
		properties.call(15, positionTicks)  // Position

		controls.call(12, properties.pointer)
	}

    override fun close() {
        controls?.let { c ->
            runCatching { c.call(11, 0.toByte()) }
            token?.let { runCatching { c.call(33, it) } }
        }
        token = null
        extraEvents.asReversed().forEach { (slot, event) ->
            val (eventToken, delegate) = event
            runCatching { controls2?.call(slot, eventToken) }
            delegate.releaseOwner()
        }
        extraEvents.clear()
		timelineProperties?.close()
		timelineProperties = null

		controls2?.close()
		controls2 = null
        updater?.close(); updater = null
        controls?.close(); controls = null
        handler?.releaseOwner(); handler = null
        if (initialized) { runtime.RoUninitialize(); initialized = false }
    }

    private fun factory(name: String, iid: String): Com = string(name) {
		val out = PointerByReference()

		guid(iid).use { nativeGuid ->
			checkHr(
				runtime.RoGetActivationFactory(it, nativeGuid, out)
			)
		}

		Com(checkNotNull(out.value))
	}
	
	private fun activate(name: String): Com = string(name) {
		val out = PointerByReference()

		checkHr(
			runtime.RoActivateInstance(it, out)
		)

		Com(checkNotNull(out.value)).use { instance ->
			guid(
				"5125316a-c3a2-475b-8507-93534dc88f15"
			).use { iid ->
				instance.objectAt(0, iid)
			}
		}
	}

    private fun <T> string(value: String, block: (Pointer?) -> T): T {
        val out = PointerByReference()
        checkHr(runtime.WindowsCreateString(WString(value), value.length, out))
        return try { block(out.value) } finally { runtime.WindowsDeleteString(out.value) }
    }

    internal interface RuntimeApi : StdCallLibrary {
        fun RoInitialize(type: Int): Int
        fun RoUninitialize()
        fun RoGetActivationFactory(name: Pointer?, iid: Pointer, result: PointerByReference): Int
        fun WindowsCreateString(value: WString, length: Int, result: PointerByReference): Int
        fun WindowsDeleteString(value: Pointer?): Int
		fun RoActivateInstance(name: Pointer?, result: PointerByReference): Int
    }
    internal interface StreamApi : StdCallLibrary {
        fun SHCreateMemStream(bytes: ByteArray, size: Int): Pointer?
    }
    internal interface StreamInterop : StdCallLibrary {
        fun CreateRandomAccessStreamOverStream(stream: Pointer, options: Int, iid: Pointer, result: PointerByReference): Int
    }

    private class Com(val pointer: Pointer) : AutoCloseable {
        fun call(slot: Int, vararg args: Any?) {
            checkHr(function(pointer, slot).invokeInt(arrayOf(pointer, *args)))
        }
        fun objectAt(slot: Int, vararg args: Any?): Com {
            val out = PointerByReference()
            call(slot, *args, out)
            return Com(checkNotNull(out.value))
        }
        override fun close() { function(pointer, 2).invokeInt(arrayOf(pointer)) }
    }

    // A WinRT typed event delegate is IUnknown + Invoke. Keep its native memory and
    // callbacks rooted until BOTH our owner and Windows release their COM references.
    private class EventHandler(name: String, iid: String, private val action: (Pointer) -> Unit) {
        private val delegateIids = delegateIids(name, iid)
        private val references = AtomicInteger(1)
        private val table = Memory(4L * Native.POINTER_SIZE)
        val pointer = Memory(Native.POINTER_SIZE.toLong())
        private val query = Query { _, iid, out ->
            val bytes = iid.getByteArray(0, 16)
            if (delegateIids.any { bytes.contentEquals(it) }) {
                out.setPointer(0, pointer); references.incrementAndGet(); 0
            } else { out.setPointer(0, null); 0x80004002.toInt() }
        }
        private val addRef = Ref { _ -> references.incrementAndGet() }
        private val release = Ref { _ -> releaseOwner() }
        private val invoke = Invoke { _, _, args ->
            // Exceptions must never cross a native callback boundary.
            runCatching {
                action(args)
            }.onFailure { System.err.println("OpenTune: SMTC command failed: $it") }
            0
        }
        init {
            listOf<Callback>(query, addRef, release, invoke).forEachIndexed { index, callback ->
                table.setPointer(index.toLong() * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(callback))
            }
            pointer.setPointer(0, table)
            handlers.add(this)
        }
        fun releaseOwner(): Int = references.decrementAndGet().also { if (it == 0) handlers.remove(this) }
    }

    internal fun interface Query : StdCallLibrary.StdCallCallback { fun invoke(self: Pointer, iid: Pointer, out: Pointer): Int }
    internal fun interface Ref : StdCallLibrary.StdCallCallback { fun invoke(self: Pointer): Int }
    internal fun interface Invoke : StdCallLibrary.StdCallCallback { fun invoke(self: Pointer, sender: Pointer, args: Pointer): Int }

    companion object {
        private val handlers = ConcurrentHashMap.newKeySet<EventHandler>()
        private fun checkHr(result: Int) { check(result >= 0) { "WinRT HRESULT 0x${result.toUInt().toString(16)}" } }
        private fun function(pointer: Pointer, slot: Int): Function = Function.getFunction(
            pointer.getPointer(0).getPointer(slot.toLong() * Native.POINTER_SIZE), Function.ALT_CONVENTION,
        )
        private fun guid(value: String): Memory {
            val id = UUID.fromString(value)
            val bytes = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
                .putInt((id.mostSignificantBits ushr 32).toInt())
                .putShort((id.mostSignificantBits ushr 16).toShort()).putShort(id.mostSignificantBits.toShort())
                .order(ByteOrder.BIG_ENDIAN).putLong(id.leastSignificantBits).array()
            return Memory(16).apply { write(0, bytes, 0, 16) }
        }
        // WinRT parameterized IID algorithm (UUID v5), for TypedEventHandler<SMTC, ButtonArgs>.
        private fun delegateIids(name: String, iid: String): List<ByteArray> {
            val signature = "pinterface({9de1c534-6ae1-11e0-84e1-18a905bcc53f};" +
                "rc(Windows.Media.SystemMediaTransportControls;{99fa3ff4-1742-42a6-902e-087d41f965ec});" +
                "rc(Windows.Media.$name;{$iid}))"
            val namespace = UUID.fromString("11f47ad5-7b73-42c0-abae-878b1e16adee")
            val hash = MessageDigest.getInstance("SHA-1").digest(
                ByteBuffer.allocate(16).putLong(namespace.mostSignificantBits).putLong(namespace.leastSignificantBits).array() + signature.toByteArray(Charsets.UTF_8),
            ).copyOf(16)
            hash[6] = ((hash[6].toInt() and 15) or 0x50).toByte()
            hash[8] = ((hash[8].toInt() and 63) or 0x80).toByte()
            val b = ByteBuffer.wrap(hash)
            return listOf("00000000-0000-0000-c000-000000000046", "94ea2b94-e9cc-49e0-c0ff-ee64ca8f5b90", UUID(b.long, b.long).toString())
                .map { guid(it).use { memory -> memory.getByteArray(0, 16) } }
        }
    }
}
