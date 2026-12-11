package com.example.data

import android.content.Context
import com.example.R
import com.example.firebase.OperationType
import com.example.firebase.handleFirestoreError
import com.example.model.AspectRatioPreset
import com.example.model.ProjectStatus
import com.example.model.SceneBlueprint
import com.example.model.ScenesCodec
import com.example.model.VideoProject
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

class ProjectRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth
) {
    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        )
    )

    private fun requireUserId(): String =
        auth.currentUser?.uid
            ?: throw IllegalStateException("User must be signed in with Google before accessing Firestore.")

    fun observeProjects(userId: String): Flow<List<VideoProject>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "Signed-in user changed; refusing cross-user read." }
        val path = "users/$uid/projects"
        emitAll(
            db.collection("users").document(uid).collection("projects")
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        VideoProject::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    suspend fun getProject(userId: String, projectId: String): Result<VideoProject?> {
        val path = "users/$userId/projects/$projectId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Signed-in user changed." }
            require(projectId.isNotBlank()) { "Project ID cannot be blank." }
            val snapshot = db.collection("users").document(uid)
                .collection("projects").document(projectId)
                .get()
                .await()
            val project = snapshot.toObject(
                VideoProject::class.java,
                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
            )
            Result.success(project)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.GET, path)
            Result.failure(e)
        }
    }

    suspend fun createProject(
        userId: String,
        title: String,
        prompt: String,
        durationSeconds: Int,
        aspectRatio: AspectRatioPreset,
        visualStyle: String,
        socialCaption: String,
        hashtags: List<String>,
        scenes: List<SceneBlueprint>,
        voiceoverEnabled: Boolean,
        captionsEnabled: Boolean,
        status: ProjectStatus = ProjectStatus.DRAFT
    ): Result<String> {
        var docPath = "users/$userId/projects"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Signed-in user changed; refusing cross-user write." }
            val cleanTitle = title.trim().ifBlank { "Untitled Video" }.take(140)
            val cleanPrompt = prompt.trim().ifBlank { "AI Video" }.take(1000)
            val cleanDuration = durationSeconds.coerceIn(15, 120).toLong()
            val cleanStyle = visualStyle.trim().ifBlank { "Cinematic Realism" }.take(60)
            val cleanCaption = socialCaption.trim().take(1000)
            val cleanTags = hashtags.mapNotNull { tag ->
                val t = tag.trim().take(50)
                if (t.isNotEmpty()) t else null
            }.take(15)
            val boundedScenes = scenes.take(16)
            require(boundedScenes.isNotEmpty()) { "At least one scene is required." }
            val scenesJson = ScenesCodec.encode(boundedScenes)
            require(scenesJson.length <= 32000) { "Storyboard JSON exceeds 32KB limit." }

            val docRef = db.collection("users").document(uid)
                .collection("projects").document()
            docPath = docRef.path

            val payload = mapOf(
                "userId" to uid,
                "title" to cleanTitle,
                "prompt" to cleanPrompt,
                "durationSeconds" to cleanDuration,
                "aspectRatio" to aspectRatio.firestoreValue,
                "visualStyle" to cleanStyle,
                "socialCaption" to cleanCaption,
                "hashtags" to cleanTags,
                "scenesJson" to scenesJson,
                "sceneCount" to boundedScenes.size.toLong(),
                "voiceoverEnabled" to voiceoverEnabled,
                "captionsEnabled" to captionsEnabled,
                "status" to status.firestoreValue,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )

            docRef.set(payload).await()
            Result.success(docRef.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun updateProjectStoryboard(
        userId: String,
        projectId: String,
        title: String,
        prompt: String,
        durationSeconds: Int,
        aspectRatio: AspectRatioPreset,
        visualStyle: String,
        socialCaption: String,
        hashtags: List<String>,
        scenes: List<SceneBlueprint>,
        voiceoverEnabled: Boolean,
        captionsEnabled: Boolean,
        status: ProjectStatus
    ): Result<Unit> {
        val docPath = "users/$userId/projects/$projectId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Signed-in user changed; refusing cross-user write." }
            require(projectId.isNotBlank()) { "Project ID must not be blank." }
            val cleanTitle = title.trim().ifBlank { "Untitled Video" }.take(140)
            val cleanPrompt = prompt.trim().ifBlank { "AI Video" }.take(1000)
            val cleanDuration = durationSeconds.coerceIn(15, 120).toLong()
            val cleanStyle = visualStyle.trim().ifBlank { "Cinematic Realism" }.take(60)
            val cleanCaption = socialCaption.trim().take(1000)
            val cleanTags = hashtags.mapNotNull { tag ->
                val t = tag.trim().take(50)
                if (t.isNotEmpty()) t else null
            }.take(15)
            val boundedScenes = scenes.take(16)
            require(boundedScenes.isNotEmpty()) { "At least one scene is required." }
            val scenesJson = ScenesCodec.encode(boundedScenes)
            require(scenesJson.length <= 32000) { "Storyboard JSON exceeds 32KB limit." }

            val updates = mapOf(
                "title" to cleanTitle,
                "prompt" to cleanPrompt,
                "durationSeconds" to cleanDuration,
                "aspectRatio" to aspectRatio.firestoreValue,
                "visualStyle" to cleanStyle,
                "socialCaption" to cleanCaption,
                "hashtags" to cleanTags,
                "scenesJson" to scenesJson,
                "sceneCount" to boundedScenes.size.toLong(),
                "voiceoverEnabled" to voiceoverEnabled,
                "captionsEnabled" to captionsEnabled,
                "status" to status.firestoreValue,
                "updatedAt" to FieldValue.serverTimestamp()
            )
            db.collection("users").document(uid)
                .collection("projects").document(projectId)
                .update(updates)
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun updateProjectStatus(
        userId: String,
        projectId: String,
        status: ProjectStatus,
        postedPlatform: String? = null
    ): Result<Unit> {
        val docPath = "users/$userId/projects/$projectId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Signed-in user changed; refusing cross-user write." }
            require(projectId.isNotBlank()) { "Project ID must not be blank." }
            val updates = mutableMapOf<String, Any?>(
                "status" to status.firestoreValue,
                "updatedAt" to FieldValue.serverTimestamp()
            )
            if (postedPlatform != null) {
                updates["postedPlatform"] = postedPlatform.trim().take(60)
            }
            @Suppress("UNCHECKED_CAST")
            val nonNullUpdates = updates.filterValues { it != null } as Map<String, Any>
            db.collection("users").document(uid)
                .collection("projects").document(projectId)
                .update(nonNullUpdates)
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteProject(userId: String, projectId: String): Result<Unit> {
        val docPath = "users/$userId/projects/$projectId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Signed-in user changed; refusing cross-user delete." }
            require(projectId.isNotBlank()) { "Project ID must not be blank." }
            db.collection("users").document(uid)
                .collection("projects").document(projectId)
                .delete()
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }
}
