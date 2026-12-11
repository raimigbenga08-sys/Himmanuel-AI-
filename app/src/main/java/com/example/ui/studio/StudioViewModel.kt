package com.example.ui.studio

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.VideoDirectorAiService
import com.example.data.LocalMediaStore
import com.example.data.ProjectRepository
import com.example.model.AspectRatioPreset
import com.example.model.CameraMotion
import com.example.model.ProjectStatus
import com.example.model.SceneBlueprint
import com.example.model.VideoProject
import com.example.model.VisualStylePreset
import com.example.video.ReelVideoRenderer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val TAG = "StudioViewModel"

sealed interface StudioPhase {
    data object Compose : StudioPhase
    data class Generating(
        val stepTitle: String,
        val detail: String,
        val progress: Float
    ) : StudioPhase
    data object Storyboard : StudioPhase
    data class Rendering(
        val progress: Float,
        val stageLabel: String
    ) : StudioPhase
}

data class StudioUiState(
    val prompt: String = "",
    val targetDurationSeconds: Int = 60,
    val aspectRatio: AspectRatioPreset = AspectRatioPreset.PORTRAIT_9_16,
    val visualStyle: VisualStylePreset = VisualStylePreset.CINEMATIC,
    val voiceoverEnabled: Boolean = true,
    val captionsEnabled: Boolean = true,
    val phase: StudioPhase = StudioPhase.Compose,
    val activeProjectId: String? = null,
    val projectTitle: String = "",
    val socialCaption: String = "",
    val hashtags: List<String> = emptyList(),
    val scenes: List<SceneBlueprint> = emptyList(),
    val projectStatus: ProjectStatus = ProjectStatus.DRAFT,
    val hasRenderedVideo: Boolean = false,
    val regeneratingSceneIndex: Int? = null,
    val isSavingDraft: Boolean = false,
    val errorMessage: String? = null,
    val infoMessage: String? = null,
    val navigateToPreviewProjectId: String? = null
)

