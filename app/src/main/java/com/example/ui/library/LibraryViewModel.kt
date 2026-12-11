package com.example.ui.library

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.LocalMediaStore
import com.example.data.ProjectRepository
import com.example.model.ProjectStatus
import com.example.model.VideoProject
import com.google.firebase.Timestamp
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

private const val TAG = "LibraryViewModel"

sealed interface LibraryUiState {
    data object Loading : LibraryUiState
    data class Success(
        val projects: List<VideoProject>,
        val videosThisWeek: Int,
        val postedThisWeek: Int
    ) : LibraryUiState
    data class Error(val message: String) : LibraryUiState
}

class LibraryViewModel(
    private val repository: ProjectRepository,
    private val mediaStore: LocalMediaStore,
    private val currentUserId: String
) : ViewModel() {

    private val _actionError = MutableStateFlow<String?>(null)
    val actionError: StateFlow<String?> = _actionError

    val uiState: StateFlow<LibraryUiState> = repository.observeProjects(currentUserId)
        .map<List<VideoProject>, LibraryUiState> { projects ->
            val sevenDaysAgoMillis = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7)
            val thisWeekProjects = projects.filter { proj ->
                val ts = proj.createdAt ?: Timestamp.now()
                ts.toDate().time >= sevenDaysAgoMillis
            }
            val postedCount = thisWeekProjects.count {
                it.projectStatus() == ProjectStatus.POSTED
            }
            LibraryUiState.Success(
                projects = projects,
                videosThisWeek = thisWeekProjects.size,
                postedThisWeek = postedCount
            )
        }
        .catch { error ->
            val firestoreError = generateSequence(error) { it.cause }
                .filterIsInstance<FirebaseFirestoreException>()
                .firstOrNull()
            if (firestoreError == null && error is CancellationException) throw error
            val rootError = firestoreError ?: error
            Log.w(TAG, "Error observing video projects", rootError)
            emit(LibraryUiState.Error(rootError.localizedMessage ?: "Failed to load your projects."))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000L),
            initialValue = LibraryUiState.Loading
        )

    fun clearActionError() {
        _actionError.value = null
    }

    fun deleteProject(projectId: String) {
        viewModelScope.launch {
            val res = repository.deleteProject(currentUserId, projectId)
            if (res.isSuccess) {
                mediaStore.deleteProjectFiles(projectId)
            } else {
                _actionError.value = res.exceptionOrNull()?.localizedMessage ?: "Failed to delete project."
            }
        }
    }

    fun markProjectPosted(projectId: String, platform: String) {
        viewModelScope.launch {
            val res = repository.updateProjectStatus(
                userId = currentUserId,
                projectId = projectId,
                status = ProjectStatus.POSTED,
                postedPlatform = platform
            )
            if (res.isFailure) {
                _actionError.value = res.exceptionOrNull()?.localizedMessage ?: "Failed to update posting status."
            }
        }
    }
}
