package com.elewashy.nexa

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.elewashy.nexa.core.display.RefreshRateManager
import com.elewashy.nexa.core.storage.AppPreferences
import com.elewashy.nexa.feature.media.presentation.MediaDownloadSheetHost
import com.elewashy.nexa.feature.media.presentation.MediaDownloadViewModel
import com.elewashy.nexa.ui.common.observeWindowPolicies
import com.elewashy.nexa.ui.permissions.DownloadPermissionRationale
import com.elewashy.nexa.ui.permissions.rememberDownloadPermissionGate
import com.elewashy.nexa.ui.theme.NexaTheme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/** Translucent overlay activity handling external `ACTION_SEND` text links. */
@AndroidEntryPoint
class ShareActivity : AppCompatActivity() {

    private val viewModel: MediaDownloadViewModel by viewModels()

    @Inject lateinit var appPreferences: AppPreferences
    @Inject lateinit var refreshRateManager: RefreshRateManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val sharedText = intent
            ?.takeIf { it.action == Intent.ACTION_SEND && it.type == "text/plain" }
            ?.getStringExtra(Intent.EXTRA_TEXT)
        observeWindowPolicies(appPreferences, refreshRateManager)

        setContent {
            NexaTheme {
                ShareOverlay(
                    viewModel = viewModel,
                    sharedText = sharedText,
                    onClose = ::finishCleanly,
                )
            }
        }
    }

    private fun finishCleanly() {
        finish()
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            overridePendingTransition(0, 0)
        }
    }
}

@Composable
private fun ShareOverlay(
    viewModel: MediaDownloadViewModel,
    sharedText: String?,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val downloadPermissionGate = rememberDownloadPermissionGate(
        onStorageDenied = { message -> Toast.makeText(context, message, Toast.LENGTH_LONG).show() },
    )

    Box(modifier = Modifier.fillMaxSize()) {
        DownloadPermissionRationale(downloadPermissionGate)
        MediaDownloadSheetHost(
            url = sharedText,
            viewModel = viewModel,
            downloadPermissionGate = downloadPermissionGate,
            // Toast, not a Snackbar: this translucent window closes immediately.
            onMessage = { message -> Toast.makeText(context, message, Toast.LENGTH_LONG).show() },
            onClose = onClose,
        )
    }
}
