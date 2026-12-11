package com.example.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Log
import com.example.data.LocalMediaStore
import com.example.model.AspectRatioPreset
import com.example.model.CameraMotion
import com.example.model.SceneBlueprint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.math.min

private const val TAG = "ReelVideoRenderer"
private const val VIDEO_FPS = 24
private const val VIDEO_BITRATE = 3_800_000
private const val AUDIO_SAMPLE_RATE = 44_100
private const val AUDIO_BITRATE = 96_000
private const val CROSSFADE_SECONDS = 0.4f

data class RenderResult(
    val outputFile: File,
    val totalDurationSeconds: Int,
    val audioIncluded: Boolean
)

class ReelVideoRenderer(
    private val context: Context,
    private val mediaStore: LocalMediaStore
) {

    suspend fun renderProjectMp4(
        projectId: String,
        scenes: List<SceneBlueprint>,
        aspectRatio: AspectRatioPreset,
        voiceoverEnabled: Boolean,
        captionsEnabled: Boolean,
        onProgress: (fraction: Float, stageLabel: String) -> Unit
    ): RenderResult = withContext(Dispatchers.Default) {
        require(scenes.isNotEmpty()) { "Cannot render a video with 0 scenes." }

        val width = aspectRatio.width
        val height = aspectRatio.height
        val totalDurationSec = scenes.sumOf { it.durationSeconds }.coerceIn(1, 120)

        val finalOutput = mediaStore.videoOutputFile(projectId)
        val tempVideo = File(finalOutput.parentFile, "temp_video_${System.currentTimeMillis()}.mp4")
        val tempAudio = File(finalOutput.parentFile, "temp_audio_${System.currentTimeMillis()}.mp4")

        try {
            onProgress(0.05f, "Encoding video frames...")
            encodeVideoTrack(
                projectId = projectId,
                scenes = scenes,
                width = width,
                height = height,
                totalDurationSec = totalDurationSec,
                captionsEnabled = captionsEnabled,
                outputFile = tempVideo,
                onVideoProgress = { p ->
                    val scaled = 0.05f + p * (if (voiceoverEnabled) 0.70f else 0.92f)
                    onProgress(scaled, "Rendering ${totalDurationSec}s MP4 (${(p * 100).toInt()}%)...")
                }
            )

            var audioIncluded = false
            if (voiceoverEnabled) {
                onProgress(0.76f, "Synthesizing voiceover narration...")
                audioIncluded = tryEncodeVoiceoverTrack(
                    scenes = scenes,
                    totalDurationSec = totalDurationSec,
                    tempDir = finalOutput.parentFile ?: context.cacheDir,
                    outputFile = tempAudio
                )
            }

            onProgress(0.94f, "Finalizing MP4 package...")
            if (audioIncluded && tempAudio.exists() && tempAudio.length() > 0L) {
                muxVideoAndAudio(tempVideo, tempAudio, finalOutput)
            } else {
                if (finalOutput.exists()) finalOutput.delete()
                if (!tempVideo.renameTo(finalOutput)) {
                    tempVideo.copyTo(finalOutput, overwrite = true)
                }
            }

            onProgress(1f, "Ready to share!")
            RenderResult(
                outputFile = finalOutput,
                totalDurationSeconds = totalDurationSec,
                audioIncluded = audioIncluded
            )
        } finally {
            tempVideo.delete()
            tempAudio.delete()
        }
    }

    private suspend fun encodeVideoTrack(
        projectId: String,
        scenes: List<SceneBlueprint>,
        width: Int,
        height: Int,
        totalDurationSec: Int,
        captionsEnabled: Boolean,
        outputFile: File,
        onVideoProgress: (Float) -> Unit
    ) {
        val totalFrames = totalDurationSec * VIDEO_FPS
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BITRATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, VIDEO_FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface = encoder.createInputSurface()
        val eglSurface = EglBitmapSurface(inputSurface, width, height)
        encoder.start()

        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var trackIndex = -1
        var muxerStarted = false
        val bufferInfo = MediaCodec.BufferInfo()

        val frameBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(frameBitmap)

        // Precompute scene frame ranges
        data class SceneWindow(val scene: SceneBlueprint, val startFrame: Int, val endFrame: Int)
        val windows = mutableListOf<SceneWindow>()
        var frameCursor = 0
        scenes.forEachIndexed { idx, scene ->
            val sceneFrames = if (idx == scenes.lastIndex) {
                (totalFrames - frameCursor).coerceAtLeast(1)
            } else {
                scene.durationSeconds * VIDEO_FPS
            }
            windows.add(SceneWindow(scene, frameCursor, frameCursor + sceneFrames))
            frameCursor += sceneFrames
        }

        val drawPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val crossfadePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val scrimPaint = Paint().apply {
            shader = LinearGradient(
                0f,
                height * 0.60f,
                0f,
                height.toFloat(),
                Color.TRANSPARENT,
                Color.argb(195, 8, 10, 14),
                Shader.TileMode.CLAMP
            )
        }
        val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(205, 16, 18, 26)
        }
        val pillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(130, 255, 90, 61)
            style = Paint.Style.STROKE
            strokeWidth = (width * 0.003f).coerceAtLeast(2f)
        }
        val captionTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = (width * 0.044f).coerceIn(26f, 48f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setShadowLayer(4f, 0f, 2f, Color.argb(160, 0, 0, 0))
        }
        val progressBgPaint = Paint().apply {
            color = Color.argb(90, 255, 255, 255)
        }
        val progressFgPaint = Paint().apply {
            shader = LinearGradient(
                0f, 0f, width.toFloat(), 0f,
                Color.parseColor("#FF5A3D"),
                Color.parseColor("#2EE6D6"),
                Shader.TileMode.CLAMP
            )
        }

        var loadedSceneIdx = -1
        var currentBitmap: Bitmap? = null
        var prevBitmap: Bitmap? = null

        try {
            var windowIdx = 0
            for (frameIdx in 0 until totalFrames) {
                coroutineContext.ensureActive()

                while (windowIdx < windows.lastIndex && frameIdx >= windows[windowIdx].endFrame) {
                    windowIdx++
                }
                val window = windows[windowIdx]
                if (loadedSceneIdx != windowIdx) {
                    prevBitmap?.recycle()
                    prevBitmap = currentBitmap
                    currentBitmap = mediaStore.loadSceneBitmap(projectId, window.scene.index)
                        ?: throw IllegalStateException(
                            "Missing AI visual for Scene ${window.scene.index + 1}. Please generate scene visuals first."
                        )
                    loadedSceneIdx = windowIdx
                }

                val sceneFrameCount = (window.endFrame - window.startFrame).coerceAtLeast(1)
                val localProgress = ((frameIdx - window.startFrame).toFloat() / sceneFrameCount).coerceIn(0f, 1f)
                val elapsedInSceneSec = (frameIdx - window.startFrame).toFloat() / VIDEO_FPS

                canvas.drawColor(Color.BLACK)

                currentBitmap?.let { bmp ->
                    drawKenBurnsBitmap(
                        canvas = canvas,
                        bitmap = bmp,
                        width = width,
                        height = height,
                        progress = localProgress,
                        motion = window.scene.motion,
                        paint = drawPaint
                    )
                }

                // Crossfade from previous scene at the start of scenes > 0
                if (windowIdx > 0 && elapsedInSceneSec < CROSSFADE_SECONDS) {
                    val prevBmp = prevBitmap
                    if (prevBmp != null && !prevBmp.isRecycled) {
                        val fadeOutAlpha = ((1f - elapsedInSceneSec / CROSSFADE_SECONDS) * 255f)
                            .toInt().coerceIn(0, 255)
                        crossfadePaint.alpha = fadeOutAlpha
                        drawKenBurnsBitmap(
                            canvas = canvas,
                            bitmap = prevBmp,
                            width = width,
                            height = height,
                            progress = 1f,
                            motion = windows[windowIdx - 1].scene.motion,
                            paint = crossfadePaint
                        )
                    }
                }

                // Bottom contrast scrim
                canvas.drawRect(0f, height * 0.60f, width.toFloat(), height.toFloat(), scrimPaint)

                // Burned-in kinetic caption pill
                if (captionsEnabled && window.scene.caption.isNotBlank()) {
                    drawCaptionPill(
                        canvas = canvas,
                        caption = window.scene.caption,
                        width = width,
                        height = height,
                        textPaint = captionTextPaint,
                        pillPaint = pillPaint,
                        borderPaint = pillBorderPaint
                    )
                }

                // Subtle top progress bar
                val barHeight = (height * 0.005f).coerceAtLeast(4f)
                canvas.drawRect(0f, 0f, width.toFloat(), barHeight, progressBgPaint)
                val overallProgress = (frameIdx + 1).toFloat() / totalFrames
                canvas.drawRect(0f, 0f, width * overallProgress, barHeight, progressFgPaint)

                val ptsNs = (frameIdx.toLong() * 1_000_000_000L) / VIDEO_FPS
                eglSurface.drawBitmapFrame(frameBitmap, ptsNs)

                val drained = drainEncoder(
                    encoder = encoder,
                    muxer = muxer,
                    bufferInfo = bufferInfo,
                    trackIndex = trackIndex,
                    muxerStarted = muxerStarted,
                    endOfStream = false
                )
                trackIndex = drained.first
                muxerStarted = drained.second

                if (frameIdx % VIDEO_FPS == 0 || frameIdx == totalFrames - 1) {
                    onVideoProgress((frameIdx + 1).toFloat() / totalFrames)
                }
            }

            encoder.signalEndOfInputStream()
            drainEncoder(
                encoder = encoder,
                muxer = muxer,
                bufferInfo = bufferInfo,
                trackIndex = trackIndex,
                muxerStarted = muxerStarted,
                endOfStream = true
            )
        } finally {
            currentBitmap?.recycle()
            prevBitmap?.recycle()
            frameBitmap.recycle()
            try {
                eglSurface.release()
            } catch (_: Exception) {
            }
            try {
                encoder.stop()
                encoder.release()
            } catch (_: Exception) {
            }
            try {
                if (muxerStarted) muxer.stop()
                muxer.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun drawKenBurnsBitmap(
        canvas: Canvas,
        bitmap: Bitmap,
        width: Int,
        height: Int,
        progress: Float,
        motion: CameraMotion,
        paint: Paint
    ) {
        val bw = bitmap.width.toFloat().coerceAtLeast(1f)
        val bh = bitmap.height.toFloat().coerceAtLeast(1f)
        val baseScale = maxOf(width / bw, height / bh)

        val (zoom, panXFraction, panYFraction) = when (motion) {
            CameraMotion.ZOOM_IN -> Triple(1.0f + 0.12f * progress, 0f, 0f)
            CameraMotion.ZOOM_OUT -> Triple(1.12f - 0.12f * progress, 0f, 0f)
            CameraMotion.PAN_LEFT -> Triple(1.12f, 0.04f - 0.08f * progress, 0f)
            CameraMotion.PAN_RIGHT -> Triple(1.12f, -0.04f + 0.08f * progress, 0f)
        }

        val scale = baseScale * zoom
        val scaledW = bw * scale
        val scaledH = bh * scale
        val dx = (width - scaledW) * 0.5f + width * panXFraction
        val dy = (height - scaledH) * 0.5f + height * panYFraction

        val matrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(dx, dy)
        }
        canvas.drawBitmap(bitmap, matrix, paint)
    }

    private fun drawCaptionPill(
        canvas: Canvas,
        caption: String,
        width: Int,
        height: Int,
        textPaint: TextPaint,
        pillPaint: Paint,
        borderPaint: Paint
    ) {
        val horizontalMargin = (width * 0.08f).toInt()
        val innerPaddingX = width * 0.04f
        val innerPaddingY = height * 0.018f
        val maxTextWidth = (width - horizontalMargin * 2 - (innerPaddingX * 2).toInt()).coerceAtLeast(100)

        val layout = StaticLayout.Builder.obtain(caption, 0, caption.length, textPaint, maxTextWidth)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(4f, 1.05f)
            .setMaxLines(3)
            .build()

        val textHeight = layout.height.toFloat()
        var maxLineW = 0f
        for (i in 0 until layout.lineCount) {
            maxLineW = maxOf(maxLineW, layout.getLineWidth(i))
        }
        val pillWidth = (maxLineW + innerPaddingX * 2).coerceAtMost((width - horizontalMargin).toFloat())
        val pillHeight = textHeight + innerPaddingY * 2

        val pillLeft = (width - pillWidth) * 0.5f
        val pillBottom = height * 0.88f
        val pillTop = pillBottom - pillHeight
        val rect = RectF(pillLeft, pillTop, pillLeft + pillWidth, pillBottom)
        val corner = width * 0.03f

        canvas.drawRoundRect(rect, corner, corner, pillPaint)
        canvas.drawRoundRect(rect, corner, corner, borderPaint)

        canvas.save()
        canvas.translate((width - maxTextWidth) * 0.5f, pillTop + innerPaddingY)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun drainEncoder(
        encoder: MediaCodec,
        muxer: MediaMuxer,
        bufferInfo: MediaCodec.BufferInfo,
        trackIndex: Int,
        muxerStarted: Boolean,
        endOfStream: Boolean
    ): Pair<Int, Boolean> {
        var currentTrack = trackIndex
        var started = muxerStarted

        while (true) {
            val outputIndex = encoder.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000L else 0L)
            if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) break
            } else if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!started) {
                    currentTrack = muxer.addTrack(encoder.outputFormat)
                    muxer.start()
                    started = true
                }
            } else if (outputIndex >= 0) {
                val encodedData = encoder.getOutputBuffer(outputIndex)
                if (encodedData != null) {
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        bufferInfo.size = 0
                    }
                    if (bufferInfo.size > 0 && started) {
                        encodedData.position(bufferInfo.offset)
                        encodedData.limit(bufferInfo.offset + bufferInfo.size)
                        muxer.writeSampleData(currentTrack, encodedData, bufferInfo)
                    }
                }
                encoder.releaseOutputBuffer(outputIndex, false)
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break
                }
            }
        }
        return currentTrack to started
    }

    private suspend fun tryEncodeVoiceoverTrack(
        scenes: List<SceneBlueprint>,
        totalDurationSec: Int,
        tempDir: File,
        outputFile: File
    ): Boolean {
        var tts: TextToSpeech? = null
        val tempWavs = mutableListOf<File>()
        try {
            val initializedTts = initTts(context) ?: return false
            tts = initializedTts

            val totalSamples = totalDurationSec * AUDIO_SAMPLE_RATE
            val mixedPcm = ShortArray(totalSamples)
            var currentOffsetSamples = 0
            var anySpeechSynthesized = false

            for ((idx, scene) in scenes.withIndex()) {
                coroutineContext.ensureActive()
                val sceneSampleCount = scene.durationSeconds * AUDIO_SAMPLE_RATE
                val narration = scene.narration.trim()
                if (narration.isNotEmpty()) {
                    val wavFile = File(tempDir, "tts_scene_${idx}_${System.currentTimeMillis()}.wav")
                    tempWavs.add(wavFile)
                    val ok = synthesizeLineToWav(initializedTts, narration, wavFile)
                    if (ok && wavFile.exists() && wavFile.length() > 44L) {
                        val sceneSamples = readWavAsMono44100(wavFile)
                        if (sceneSamples.isNotEmpty()) {
                            anySpeechSynthesized = true
                            val copyLen = min(sceneSamples.size, (totalSamples - currentOffsetSamples).coerceAtLeast(0))
                            val boundedLen = min(copyLen, sceneSampleCount)
                            System.arraycopy(sceneSamples, 0, mixedPcm, currentOffsetSamples, boundedLen)
                        }
                    }
                }
                currentOffsetSamples = (currentOffsetSamples + sceneSampleCount).coerceAtMost(totalSamples)
            }

            if (!anySpeechSynthesized) return false

            encodePcmToAacMp4(mixedPcm, outputFile)
            return outputFile.exists() && outputFile.length() > 0L
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Voiceover synthesis skipped; continuing with video-only MP4", e)
            return false
        } finally {
            tempWavs.forEach { it.delete() }
            try {
                tts?.stop()
                tts?.shutdown()
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun initTts(context: Context): TextToSpeech? =
        withTimeoutOrNull(4_000L) {
            suspendCancellableCoroutine { cont ->
                var instance: TextToSpeech? = null
                instance = TextToSpeech(context.applicationContext) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        instance?.language = Locale.US
                        if (cont.isActive) cont.resume(instance)
                    } else {
                        instance?.shutdown()
                        if (cont.isActive) cont.resume(null)
                    }
                }
                cont.invokeOnCancellation {
                    try {
                        instance?.shutdown()
                    } catch (_: Exception) {
                    }
                }
            }
        }

    private suspend fun synthesizeLineToWav(
        tts: TextToSpeech,
        text: String,
        outputFile: File
    ): Boolean = withTimeoutOrNull(10_000L) {
        suspendCancellableCoroutine { cont ->
            val utteranceId = "reelcraft_${System.nanoTime()}"
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) {
                    if (id == utteranceId && cont.isActive) cont.resume(true)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) {
                    if (id == utteranceId && cont.isActive) cont.resume(false)
                }

                override fun onError(id: String?, errorCode: Int) {
                    if (id == utteranceId && cont.isActive) cont.resume(false)
                }
            })
            val params = Bundle()
            val result = tts.synthesizeToFile(text, params, outputFile, utteranceId)
            if (result != TextToSpeech.SUCCESS && cont.isActive) {
                cont.resume(false)
            }
        }
    } ?: false

    private fun readWavAsMono44100(wavFile: File): ShortArray {
        RandomAccessFile(wavFile, "r").use { raf ->
            val len = raf.length()
            if (len < 44L) return ShortArray(0)
            val bytes = ByteArray(len.toInt())
            raf.readFully(bytes)
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

            var pos = 12
            var channels = 1
            var sampleRate = 22050
            var bitsPerSample = 16
            var dataOffset = -1
            var dataSize = 0

            while (pos + 8 <= bytes.size) {
                val chunkId = String(bytes, pos, 4, Charsets.US_ASCII)
                val chunkSize = bb.getInt(pos + 4)
                val bodyStart = pos + 8
                if (chunkId == "fmt " && bodyStart + 16 <= bytes.size) {
                    channels = bb.getShort(bodyStart + 2).toInt().coerceAtLeast(1)
                    sampleRate = bb.getInt(bodyStart + 4).coerceAtLeast(8000)
                    bitsPerSample = bb.getShort(bodyStart + 14).toInt()
                } else if (chunkId == "data") {
                    dataOffset = bodyStart
                    dataSize = chunkSize.coerceAtMost(bytes.size - bodyStart)
                    break
                }
                pos = bodyStart + chunkSize + (chunkSize and 1)
            }

            if (dataOffset < 0 || dataSize <= 0 || bitsPerSample != 16) {
                return ShortArray(0)
            }

            val totalFrames = dataSize / (2 * channels)
            val monoSource = ShortArray(totalFrames)
            for (i in 0 until totalFrames) {
                var sum = 0
                for (ch in 0 until channels) {
                    val sampleOffset = dataOffset + (i * channels + ch) * 2
                    sum += bb.getShort(sampleOffset).toInt()
                }
                monoSource[i] = (sum / channels).toShort()
            }

            if (sampleRate == AUDIO_SAMPLE_RATE) return monoSource

            val outLen = ((monoSource.size.toLong() * AUDIO_SAMPLE_RATE) / sampleRate).toInt().coerceAtLeast(1)
            val resampled = ShortArray(outLen)
            val ratio = (monoSource.size - 1).toDouble() / (outLen - 1).coerceAtLeast(1)
            for (i in 0 until outLen) {
                val srcPos = i * ratio
                val idx0 = srcPos.toInt().coerceIn(0, monoSource.lastIndex)
                val idx1 = (idx0 + 1).coerceAtMost(monoSource.lastIndex)
                val frac = srcPos - idx0
                val interpolated = monoSource[idx0] * (1.0 - frac) + monoSource[idx1] * frac
                resampled[i] = interpolated.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            return resampled
        }
    }

    private fun encodePcmToAacMp4(pcm: ShortArray, outputFile: File) {
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            AUDIO_SAMPLE_RATE,
            1
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()

        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var trackIndex = -1
        var muxerStarted = false
        val bufferInfo = MediaCodec.BufferInfo()

        try {
            var sampleCursor = 0
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = encoder.dequeueInputBuffer(5_000L)
                    if (inIdx >= 0) {
                        val inBuf = encoder.getInputBuffer(inIdx)!!
                        inBuf.clear()
                        if (sampleCursor >= pcm.size) {
                            val ptsUs = (sampleCursor.toLong() * 1_000_000L) / AUDIO_SAMPLE_RATE
                            encoder.queueInputBuffer(
                                inIdx, 0, 0, ptsUs,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            val maxSamples = inBuf.remaining() / 2
                            val count = min(maxSamples, pcm.size - sampleCursor)
                            val ptsUs = (sampleCursor.toLong() * 1_000_000L) / AUDIO_SAMPLE_RATE
                            val byteBuf = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
                            for (i in 0 until count) {
                                byteBuf.putShort(pcm[sampleCursor + i])
                            }
                            inBuf.put(byteBuf.array())
                            encoder.queueInputBuffer(inIdx, 0, count * 2, ptsUs, 0)
                            sampleCursor += count
                        }
                    }
                }

                val outIdx = encoder.dequeueOutputBuffer(bufferInfo, 5_000L)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!muxerStarted) {
                        trackIndex = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                } else if (outIdx >= 0) {
                    val outBuf = encoder.getOutputBuffer(outIdx)
                    if (outBuf != null) {
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            bufferInfo.size = 0
                        }
                        if (bufferInfo.size > 0 && muxerStarted) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(trackIndex, outBuf, bufferInfo)
                        }
                    }
                    encoder.releaseOutputBuffer(outIdx, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                }
            }
        } finally {
            try {
                encoder.stop()
                encoder.release()
            } catch (_: Exception) {
            }
            try {
                if (muxerStarted) muxer.stop()
                muxer.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun muxVideoAndAudio(videoFile: File, audioFile: File, outputFile: File) {
        if (outputFile.exists()) outputFile.delete()
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)

            var videoTrack = -1
            for (i in 0 until videoExtractor.trackCount) {
                val fmt = videoExtractor.getTrackFormat(i)
                if (fmt.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    videoExtractor.selectTrack(i)
                    videoTrack = muxer.addTrack(fmt)
                    break
                }
            }

            var audioTrack = -1
            for (i in 0 until audioExtractor.trackCount) {
                val fmt = audioExtractor.getTrackFormat(i)
                if (fmt.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    audioExtractor.selectTrack(i)
                    audioTrack = muxer.addTrack(fmt)
                    break
                }
            }

            muxer.start()
            val buffer = ByteBuffer.allocate(1024 * 1024)
            val info = MediaCodec.BufferInfo()

            if (videoTrack >= 0) {
                while (true) {
                    val sampleSize = videoExtractor.readSampleData(buffer, 0)
                    if (sampleSize < 0) break
                    info.offset = 0
                    info.size = sampleSize
                    info.presentationTimeUs = videoExtractor.sampleTime
                    info.flags = videoExtractor.sampleFlags
                    muxer.writeSampleData(videoTrack, buffer, info)
                    videoExtractor.advance()
                }
            }

            if (audioTrack >= 0) {
                while (true) {
                    val sampleSize = audioExtractor.readSampleData(buffer, 0)
                    if (sampleSize < 0) break
                    info.offset = 0
                    info.size = sampleSize
                    info.presentationTimeUs = audioExtractor.sampleTime
                    info.flags = audioExtractor.sampleFlags
                    muxer.writeSampleData(audioTrack, buffer, info)
                    audioExtractor.advance()
                }
            }
        } finally {
            try {
                videoExtractor.release()
            } catch (_: Exception) {
            }
            try {
                audioExtractor.release()
            } catch (_: Exception) {
            }
            try {
                muxer.stop()
                muxer.release()
            } catch (_: Exception) {
            }
        }
    }
}
