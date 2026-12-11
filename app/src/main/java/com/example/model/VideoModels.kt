package com.example.model

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp
import org.json.JSONArray
import org.json.JSONObject

enum class AspectRatioPreset(
    val firestoreValue: String,
    val label: String,
    val platformHint: String,
    val width: Int,
    val height: Int
) {
    PORTRAIT_9_16(
        firestoreValue = "PORTRAIT_9_16",
        label = "9:16 Vertical",
        platformHint = "Reels • TikTok • Shorts",
        width = 720,
        height = 1280
    ),
    LANDSCAPE_16_9(
        firestoreValue = "LANDSCAPE_16_9",
        label = "16:9 Wide",
        platformHint = "YouTube • LinkedIn",
        width = 1280,
        height = 720
    ),
    SQUARE_1_1(
        firestoreValue = "SQUARE_1_1",
        label = "1:1 Square",
        platformHint = "Instagram Feed • X",
        width = 960,
        height = 960
    );

    companion object {
        fun fromFirestore(raw: String?): AspectRatioPreset =
            entries.firstOrNull { it.firestoreValue == raw } ?: PORTRAIT_9_16
    }
}

enum class ProjectStatus(val firestoreValue: String, val displayLabel: String) {
    DRAFT("DRAFT", "Storyboard Draft"),
    RENDERED("RENDERED", "MP4 Ready"),
    POSTED("POSTED", "Posted");

    companion object {
        fun fromFirestore(raw: String?): ProjectStatus =
            entries.firstOrNull { it.firestoreValue == raw } ?: DRAFT
    }
}

enum class CameraMotion(val code: String, val label: String) {
    ZOOM_IN("ZOOM_IN", "Slow Zoom In"),
    ZOOM_OUT("ZOOM_OUT", "Slow Zoom Out"),
    PAN_LEFT("PAN_LEFT", "Pan Left"),
    PAN_RIGHT("PAN_RIGHT", "Pan Right");

    companion object {
        fun fromCode(raw: String?): CameraMotion =
            entries.firstOrNull { it.code == raw } ?: ZOOM_IN
    }
}

enum class VisualStylePreset(val label: String, val promptDirective: String) {
    CINEMATIC("Cinematic Realism", "photorealistic cinematic film still, dramatic studio lighting, rich depth of field, 4k"),
    STYLIZED_3D("3D Stylized", "clean tactile 3D render, soft global illumination, modern editorial animation style"),
    ANIME_VIBRANT("Anime Vibrant", "vibrant modern anime illustration, expressive color lighting, crisp cel shading"),
    MINIMAL_EDITORIAL("Minimal Editorial", "clean minimalist editorial photography, bold composition, crisp architectural framing"),
    CYBERPUNK_NEON("Cyberpunk Neon", "sleek nocturnal neon atmosphere, coral and cyan rim lights, futuristic urban mood")
}

data class SceneBlueprint(
    val index: Int,
    val durationSeconds: Int,
    val narration: String,
    val caption: String,
    val visualPrompt: String,
    val motion: CameraMotion = CameraMotion.ZOOM_IN,
    val imagePath: String? = null
)

object ScenesCodec {
    fun encode(scenes: List<SceneBlueprint>): String {
        val array = JSONArray()
        scenes.forEach { scene ->
            array.put(
                JSONObject().apply {
                    put("index", scene.index)
                    put("durationSec", scene.durationSeconds)
                    put("narration", scene.narration)
                    put("caption", scene.caption)
                    put("visualPrompt", scene.visualPrompt)
                    put("motion", scene.motion.code)
                }
            )
        }
        return array.toString()
    }

    fun decode(json: String): List<SceneBlueprint> {
        if (json.isBlank()) return emptyList()
        return try {
            val array = JSONArray(json)
            (0 until array.length()).map { i ->
                val obj = array.getJSONObject(i)
                SceneBlueprint(
                    index = obj.optInt("index", i),
                    durationSeconds = obj.optInt("durationSec", 10).coerceIn(3, 20),
                    narration = obj.optString("narration", ""),
                    caption = obj.optString("caption", ""),
                    visualPrompt = obj.optString("visualPrompt", ""),
                    motion = CameraMotion.fromCode(obj.optString("motion", "ZOOM_IN"))
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}

@Keep
@IgnoreExtraProperties
data class VideoProject(
    @DocumentId val id: String = "",
    val userId: String = "",
    val title: String = "",
    val prompt: String = "",
    val durationSeconds: Long = 60L,
    val aspectRatio: String = AspectRatioPreset.PORTRAIT_9_16.firestoreValue,
    val visualStyle: String = VisualStylePreset.CINEMATIC.label,
    val socialCaption: String = "",
    val hashtags: List<String> = emptyList(),
    val scenesJson: String = "[]",
    val sceneCount: Long = 1L,
    val voiceoverEnabled: Boolean = true,
    val captionsEnabled: Boolean = true,
    val status: String = ProjectStatus.DRAFT.firestoreValue,
    val postedPlatform: String? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun parsedScenes(): List<SceneBlueprint> = ScenesCodec.decode(scenesJson)

    fun aspectRatioPreset(): AspectRatioPreset = AspectRatioPreset.fromFirestore(aspectRatio)

    fun projectStatus(): ProjectStatus = ProjectStatus.fromFirestore(status)
}
