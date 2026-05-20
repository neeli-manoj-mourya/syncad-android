package com.example.syncad

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.syncad.presentation.MainUiState
import com.example.syncad.presentation.MainViewModel
import com.example.syncad.presentation.SyncIndicatorState
import com.example.syncad.ui.theme.PlayerBackground
import com.example.syncad.ui.theme.PlayerMutedText
import com.example.syncad.ui.theme.SyncADTheme
import com.example.syncad.ui.theme.SyncConnected
import com.example.syncad.ui.theme.SyncError
import com.example.syncad.ui.theme.SyncPreparing
import kotlin.math.roundToLong

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels {
        MainViewModel.factory(applicationContext)
    }

    override fun onStart() {
        super.onStart()
        viewModel.onAppForegrounded()
    }

    override fun onStop() {
        if (!isChangingConfigurations) {
            viewModel.onAppBackgrounded()
        }
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            SyncADTheme {
                val uiState by viewModel.uiState.collectAsState()

                PermissionGate(
                    onPermissionResult = viewModel::onMicrophonePermissionResult
                )

                MainScreen(
                    uiState = uiState,
                    onDownloadAssets = viewModel::downloadAssets,
                    onPlayPause = viewModel::onPlayPausePressed,
                    onSync = viewModel::onSyncPressed,
                    onSeekTo = viewModel::seekTo
                )
            }
        }
    }
}

@Composable
private fun PermissionGate(onPermissionResult: (Boolean) -> Unit) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = onPermissionResult
    )

    LaunchedEffect(Unit) {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (granted) {
            onPermissionResult(true)
        } else {
            launcher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
}

@Composable
private fun MainScreen(
    uiState: MainUiState,
    onDownloadAssets: () -> Unit,
    onPlayPause: () -> Unit,
    onSync: () -> Unit,
    onSeekTo: (Long) -> Unit
) {
    var hasRequestedAssets by rememberSaveable { mutableStateOf(false) }
    var isUserSeeking by rememberSaveable { mutableStateOf(false) }
    var userSeekFraction by rememberSaveable { mutableFloatStateOf(0f) }

    LaunchedEffect(uiState.isMicPermissionGranted, uiState.isAssetReady, uiState.isDownloadingAssets) {
        if (!uiState.isMicPermissionGranted) {
            hasRequestedAssets = false
            return@LaunchedEffect
        }

        if (!uiState.isAssetReady && !uiState.isDownloadingAssets && !hasRequestedAssets) {
            hasRequestedAssets = true
            onDownloadAssets()
        }
    }

    val durationMs = uiState.totalDurationMs.coerceAtLeast(0L)
    val realFraction = remember(uiState.currentMovieTimestampMs, durationMs) {
        timelineFraction(uiState.currentMovieTimestampMs, durationMs)
    }

    LaunchedEffect(realFraction, isUserSeeking) {
        if (!isUserSeeking) {
            userSeekFraction = realFraction
        }
    }

    val animatedFraction by animateFloatAsState(
        targetValue = if (isUserSeeking) userSeekFraction else realFraction,
        animationSpec = tween(durationMillis = 180, easing = LinearEasing),
        label = "syncedMovieTimeline"
    )

    val sliderFraction = if (isUserSeeking) userSeekFraction else animatedFraction
    val displayedPositionMs = if (durationMs > 0L) {
        (sliderFraction * durationMs).roundToLong().coerceIn(0L, durationMs)
    } else {
        0L
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(PlayerBackground)
            .padding(horizontal = 24.dp, vertical = 32.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            SyncStatusChip(
                text = uiState.syncIndicatorText,
                state = uiState.syncIndicatorState
            )

            Spacer(modifier = Modifier.weight(1f))

            Button(
                onClick = onPlayPause,
                enabled = uiState.canPlay || uiState.isPlaying,
                modifier = Modifier.size(120.dp),
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color.White,
                    contentColor = Color.Black,
                    disabledContainerColor = Color.White.copy(alpha = 0.18f),
                    disabledContentColor = Color.White.copy(alpha = 0.5f)
                )
            ) {
                Text(
                    text = when {
                        uiState.isPlaybackLoading -> "…"
                        uiState.isPlaying -> "❚❚"
                        else -> "▶"
                    },
                    fontSize = 34.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Spacer(modifier = Modifier.height(18.dp))

            Button(
                onClick = onSync,
                enabled = uiState.canSync && !uiState.isAwaitingSyncResult,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color.White.copy(alpha = 0.12f),
                    contentColor = Color.White,
                    disabledContainerColor = Color.White.copy(alpha = 0.08f),
                    disabledContentColor = Color.White.copy(alpha = 0.4f)
                )
            ) {
                Text(
                    text = if (uiState.isAwaitingSyncResult) "SYNCING" else "SYNC",
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.sp
                )
            }

            Spacer(modifier = Modifier.height(28.dp))

            Slider(
                value = sliderFraction,
                onValueChange = { fraction ->
                    if (durationMs <= 0L || !uiState.canSeek) return@Slider
                    isUserSeeking = true
                    userSeekFraction = fraction.coerceIn(0f, 1f)
                },
                onValueChangeFinished = {
                    if (durationMs <= 0L || !uiState.canSeek) {
                        isUserSeeking = false
                        return@Slider
                    }

                    val targetMs = (userSeekFraction * durationMs)
                        .roundToLong()
                        .coerceIn(0L, durationMs)
                    isUserSeeking = false
                    onSeekTo(targetMs)
                },
                enabled = uiState.canSeek,
                modifier = Modifier.fillMaxWidth(),
                colors = SliderDefaults.colors(
                    thumbColor = Color.White,
                    activeTrackColor = Color.White,
                    inactiveTrackColor = Color.White.copy(alpha = 0.24f),
                    disabledThumbColor = Color.White.copy(alpha = 0.35f),
                    disabledActiveTrackColor = Color.White.copy(alpha = 0.24f),
                    disabledInactiveTrackColor = Color.White.copy(alpha = 0.12f)
                )
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = displayedPositionMs.toPlayerTimestamp(),
                    style = MaterialTheme.typography.bodyLarge,
                    color = Color.White
                )
                Text(
                    text = uiState.totalDurationText,
                    style = MaterialTheme.typography.bodyLarge,
                    color = PlayerMutedText
                )
            }

            Spacer(modifier = Modifier.weight(1f))

            Text(
                text = uiState.currentSubtitleText,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
                minLines = 2,
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Medium,
                color = Color.White
            )
        }
    }
}

