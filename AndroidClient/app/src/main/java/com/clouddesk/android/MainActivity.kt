package com.clouddesk.android

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import com.clouddesk.android.ui.AppViewModel
import com.clouddesk.android.ui.CloudDeskApp
import com.clouddesk.android.ui.CloudDeskTheme

class MainActivity : ComponentActivity() {

    private val viewModel: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleShareIntent(intent)
        setContent {
            CloudDeskTheme {
                CloudDeskApp(viewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    override fun onStop() {
        super.onStop()
        // Stop the PC encoding video nobody is watching (video_pause).
        viewModel.setBackgrounded(true)
    }

    override fun onStart() {
        super.onStart()
        viewModel.setBackgrounded(false)
    }

    /**
     * Share menu (ACTION_SEND / ACTION_SEND_MULTIPLE): queue the URIs for upload to
     * "transfers/From phone". If no session is connected yet they stay queued and
     * the UI prompts the user to connect - we do not silently start a session,
     * because connecting needs the host user's approval.
     */
    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        val uris: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(parcelableUri(intent))
            Intent.ACTION_SEND_MULTIPLE -> parcelableUriList(intent)
            else -> emptyList()
        }
        if (uris.isNotEmpty()) viewModel.queueShared(uris)
    }

    @Suppress("DEPRECATION")
    private fun parcelableUri(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
        }

    @Suppress("DEPRECATION", "UNCHECKED_CAST")
    private fun parcelableUriList(intent: Intent): List<Uri> =
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                ?.filterNotNull() ?: emptyList()
        } else {
            (intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM) ?: emptyList())
                .filterNotNull()
        }
}
