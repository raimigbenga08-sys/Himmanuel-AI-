package com.example.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

class LocalMediaStore(private val context: Context) {

    private fun projectDir(projectId: String): File {
        val safeId = projectId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
        return File(context.filesDir, "projects/$safeId").apply { mkdirs() }
    }

    fun sceneImageFile(projectId: String, sceneIndex: Int): File =
        File(projectDir(projectId), "scene_${sceneIndex}.jpg")

    fun videoOutputFile(projectId: String): File =
        File(projectDir(projectId), "reelcraft_${projectId}.mp4")

    fun hasRenderedVideo(projectId: String): Boolean {
        val file = videoOutputFile(projectId)
        return file.exists() && file.length() > 1024L
    }

    suspend fun saveSceneBitmap(projectId: String, sceneIndex: Int, bitmap: Bitmap): File =
        withContext(Dispatchers.IO) {
            val file = sceneImageFile(projectId, sceneIndex)
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
            }
            file
        }

    suspend fun loadSceneBitmap(projectId: String, sceneIndex: Int): Bitmap? =
        withContext(Dispatchers.IO) {
            val file = sceneImageFile(projectId, sceneIndex)
            if (!file.exists()) return@withContext null
            BitmapFactory.decodeFile(file.absolutePath)
        }

    suspend fun deleteProjectFiles(projectId: String) = withContext(Dispatchers.IO) {
        projectDir(projectId).deleteRecursively()
    }

    fun getShareableVideoUri(projectId: String): Uri? {
        val file = videoOutputFile(projectId)
        if (!file.exists()) return null
        return FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
    }

    suspend fun exportVideoToGallery(projectId: String, title: String): Result<Uri> =
        withContext(Dispatchers.IO) {
            try {
                val sourceFile = videoOutputFile(projectId)
                if (!sourceFile.exists() || sourceFile.length() == 0L) {
                    return@withContext Result.failure(
                        IllegalStateException("No rendered video file found for this project.")
                    )
                }

                val safeTitle = title.replace(Regex("[^a-zA-Z0-9_\\- ]"), "").trim()
                    .ifBlank { "ReelCraft_Video" }
                    .replace(" ", "_")
                val fileName = "${safeTitle}_${System.currentTimeMillis()}.mp4"

                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        put(
                            MediaStore.Video.Media.RELATIVE_PATH,
                            "${Environment.DIRECTORY_MOVIES}/ReelCraft"
                        )
                        put(MediaStore.Video.Media.IS_PENDING, 1)
                    }
                }

                val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                } else {
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                }

                val uri = resolver.insert(collection, values)
                    ?: return@withContext Result.failure(
                        IllegalStateException("Could not create MediaStore entry for export.")
                    )

                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(sourceFile).use { input ->
                        input.copyTo(out)
                    }
                } ?: return@withContext Result.failure(
                    IllegalStateException("Could not open MediaStore output stream.")
                )

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val doneValues = ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }
                    resolver.update(uri, doneValues, null, null)
                }

                Result.success(uri)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
}
