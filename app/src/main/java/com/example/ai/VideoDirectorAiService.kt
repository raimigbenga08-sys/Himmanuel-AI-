package com.example.ai

import android.graphics.Bitmap
import android.util.Log
import com.example.model.AspectRatioPreset
import com.example.model.CameraMotion
import com.example.model.SceneBlueprint
import com.example.model.VisualStylePreset
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.AspectRatio
import com.google.firebase.ai.type.ImageConfig
import com.google.firebase.ai.type.ImagePart
import com.google.firebase.ai.type.ImageSize
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ResponseModality
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

private const val TAG = "VideoDirectorAi"
private const val PRIMARY_TEXT_TIMEOUT_MS = 25_000L
private const val FALLBACK_TEXT_TIMEOUT_MS = 35_000L
private const val IMAGE_GEN_TIMEOUT_MS = 60_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

data class GeneratedVideoBlueprint(
    val title: String,
    val socialCaption: String,
    val hashtags: List<String>,
    val scenes: List<SceneBlueprint>
)

class VideoDirectorAiService {

    private val storyboardSchema = Schema.obj(
        properties = mapOf(
            "title" to Schema.string(description = "Catchy, concise video title (max 80 chars)"),
            "socialCaption" to Schema.string(description = "Engaging social media post caption with a call-to-action"),
            "hashtags" to Schema.array(
                items = Schema.string(),
                description = "5 to 8 relevant social media hashtags starting with #"
            ),
            "scenes" to Schema.array(
                items = Schema.obj(
                    properties = mapOf(
                        "durationSec" to Schema.integer(description = "Scene duration in seconds (between 4 and 15)"),
                        "narration" to Schema.string(description = "Spoken voiceover line matching the scene duration"),
                        "caption" to Schema.string(description = "Short punchy on-screen subtitle text (max 90 chars)"),
                        "visualPrompt" to Schema.string(description = "Detailed visual scene description for AI image generation, no text in image"),
                        "motion" to Schema.enumeration(
                            values = listOf("ZOOM_IN", "ZOOM_OUT", "PAN_LEFT", "PAN_RIGHT"),
                            description = "Camera motion style"
                        )
                    )
                ),
                description = "Ordered list of video scenes spanning the full target video duration"
            )
        )
    )

    private fun storyboardGenerationConfig(level: ThinkingLevel) = generationConfig {
        responseMimeType = "application/json"
        responseSchema = storyboardSchema
        maxOutputTokens = 8192
        thinkingConfig = thinkingConfig {
            thinkingLevel = level
        }
    }

    private val storyboardInstruction = content {
        text(
            "You are an expert social media video director and scriptwriter. " +
                "Given a user prompt, target duration (15 to 120 seconds), aspect ratio, and visual style, " +
                "craft a cohesive multi-scene storyboard with punchy hooks, natural spoken voiceover narration paced at ~2.2 words per second, " +
                "concise burned-in captions, and vivid text-free visual prompts suitable for AI keyframe synthesis. " +
                "Ensure the sum of scene durations equals the target duration."
        )
    }

