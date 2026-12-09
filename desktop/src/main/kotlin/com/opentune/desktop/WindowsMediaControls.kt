package com.opentune.desktop

import com.opentune.data.model.Song
import com.opentune.data.Http
import javax.swing.SwingUtilities
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okhttp3.Request
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext

/** Runs for the lifetime of MediaControls, including while hidden in the tray. */
internal object WindowsMediaControls {
    suspend fun run(hwnd: Long, onStarted: () -> Unit) {
        if (!WindowsFrame.isWindows) return
        // Called on MediaControls' dedicated COM thread.
                    WindowsMediaSession(hwnd, onButton = { button ->
                        SwingUtilities.invokeLater {
                            when (button) {
                                0 -> Player.play()
                                1 -> Player.pause()
                                2 -> Player.pause()
                                6 -> Player.next()
                                7 -> Player.previous()
                            }
                        }
                    }, onSeek = { ms ->
                        SwingUtilities.invokeLater {
                            val duration = Player.durationMs()
                            if (Player.current != null && duration > 0L) {
                                Player.seekTo(ms.coerceIn(0L, duration))
                            }
                        }
                    }, onShuffle = { enabled ->
                        SwingUtilities.invokeLater { Player.setShuffle(enabled) }
                    }, onRepeat = { mode ->
                        SwingUtilities.invokeLater {
                            when (mode) {
                                0 -> Player.setRepeat(Player.Repeat.OFF)
                                1 -> Player.setRepeat(Player.Repeat.ONE)
                                2 -> Player.setRepeat(Player.Repeat.ALL)
                            }
                        }
                    }).use { session ->
                      onStarted()
                      coroutineScope {
						  
					    launch {
							trackTimeline(session)
                        }
                        launch {
                            combine(Player.shuffled, Player.repeat) { shuffled, repeat ->
                                shuffled to when (repeat) {
                                    Player.Repeat.OFF -> 0
                                    Player.Repeat.ONE -> 1
                                    Player.Repeat.ALL -> 2
                                }
                            }.distinctUntilChanged().collect { (shuffled, repeat) ->
                                session.playbackModes(shuffled, repeat)
                            }
						}
                        var previousSong: Song? = null
                        var coverJob: Job? = null
						
						var previousStatus: Int? = null
						var previousHasSong: Boolean? = null
						var lastCoverUrl: String? = null
						var lastCoverBytes: ByteArray? = null
                        combine(Player.queue, Player.index, Player.playing, Player.loading) { queue, index, playing, loading ->
                            MediaState(queue.getOrNull(index), playing, loading)
                        }.distinctUntilChanged().collect { state ->
                            if (state.song != previousSong) {
                                coverJob?.cancel()
                                state.song?.let { song ->
                                    session.metadata(song.title, song.artist, song.albumName)
                                    coverJob = launch {
                                        try {
                                            val url = song.thumbnailUrl
											val bytes = if (
												url != null &&
												url == lastCoverUrl &&
												lastCoverBytes != null
											) {
												lastCoverBytes
											} else {
												withContext(Dispatchers.IO) {
													cover(url)
												}
											}

											lastCoverUrl = url
											lastCoverBytes = bytes

											bytes?.let(session::artwork)
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (error: Exception) {
                                            System.err.println("OpenTune: SMTC cover unavailable: $error")
                                        }
                                    }
                                }
                                previousSong = state.song
                            }
                            val status = state.windowsStatus
							val hasSong = state.song != null

							if (status != previousStatus || hasSong != previousHasSong) {
								session.playback(status, hasSong)

								previousStatus = status
								previousHasSong = hasSong
							}
                        }
                      }
                    }
    }

    private val coverClient by lazy { Http.client.newBuilder().callTimeout(8, TimeUnit.SECONDS).build() }
	
	private suspend fun trackTimeline( session: WindowsMediaSession) {
		combine(
			Player.queue,
			Player.index,
			Player.playing,
			Player.durationOf
		) { queue, index, playing, durationOf ->

			val song = queue.getOrNull(index)

			val duration = if (song != null) {
				durationOf
					.takeIf { it.first == song.videoId }
					?.second ?: 0L
			} else {
				0L
			}

			TimelineState(
				songId = song?.videoId,
				playing = playing,

				duration = duration
			)
		}.combine(Player.seekRevision) { state, revision -> state to revision }
        .distinctUntilChanged().collectLatest { (state, _) ->

			if (state.songId == null) {
				session.timeline(0L, 0L)
				return@collectLatest
			}

			if (state.duration <= 0L) {
				session.timeline(0L, 0L)
				return@collectLatest
			}

			do {
				session.timeline(
					Player.positionMs(),
					state.duration
				)

				if (!state.playing) {
                    // The decoder may apply a seek asynchronously; refresh once after the request.
                    delay(250L)
                    session.timeline(Player.positionMs(), state.duration)
                    break
                }

				delay(1_000L)

			} while (currentCoroutineContext().isActive)
		}
	}
	
    private fun cover(url: String?): ByteArray? {
        if (url?.startsWith("https://") != true) return null
        return coverClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) return null
            val limit = 4 * 1024 * 1024
            val bytes = response.body.byteStream().readNBytes(limit + 1)
            bytes.takeIf { it.isNotEmpty() && it.size <= limit }
        }
    }

    internal data class MediaState(val song: Song?, val playing: Boolean, val loading: Boolean) {
        val windowsStatus: Int get() = when {
            song == null -> 0 // Closed
            playing -> 3
            loading -> 1 // Changing
            else -> 4 // Paused
        }
    }
	
	private data class TimelineState(
		val songId: String?,
		val playing: Boolean,
		val duration: Long
	)
}
