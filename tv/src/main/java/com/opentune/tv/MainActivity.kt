package com.opentune.tv

import android.app.SearchManager
import android.content.Intent
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.viewmodel.compose.viewModel
import com.opentune.data.connect.Connect
import com.opentune.data.remote.PairedPhones
import com.opentune.data.remote.PrefsStorage
import com.opentune.data.remote.RemoteMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import androidx.lifecycle.lifecycleScope

class MainActivity : ComponentActivity() {
    /** What was asked of the TV's voice search ("play … on NepTune"), until Search picks it up. */
    private val voice = MutableStateFlow<String?>(null)
    private lateinit var remote: TvRemote
    private var remoteHook: ((RemoteMessage) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        com.opentune.data.AppInUse.started.value = true
        super.onCreate(savedInstanceState)
        voice.value = spokenQuery(intent)
        // Paired phones find this TV and control it for as long as OpenTune is open here.
        remote = TvRemote(this, PairedPhones(PrefsStorage(this, "remote_phones")))
        remote.start()
        // Keys and text a phone sends through Connect, when it isn't on this TV's Wi-Fi.
        val hook: (RemoteMessage) -> Unit = { message -> remote.deliver(message) }
        remoteHook = hook
        Connect.remoteInput = hook
        setContent { TvTheme { TvRoot(viewModel(), voice, remote); TvUnsealedQuestion() } }
        // One of the person's own add-ons came here from another of their devices: said, so one nobody here added is noticed.
        lifecycleScope.launch {
            Connect.addonArrivals.collect { a ->
                val text = if (a.from != null) com.opentune.i18n.Tr.f("New audio add-on from {0}: {1}", a.from, a.name)
                else com.opentune.i18n.Tr.f("New audio add-on: {0}", a.name)
                android.widget.Toast.makeText(this@MainActivity, text, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Leaving NepTune for the TV's home or another app pauses the music, when asked to (#137). */
    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && com.opentune.data.settings.AppSettings.playback.value.pauseWhenLeaving) {
            androidx.lifecycle.ViewModelProvider(this)[TvPlayer::class.java].pause()
        }
    }

    override fun onDestroy() {
        if (Connect.remoteInput === remoteHook) Connect.remoteInput = null
        remote.stop()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        spokenQuery(intent)?.let { voice.value = it }
    }

    private fun spokenQuery(intent: Intent?): String? =
        intent?.takeIf { it.action == MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH }
            ?.getStringExtra(SearchManager.QUERY)?.trim()?.takeIf { it.isNotEmpty() }
}