class StudioViewModel(
    private val repository: ProjectRepository,
    private val mediaStore: LocalMediaStore,
    private val aiService: VideoDirectorAiService,
    private val renderer: ReelVideoRenderer,
    private val currentUserId: String
) : ViewModel() {

    private val _uiState = MutableStateFlow(StudioUiState())
    val uiState: StateFlow<StudioUiState> = _uiState.asStateFlow()

    fun updatePrompt(value: String) {
        _uiState.update { it.copy(prompt = value.take(1000), errorMessage = null) }
    }

    fun updateDuration(seconds: Int) {
        _uiState.update { it.copy(targetDurationSeconds = seconds.coerceIn(15, 120)) }
    }

    fun updateAspectRatio(preset: AspectRatioPreset) {
        _uiState.update { it.copy(aspectRatio = preset) }
    }

    fun updateVisualStyle(style: VisualStylePreset) {
        _uiState.update { it.copy(visualStyle = style) }
    }

    fun toggleVoiceover(enabled: Boolean) {
        _uiState.update { it.copy(voiceoverEnabled = enabled) }
    }

    fun toggleCaptions(enabled: Boolean) {
        _uiState.update { it.copy(captionsEnabled = enabled) }
    }

    fun updateProjectTitle(title: String) {
        _uiState.update { it.copy(projectTitle = title.take(140)) }
    }

    fun updateSocialCaption(caption: String) {
        _uiState.update { it.copy(socialCaption = caption.take(1000)) }
    }

    fun updateScene(
        index: Int,
        narration: String? = null,
        caption: String? = null,
        motion: CameraMotion? = null,
        durationSeconds: Int? = null
    ) {
        _uiState.update { state ->
            val updated = state.scenes.map { scene ->
                if (scene.index == index) {
                    scene.copy(
                        narration = narration ?: scene.narration,
                        caption = caption ?: scene.caption,
                        motion = motion ?: scene.motion,
                        durationSeconds = durationSeconds?.coerceIn(3, 20) ?: scene.durationSeconds
                    )
                } else {
                    scene
                }
            }
            state.copy(
                scenes = updated,
                targetDurationSeconds = updated.sumOf { it.durationSeconds }.coerceIn(15, 120)
            )
        }
    }

    fun clearMessages() {
        _uiState.update { it.copy(errorMessage = null, infoMessage = null) }
    }

    fun consumePreviewNavigation() {
        _uiState.update { it.copy(navigateToPreviewProjectId = null) }
    }

    fun startNewVideo() {
        _uiState.update {
            StudioUiState(
                targetDurationSeconds = it.targetDurationSeconds,
                aspectRatio = it.aspectRatio,
                visualStyle = it.visualStyle,
                voiceoverEnabled = it.voiceoverEnabled,
                captionsEnabled = it.captionsEnabled
            )
        }
    }

    fun loadProject(project: VideoProject) {
        val ratio = project.aspectRatioPreset()
        val style = VisualStylePreset.entries.firstOrNull { it.label == project.visualStyle }
            ?: VisualStylePreset.CINEMATIC
        val scenes = project.parsedScenes().map { scene ->
            val imgFile = mediaStore.sceneImageFile(project.id, scene.index)
            scene.copy(imagePath = if (imgFile.exists()) imgFile.absolutePath else null)
        }
        _uiState.update {
            StudioUiState(
                prompt = project.prompt,
                targetDurationSeconds = project.durationSeconds.toInt().coerceIn(15, 120),
                aspectRatio = ratio,
                visualStyle = style,
                voiceoverEnabled = project.voiceoverEnabled,
                captionsEnabled = project.captionsEnabled,
                phase = StudioPhase.Storyboard,
                activeProjectId = project.id,
                projectTitle = project.title,
                socialCaption = project.socialCaption,
                hashtags = project.hashtags,
                scenes = scenes,
                projectStatus = project.projectStatus(),
                hasRenderedVideo = mediaStore.hasRenderedVideo(project.id)
            )
        }
    }

    fun generateStoryboardAndVisuals() {
        val current = _uiState.value
        val prompt = current.prompt.trim()
        if (prompt.length < 6) {
            _uiState.update {
                it.copy(errorMessage = "Describe your video idea in at least a few words.")
            }
            return
        }

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    errorMessage = null,
                    infoMessage = null,
                    phase = StudioPhase.Generating(
                        stepTitle = "Directing ${current.targetDurationSeconds}s Storyboard",
                        detail = "Writing multi-scene script, voiceover, and captions…",
                        progress = 0.08f
                    )
                )
            }

            try {
                val blueprint = aiService.generateStoryboard(
                    prompt = prompt,
                    targetDurationSeconds = current.targetDurationSeconds,
                    aspectRatio = current.aspectRatio,
                    visualStyle = current.visualStyle,
                    onStreamProgress = { chars ->
                        val p = (0.08f + (chars / 3500f).coerceAtMost(0.14f))
                        _uiState.update {
                            it.copy(
                                phase = StudioPhase.Generating(
                                    stepTitle = "Directing ${current.targetDurationSeconds}s Storyboard",
                                    detail = "Structuring scenes & narration…",
                                    progress = p
                                )
                            )
                        }
                    }
                )

                val createResult = repository.createProject(
                    userId = currentUserId,
                    title = blueprint.title,
                    prompt = prompt,
                    durationSeconds = blueprint.scenes.sumOf { it.durationSeconds }.coerceIn(15, 120),
                    aspectRatio = current.aspectRatio,
                    visualStyle = current.visualStyle.label,
                    socialCaption = blueprint.socialCaption,
                    hashtags = blueprint.hashtags,
                    scenes = blueprint.scenes,
                    voiceoverEnabled = current.voiceoverEnabled,
                    captionsEnabled = current.captionsEnabled,
                    status = ProjectStatus.DRAFT
                )

                val projectId = createResult.getOrElse { err ->
                    throw IllegalStateException(err.localizedMessage ?: "Failed to save storyboard to cloud.")
                }

                _uiState.update {
                    it.copy(
                        activeProjectId = projectId,
                        projectTitle = blueprint.title,
                        socialCaption = blueprint.socialCaption,
                        hashtags = blueprint.hashtags,
                        scenes = blueprint.scenes,
                        projectStatus = ProjectStatus.DRAFT,
                        hasRenderedVideo = false
                    )
                }

                // Synthesize AI keyframe visuals scene-by-scene
                val updatedScenes = blueprint.scenes.toMutableList()
                val totalScenes = updatedScenes.size
                for (i in updatedScenes.indices) {
                    val scene = updatedScenes[i]
                    val fraction = 0.24f + ((i.toFloat() / totalScenes) * 0.74f)
                    _uiState.update {
                        it.copy(
                            phase = StudioPhase.Generating(
                                stepTitle = "Synthesizing AI Visuals (${i + 1}/$totalScenes)",
                                detail = scene.caption.ifBlank { scene.visualPrompt.take(70) },
                                progress = fraction
                            )
                        )
                    }

                    val bitmap = aiService.generateSceneImage(
                        scenePrompt = scene.visualPrompt,
                        aspectRatio = current.aspectRatio,
                        visualStyle = current.visualStyle
                    )
                    val savedFile = mediaStore.saveSceneBitmap(projectId, scene.index, bitmap)
                    bitmap.recycle()

                    updatedScenes[i] = scene.copy(imagePath = savedFile.absolutePath)
                    _uiState.update { it.copy(scenes = updatedScenes.toList()) }
                }

                _uiState.update {
                    it.copy(
                        phase = StudioPhase.Storyboard,
                        scenes = updatedScenes.toList(),
                        infoMessage = "Storyboard & all $totalScenes AI visuals ready. Review or render your MP4!"
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Storyboard or visual synthesis failed", e)
                val hasProject = _uiState.value.activeProjectId != null && _uiState.value.scenes.isNotEmpty()
                _uiState.update {
                    it.copy(
                        phase = if (hasProject) StudioPhase.Storyboard else StudioPhase.Compose,
                        errorMessage = e.localizedMessage ?: "AI generation failed. Please try again."
                    )
                }
            }
        }
    }

    fun generateMissingSceneVisuals() {
        val state = _uiState.value
        val projectId = state.activeProjectId ?: return
        val missing = state.scenes.filter { it.imagePath == null || !mediaStore.sceneImageFile(projectId, it.index).exists() }
        if (missing.isEmpty()) return

        viewModelScope.launch {
            _uiState.update { it.copy(errorMessage = null, infoMessage = null) }
            try {
                val updated = state.scenes.toMutableList()
                missing.forEachIndexed { idx, scene ->
                    _uiState.update {
                        it.copy(
                            phase = StudioPhase.Generating(
                                stepTitle = "Synthesizing Scene Visual (${idx + 1}/${missing.size})",
                                detail = scene.visualPrompt.take(70),
                                progress = (idx + 0.5f) / missing.size
                            )
                        )
                    }
                    val bitmap = aiService.generateSceneImage(
                        scenePrompt = scene.visualPrompt,
                        aspectRatio = state.aspectRatio,
                        visualStyle = state.visualStyle
                    )
                    val file = mediaStore.saveSceneBitmap(projectId, scene.index, bitmap)
                    bitmap.recycle()
                    val pos = updated.indexOfFirst { it.index == scene.index }
                    if (pos >= 0) {
                        updated[pos] = updated[pos].copy(imagePath = file.absolutePath)
                    }
                }
                _uiState.update {
                    it.copy(
                        phase = StudioPhase.Storyboard,
                        scenes = updated,
                        infoMessage = "All scene visuals are ready!"
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed generating missing scene visuals", e)
                _uiState.update {
                    it.copy(
                        phase = StudioPhase.Storyboard,
                        errorMessage = e.localizedMessage ?: "Failed to generate remaining visuals."
                    )
                }
            }
        }
    }

    fun regenerateSingleSceneImage(sceneIndex: Int) {
        val state = _uiState.value
        val projectId = state.activeProjectId ?: return
        val scene = state.scenes.firstOrNull { it.index == sceneIndex } ?: return

        viewModelScope.launch {
            _uiState.update { it.copy(regeneratingSceneIndex = sceneIndex, errorMessage = null) }
            try {
                val bitmap = aiService.generateSceneImage(
                    scenePrompt = scene.visualPrompt,
                    aspectRatio = state.aspectRatio,
                    visualStyle = state.visualStyle
                )
                val file = mediaStore.saveSceneBitmap(projectId, sceneIndex, bitmap)
                bitmap.recycle()
                _uiState.update { cur ->
                    cur.copy(
                        regeneratingSceneIndex = null,
                        scenes = cur.scenes.map {
                            if (it.index == sceneIndex) it.copy(imagePath = file.absolutePath) else it
                        },
                        infoMessage = "Scene ${sceneIndex + 1} visual updated."
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Single scene regeneration failed", e)
                _uiState.update {
                    it.copy(
                        regeneratingSceneIndex = null,
                        errorMessage = e.localizedMessage ?: "Failed to regenerate Scene ${sceneIndex + 1}."
                    )
                }
            }
        }
    }

    fun saveStoryboardEdits() {
        val state = _uiState.value
        val projectId = state.activeProjectId ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isSavingDraft = true, errorMessage = null) }
            val result = repository.updateProjectStoryboard(
                userId = currentUserId,
                projectId = projectId,
                title = state.projectTitle,
                prompt = state.prompt,
                durationSeconds = state.scenes.sumOf { it.durationSeconds }.coerceIn(15, 120),
                aspectRatio = state.aspectRatio,
                visualStyle = state.visualStyle.label,
                socialCaption = state.socialCaption,
                hashtags = state.hashtags,
                scenes = state.scenes,
                voiceoverEnabled = state.voiceoverEnabled,
                captionsEnabled = state.captionsEnabled,
                status = state.projectStatus
            )
            _uiState.update {
                if (result.isSuccess) {
                    it.copy(isSavingDraft = false, infoMessage = "Storyboard changes saved.")
                } else {
                    it.copy(
                        isSavingDraft = false,
                        errorMessage = result.exceptionOrNull()?.localizedMessage ?: "Failed to save storyboard."
                    )
                }
            }
        }
    }

    fun renderMp4Video() {
        val state = _uiState.value
        val projectId = state.activeProjectId ?: return
        val missingVisuals = state.scenes.any { !mediaStore.sceneImageFile(projectId, it.index).exists() }
        if (missingVisuals) {
            _uiState.update {
                it.copy(errorMessage = "Some scenes are missing AI visuals. Tap 'Generate Missing Visuals' first.")
            }
            return
        }

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    errorMessage = null,
                    infoMessage = null,
                    phase = StudioPhase.Rendering(0.02f, "Preparing MP4 video pipeline…")
                )
            }
            try {
                // Sync latest edits before rendering
                repository.updateProjectStoryboard(
                    userId = currentUserId,
                    projectId = projectId,
                    title = state.projectTitle,
                    prompt = state.prompt,
                    durationSeconds = state.scenes.sumOf { it.durationSeconds }.coerceIn(15, 120),
                    aspectRatio = state.aspectRatio,
                    visualStyle = state.visualStyle.label,
                    socialCaption = state.socialCaption,
                    hashtags = state.hashtags,
                    scenes = state.scenes,
                    voiceoverEnabled = state.voiceoverEnabled,
                    captionsEnabled = state.captionsEnabled,
                    status = state.projectStatus
                )

                val renderResult = renderer.renderProjectMp4(
                    projectId = projectId,
                    scenes = state.scenes,
                    aspectRatio = state.aspectRatio,
                    voiceoverEnabled = state.voiceoverEnabled,
                    captionsEnabled = state.captionsEnabled,
                    onProgress = { fraction, label ->
                        _uiState.update {
                            it.copy(phase = StudioPhase.Rendering(fraction, label))
                        }
                    }
                )

                val newStatus = if (state.projectStatus == ProjectStatus.POSTED) {
                    ProjectStatus.POSTED
                } else {
                    ProjectStatus.RENDERED
                }
                repository.updateProjectStatus(currentUserId, projectId, newStatus)

                val audioNote = if (state.voiceoverEnabled && !renderResult.audioIncluded) {
                    " (Rendered without voiceover audio because device TTS was unavailable.)"
                } else {
                    ""
                }

                _uiState.update {
                    it.copy(
                        phase = StudioPhase.Storyboard,
                        projectStatus = newStatus,
                        hasRenderedVideo = true,
                        infoMessage = "Rendered ${renderResult.totalDurationSeconds}s MP4 video!$audioNote",
                        navigateToPreviewProjectId = projectId
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "MP4 rendering failed", e)
                _uiState.update {
                    it.copy(
                        phase = StudioPhase.Storyboard,
                        errorMessage = e.localizedMessage ?: "Failed to render MP4 video."
                    )
                }
            }
        }
    }
}