    private val primaryStoryboardModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = storyboardGenerationConfig(ThinkingLevel.LOW),
            systemInstruction = storyboardInstruction
        )
    }

    private val fallbackStoryboardModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = storyboardGenerationConfig(ThinkingLevel.MINIMAL),
            systemInstruction = storyboardInstruction
        )
    }

    private fun createImageModel(aspectRatio: AspectRatioPreset): GenerativeModel {
        val targetRatio = when (aspectRatio) {
            AspectRatioPreset.PORTRAIT_9_16 -> AspectRatio.PORTRAIT_9x16
            AspectRatioPreset.LANDSCAPE_16_9 -> AspectRatio.LANDSCAPE_16x9
            AspectRatioPreset.SQUARE_1_1 -> AspectRatio.SQUARE_1x1
        }
        val config = generationConfig {
            responseModalities = listOf(ResponseModality.IMAGE)
            imageConfig = ImageConfig.builder()
                .setAspectRatio(targetRatio)
                .setImageSize(ImageSize.SIZE_1K)
                .build()
        }
        return Firebase.ai.generativeModel(
            modelName = "gemini-nano-banana-2.1",
            generationConfig = config
        )
    }

    private val portraitImageModel: GenerativeModel by lazy {
        createImageModel(AspectRatioPreset.PORTRAIT_9_16)
    }

    private val landscapeImageModel: GenerativeModel by lazy {
        createImageModel(AspectRatioPreset.LANDSCAPE_16_9)
    }

    private val squareImageModel: GenerativeModel by lazy {
        createImageModel(AspectRatioPreset.SQUARE_1_1)
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TEXT_TIMEOUT_MS) { block(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TEXT_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary model hit transient error; falling back", e)
        }
        return withTimeout(FALLBACK_TEXT_TIMEOUT_MS) { block(fallback) }
    }

    suspend fun generateStoryboard(
        prompt: String,
        targetDurationSeconds: Int,
        aspectRatio: AspectRatioPreset,
        visualStyle: VisualStylePreset,
        onStreamProgress: (Int) -> Unit = {}
    ): GeneratedVideoBlueprint {
        val clampedDuration = targetDurationSeconds.coerceIn(15, 120)
        val recommendedSceneCount = when {
            clampedDuration <= 20 -> 4
            clampedDuration <= 40 -> 6
            clampedDuration <= 75 -> 8
            clampedDuration <= 100 -> 10
            else -> 12
        }

        val directorPrompt = """
            Create a social media video storyboard for this topic:
            "$prompt"

            Parameters:
            - Target total duration: $clampedDuration seconds
            - Exact number of scenes: $recommendedSceneCount
            - Aspect ratio: ${aspectRatio.label} (${aspectRatio.platformHint})
            - Visual style: ${visualStyle.label} (${visualStyle.promptDirective})
            - Keep each scene's narration concise enough to speak naturally inside its durationSec.
            - Make Scene 1 an attention-grabbing 3-second hook, middle scenes deliver value, and the final scene a strong social media CTA.
            - Never ask for text, letters, or watermarks inside visualPrompt.
        """.trimIndent()

        val jsonString = runWithFallback(primaryStoryboardModel, fallbackStoryboardModel) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(directorPrompt).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                    onStreamProgress(buffer.length)
                }
            }
            buffer.toString()
        }

        if (jsonString.isBlank()) {
            throw IllegalStateException("AI returned an empty storyboard response.")
        }

        val root = JSONObject(jsonString)
        val title = root.optString("title", "AI Social Video").trim().ifBlank { "AI Social Video" }.take(140)
        val socialCaption = root.optString("socialCaption", "").trim().take(1000)

        val hashtagsArray = root.optJSONArray("hashtags")
        val hashtags = if (hashtagsArray != null) {
            (0 until hashtagsArray.length()).mapNotNull { idx ->
                val raw = hashtagsArray.optString(idx, "").trim()
                if (raw.isBlank()) null else if (raw.startsWith("#")) raw.take(50) else "#${raw.take(49)}"
            }.take(10)
        } else {
            listOf("#ReelCraft", "#AIVideo", "#Creator")
        }

        val scenesArray = root.optJSONArray("scenes")
            ?: throw IllegalStateException("Storyboard response did not contain any scenes.")

        val parsedScenes = (0 until scenesArray.length()).map { i ->
            val obj = scenesArray.getJSONObject(i)
            SceneBlueprint(
                index = i,
                durationSeconds = obj.optInt("durationSec", clampedDuration / recommendedSceneCount).coerceIn(3, 18),
                narration = obj.optString("narration", "").trim(),
                caption = obj.optString("caption", "").trim().take(110),
                visualPrompt = obj.optString("visualPrompt", prompt).trim(),
                motion = CameraMotion.fromCode(obj.optString("motion", "ZOOM_IN"))
            )
        }.take(16)

        if (parsedScenes.isEmpty()) {
            throw IllegalStateException("Storyboard contained 0 scenes.")
        }

        val calibratedScenes = calibrateSceneDurations(parsedScenes, clampedDuration)

        return GeneratedVideoBlueprint(
            title = title,
            socialCaption = socialCaption,
            hashtags = hashtags,
            scenes = calibratedScenes
        )
    }

    private fun calibrateSceneDurations(
        scenes: List<SceneBlueprint>,
        targetTotalSeconds: Int
    ): List<SceneBlueprint> {
        val currentSum = scenes.sumOf { it.durationSeconds }.coerceAtLeast(1)
        val scaled = scenes.map { scene ->
            val proportional = ((scene.durationSeconds.toDouble() / currentSum) * targetTotalSeconds)
                .toInt()
                .coerceIn(3, 20)
            scene.copy(durationSeconds = proportional)
        }.toMutableList()

        var diff = targetTotalSeconds - scaled.sumOf { it.durationSeconds }
        var cursor = 0
        while (diff != 0 && scaled.isNotEmpty()) {
            val idx = cursor % scaled.size
            val cur = scaled[idx].durationSeconds
            if (diff > 0 && cur < 20) {
                scaled[idx] = scaled[idx].copy(durationSeconds = cur + 1)
                diff--
            } else if (diff < 0 && cur > 3) {
                scaled[idx] = scaled[idx].copy(durationSeconds = cur - 1)
                diff++
            }
            cursor++
            if (cursor > scaled.size * 25) break
        }
        return scaled.mapIndexed { index, scene -> scene.copy(index = index) }
    }

    suspend fun generateSceneImage(
        scenePrompt: String,
        aspectRatio: AspectRatioPreset,
        visualStyle: VisualStylePreset
    ): Bitmap {
        val model = when (aspectRatio) {
            AspectRatioPreset.PORTRAIT_9_16 -> portraitImageModel
            AspectRatioPreset.LANDSCAPE_16_9 -> landscapeImageModel
            AspectRatioPreset.SQUARE_1_1 -> squareImageModel
        }
        val fullPrompt = "$scenePrompt. Style: ${visualStyle.promptDirective}. Clean composition, no text, no letters, no watermarks."
        val response = withTimeout(IMAGE_GEN_TIMEOUT_MS) {
            model.generateContent(fullPrompt)
        }
        val imagePart = response.candidates.firstOrNull()
            ?.content?.parts?.filterIsInstance<ImagePart>()
            ?.firstOrNull()

        return imagePart?.image
            ?: throw IllegalStateException("Image model did not return a visual frame for this scene.")
    }
}
