package com.elewashy.nexa.feature.update.presentation

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.elewashy.nexa.R
import com.elewashy.nexa.core.format.LocalizedFormatters
import com.elewashy.nexa.feature.update.presentation.UpdateViewModel.State
import com.elewashy.nexa.feature.update.presentation.components.ChangelogList
import com.elewashy.nexa.ui.adaptive.rememberAdaptiveLayoutInfo
import com.elewashy.nexa.ui.components.common.AppSnackbarHost
import com.elewashy.nexa.ui.icons.ArrowBack
import com.elewashy.nexa.ui.icons.Close
import com.elewashy.nexa.ui.icons.FileDownload
import com.elewashy.nexa.ui.icons.InstallMobile
import com.elewashy.nexa.ui.icons.Refresh
import java.io.File
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun UpdateScreen(
    assetName: String?,
    viewModel: UpdateViewModel,
    onBackClick: () -> Unit,
) {
    androidx.compose.runtime.LaunchedEffect(viewModel, assetName) { viewModel.load(assetName) }
    val context = LocalContext.current
    val adaptiveInfo = rememberAdaptiveLayoutInfo()
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val snackbarHostState = remember { SnackbarHostState() }
    val messageScope = rememberCoroutineScope()
    val showMessage: (String, SnackbarDuration) -> Unit = { message, duration ->
        messageScope.launch { snackbarHostState.showSnackbar(message, duration = duration) }
    }

    var backPressedOnce by remember { mutableStateOf(false) }
    val pressBackAgainMsg = stringResource(R.string.press_back_again_to_cancel_update)

    // Only an update in progress needs a confirming second Back; otherwise the navigation host
    // owns Back, including its predictive back preview.
    BackHandler(enabled = viewModel.state == State.DOWNLOADING || viewModel.state == State.CAN_INSTALL) {
        if (backPressedOnce) {
            viewModel.cancelUpdate()
            onBackClick()
        } else {
            backPressedOnce = true
            showMessage(pressBackAgainMsg, SnackbarDuration.Short)
        }
    }

    val buttonConfig = when (viewModel.state) {
        State.CAN_DOWNLOAD -> Triple(
            { viewModel.downloadUpdate() },
            R.string.download,
            FileDownload
        )
        State.DOWNLOADING -> Triple(
            {
                viewModel.cancelUpdate()
                onBackClick()
            },
            R.string.cancel,
            Close
        )
        State.CAN_INSTALL -> Triple(
            {
                val apkFile = viewModel.getDownloadedApkFile()
                if (apkFile != null) {
                    installApk(context, apkFile, showMessage)
                }
            },
            R.string.install_update,
            InstallMobile
        )
        State.FAILED -> Triple(
            { viewModel.retryDownload() },
            R.string.retry,
            Refresh
        )
    }

    Scaffold(
        topBar = {
            MediumFlexibleTopAppBar(
                title = {
                    Column {
                        Text(stringResource(viewModel.state.title))
                        viewModel.releaseInfo?.let { release ->
                            val target = if (release.targetPackage.endsWith(".prerelease"))
                                R.string.prerelease_install_separately else R.string.prerelease_install_over_main
                            Text("${release.version} · ${stringResource(target)}", style = MaterialTheme.typography.bodySmall)
                        }

                        if (viewModel.state == State.DOWNLOADING) {
                            val pct = (viewModel.downloadProgress * 100).toInt()
                            Text(
                                text = LocalizedFormatters.updateProgress(
                                    context,
                                    viewModel.downloadedSize,
                                    viewModel.totalSize,
                                    pct
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.outline
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = {
                        if (viewModel.state == State.DOWNLOADING || viewModel.state == State.CAN_INSTALL) {
                            if (backPressedOnce) {
                                viewModel.cancelUpdate()
                                onBackClick()
                            } else {
                                backPressedOnce = true
                                showMessage(pressBackAgainMsg, SnackbarDuration.Short)
                            }
                        } else {
                            onBackClick()
                        }
                    }) {
                        Icon(
                            imageVector = ArrowBack,
                            contentDescription = stringResource(R.string.back),
                        )
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
        snackbarHost = { AppSnackbarHost(snackbarHostState) },
        bottomBar = {
            Surface(modifier = Modifier.navigationBarsPadding()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = adaptiveInfo.horizontalPadding, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    val (onClick, textRes, icon) = buttonConfig
                    FilledTonalButton(
                        modifier = Modifier
                            .widthIn(max = adaptiveInfo.listMaxWidth)
                            .fillMaxWidth()
                            .height(56.dp),
                        onClick = onClick,
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Icon(icon, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(textRes))
                    }
                }
            }
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues),
        ) {
            if (viewModel.state == State.DOWNLOADING) {
                val animatedProgress by animateFloatAsState(
                    targetValue = viewModel.downloadProgress,
                    animationSpec = tween(),
                    label = "updateProgress"
                )
                LinearWavyProgressIndicator(
                    progress = { animatedProgress },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (viewModel.state == State.FAILED) {
                viewModel.errorMessage?.let { errorMessage ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }

            ChangelogList(
                state = viewModel.changelogsState,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

private fun installApk(
    context: Context,
    apkFile: File,
    showMessage: (String, SnackbarDuration) -> Unit,
) {
    if (!context.packageManager.canRequestPackageInstalls()) {
        try {
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                "package:${context.packageName}".toUri()
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(settingsIntent)
            showMessage(
                context.getString(R.string.enable_unknown_apps_install),
                SnackbarDuration.Long,
            )
        } catch (e: Exception) {
            showMessage(
                context.getString(R.string.cannot_open_install_settings, e.message.orEmpty()),
                SnackbarDuration.Long,
            )
        }
        return
    }

    try {
        val fileUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.provider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(fileUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
    } catch (e: Exception) {
        showMessage(
            context.getString(R.string.install_failed, e.message.orEmpty()),
            SnackbarDuration.Long,
        )
    }
}
