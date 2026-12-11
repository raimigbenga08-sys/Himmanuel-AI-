package com.example.ui.preview

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.example.R
import com.example.data.LocalMediaStore
import com.example.data.ProjectRepository
import com.example.model.AspectRatioPreset
import com.example.model.ProjectStatus
import com.example.model.VideoProject
import com.example.ui.studio.formatDurationMmSs
import kotlinx.coroutines.launch

private val SOCIAL_PLATFORMS = listOf(
    "Instagram Reels",
    "TikTok",
    "YouTube Shorts",
    "LinkedIn",
    "X (Twitter)"
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun VideoPreviewScreen(
    projectId: String,
    currentUserId: String,
    repository: ProjectRepository,
    mediaStore: LocalMediaStore,
    onMarkPosted: (projectId: String, platform: String) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)

    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var project by remember { mutableStateOf<VideoProject?>(null) }
    var isLoading by remember { mutableStateOf(true) }
    var isSavingToGallery by remember { mutableStateOf(false) }
    var showPlatformDialog by remember { mutableStateOf(false) }

    val savedGalleryMsg = stringResource(R.string.msg_saved_gallery)
    val copiedMsg = stringResource(R.string.msg_caption_copied)
    val postedMsg = stringResource(R.string.msg_marked_posted)

    LaunchedEffect(projectId) {
        isLoading = true
        val res = repository.getProject(currentUserId, projectId)
        project = res.getOrNull()
        isLoading = false
    }

    val videoFile = remember(projectId) { mediaStore.videoOutputFile(projectId) }
    val exoPlayer = remember(projectId) {
        ExoPlayer.Builder(context).build().apply {
            if (videoFile.exists()) {
                setMediaItem(MediaItem.fromUri(Uri.fromFile(videoFile)))
                prepare()
                playWhenReady = true
            }
        }
    }

    DisposableEffect(exoPlayer) {
        onDispose {
            exoPlayer.release()
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = project?.title?.ifBlank { stringResource(R.string.preview_title) }
                            ?: stringResource(R.string.preview_title),
                        maxLines = 1
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("preview_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                modifier = Modifier.statusBarsPadding()
            )
        }
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .navigationBarsPadding()
        ) {
            if (isLoading) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else {
                val proj = project
                val ratio = proj?.aspectRatioPreset() ?: AspectRatioPreset.PORTRAIT_9_16
                val playerRatio = when (ratio) {
                    AspectRatioPreset.PORTRAIT_9_16 -> 9f / 16f
                    AspectRatioPreset.LANDSCAPE_16_9 -> 16f / 9f
                    AspectRatioPreset.SQUARE_1_1 -> 1f
                }

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .widthIn(max = 760.dp)
                        .align(Alignment.TopCenter)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    // Media3 ExoPlayer Box
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.large)
                            .background(MaterialTheme.colorScheme.surfaceContainerLowest),
                        contentAlignment = Alignment.Center
                    ) {
                        if (videoFile.exists()) {
                            AndroidView(
                                factory = { ctx ->
                                    PlayerView(ctx).apply {
                                        player = exoPlayer
                                        useController = true
                                    }
                                },
                                modifier = Modifier
                                    .widthIn(max = 360.dp)
                                    .fillMaxWidth()
                                    .aspectRatio(playerRatio)
                            )
                        } else {
                            Text(
                                text = "Rendered MP4 not found on this device. Open the Storyboard to re-render.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(24.dp)
                            )
                        }
                    }

                    // Duration & Export Actions
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    isSavingToGallery = true
                                    val res = mediaStore.exportVideoToGallery(
                                        projectId = projectId,
                                        title = proj?.title ?: "ReelCraft_Video"
                                    )
                                    isSavingToGallery = false
                                    if (res.isSuccess) {
                                        snackbarHostState.showSnackbar(savedGalleryMsg)
                                    } else {
                                        snackbarHostState.showSnackbar(
                                            res.exceptionOrNull()?.localizedMessage ?: "Export failed."
                                        )
                                    }
                                }
                            },
                            enabled = !isSavingToGallery && videoFile.exists(),
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp)
                                .testTag("save_gallery_button")
                        ) {
                            if (isSavingToGallery) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.action_save_gallery))
                        }

                        Button(
                            onClick = {
                                val uri = mediaStore.getShareableVideoUri(projectId)
                                if (uri != null) {
                                    val captionText = buildString {
                                        append(proj?.socialCaption.orEmpty())
                                        val tags = proj?.hashtags.orEmpty().joinToString(" ")
                                        if (tags.isNotBlank()) {
                                            if (isNotEmpty()) append("\n\n")
                                            append(tags)
                                        }
                                    }
                                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                        type = "video/mp4"
                                        putExtra(Intent.EXTRA_STREAM, uri)
                                        if (captionText.isNotBlank()) {
                                            putExtra(Intent.EXTRA_TEXT, captionText)
                                        }
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    context.startActivity(
                                        Intent.createChooser(shareIntent, "Post video to social media")
                                    )
                                }
                            },
                            enabled = videoFile.exists(),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp)
                                .testTag("share_social_button")
                        ) {
                            Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.action_share_social),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    // Mark as Posted Card
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        shape = MaterialTheme.shapes.large
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (proj?.projectStatus() == ProjectStatus.POSTED) {
                                        "Posted on ${proj.postedPlatform ?: "Socials"}"
                                    } else {
                                        "Weekly Social Drop Tracker"
                                    },
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(
                                    text = "${formatDurationMmSs((proj?.durationSeconds ?: 60L).toInt())} • ${ratio.label} • Free & Watermark-Free",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            OutlinedButton(
                                onClick = { showPlatformDialog = true },
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("mark_posted_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.CheckCircle,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.secondary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.action_mark_posted))
                            }
                        }
                    }

                    // Copyable Caption & Hashtags Card
                    if (proj != null) {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            shape = MaterialTheme.shapes.large
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = stringResource(R.string.social_pack_title),
                                        style = MaterialTheme.typography.titleMedium
                                    )
                                    TextButton(
                                        onClick = {
                                            val fullCopy = buildString {
                                                append(proj.socialCaption)
                                                if (proj.hashtags.isNotEmpty()) {
                                                    append("\n\n")
                                                    append(proj.hashtags.joinToString(" "))
                                                }
                                            }
                                            clipboard.setText(AnnotatedString(fullCopy))
                                            scope.launch { snackbarHostState.showSnackbar(copiedMsg) }
                                        },
                                        modifier = Modifier.testTag("copy_caption_button")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.ContentCopy,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(stringResource(R.string.action_copy_caption))
                                    }
                                }
                                Text(
                                    text = proj.socialCaption,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                if (proj.hashtags.isNotEmpty()) {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        proj.hashtags.forEach { tag ->
                                            Surface(
                                                color = MaterialTheme.colorScheme.surfaceContainer,
                                                shape = RoundedCornerShape(50)
                                            ) {
                                                Text(
                                                    text = tag,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.secondary,
                                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(20.dp))
                }
            }
        }
    }

    if (showPlatformDialog) {
        AlertDialog(
            onDismissRequest = { showPlatformDialog = false },
            title = { Text(stringResource(R.string.mark_posted_dialog_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SOCIAL_PLATFORMS.forEach { platform ->
                        OutlinedButton(
                            onClick = {
                                showPlatformDialog = false
                                onMarkPosted(projectId, platform)
                                project = project?.copy(
                                    status = ProjectStatus.POSTED.firestoreValue,
                                    postedPlatform = platform
                                )
                                scope.launch { snackbarHostState.showSnackbar(postedMsg) }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                        ) {
                            Text(platform)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showPlatformDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}