@Composable
private fun SyncStatusChip(
    text: String,
    state: SyncIndicatorState
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .background(syncIndicatorColor(state), CircleShape)
        )
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            color = PlayerMutedText
        )
    }
}

private fun syncIndicatorColor(state: SyncIndicatorState): Color = when (state) {
    SyncIndicatorState.SYNCED -> SyncConnected
    SyncIndicatorState.ERROR -> SyncError
    SyncIndicatorState.PAUSED,
    SyncIndicatorState.PREPARING,
    SyncIndicatorState.LISTENING -> SyncPreparing
}

private fun timelineFraction(positionMs: Long, durationMs: Long): Float {
    if (durationMs <= 0L) return 0f
    return (positionMs.coerceIn(0L, durationMs).toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
}

private fun Long.toPlayerTimestamp(): String {
    val totalSeconds = (this / 1000).coerceAtLeast(0)
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, seconds)
    } else {
        "%02d:%02d".format(minutes, seconds)
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun MainScreenPreview() {
    SyncADTheme {
        MainScreen(
            uiState = MainUiState(
                isMicPermissionGranted = true,
                isAssetReady = true,
                isIndexReady = true,
                canPlay = true,
                canSync = true,
                isPlaying = true,
                currentMovieTimestampMs = 185_000L,
                totalDurationMs = 5_400_000L,
                totalDurationText = "1:30:00",
                currentSubtitleText = "This is a sample subtitle line for the theatre-friendly preview.",
                syncIndicatorState = SyncIndicatorState.SYNCED,
                syncIndicatorText = "Synced"
            ),
            onDownloadAssets = {},
            onPlayPause = {},
            onSync = {},
            onSeekTo = {}
        )
    }
}