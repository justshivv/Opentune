// Whether the app is on screen, as the shared tips code waits for it. The phone app tracks
// this in core's PlayerConnection.kt, which the desktop does not compile; the desktop's
// window is there whenever the code runs, so there is nothing to wait for.
package com.opentune.playback

object AppOnScreen {
    suspend fun awaitShown() = Unit
}
