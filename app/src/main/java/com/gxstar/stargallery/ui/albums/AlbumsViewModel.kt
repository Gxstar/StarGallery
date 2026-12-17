package com.gxstar.stargallery.ui.albums

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.gxstar.stargallery.data.model.Album
import com.gxstar.stargallery.data.model.AlbumPageData
import com.gxstar.stargallery.data.model.Memory
import com.gxstar.stargallery.data.repository.MediaRepository
import com.gxstar.stargallery.util.ExcludedAlbumManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class AlbumSortMode { COUNT, RECENT }

data class AlbumsUiState(
    val albums: List<Album> = emptyList(),
    val memories: List<Memory> = emptyList(),
    val excludedCount: Int = 0,
    val totalPhotoCount: Int = 0,
    val isLoading: Boolean = true,
    val sortMode: AlbumSortMode = AlbumSortMode.COUNT
)

@HiltViewModel
class AlbumsViewModel @Inject constructor(
    private val mediaRepository: MediaRepository,
    private val excludedAlbumManager: ExcludedAlbumManager
) : ViewModel() {

    private val _pageData = MutableStateFlow<AlbumPageData?>(null)
    private val _isLoading = MutableStateFlow(true)
    private val _sortMode = MutableStateFlow(AlbumSortMode.COUNT)

    val uiState: StateFlow<AlbumsUiState> = combine(
        _pageData,
        excludedAlbumManager.excludedBucketIds,
        _sortMode,
        _isLoading
    ) { data, excludedIds, sortMode, isLoading ->
        val allAlbums = data?.albums.orEmpty()
        val visibleAlbums = allAlbums.filter { it.id !in excludedIds }
        val sortedAlbums = when (sortMode) {
            AlbumSortMode.COUNT -> visibleAlbums.sortedWith(
                compareByDescending<Album> { it.photoCount }.thenByDescending { it.lastTakenAt }
            )
            AlbumSortMode.RECENT -> visibleAlbums.sortedWith(
                compareByDescending<Album> { it.lastTakenAt }.thenByDescending { it.photoCount }
            )
        }
        AlbumsUiState(
            albums = sortedAlbums,
            // 回忆卡片锚点落在被排除相册里的，整卡隐藏，避免点进去看到被过滤内容
            memories = data?.memories.orEmpty().filter { it.anchorBucketId !in excludedIds },
            excludedCount = allAlbums.count { it.id in excludedIds },
            totalPhotoCount = sortedAlbums.sumOf { it.photoCount },
            isLoading = isLoading,
            sortMode = sortMode
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AlbumsUiState())

    fun loadAlbums() {
        viewModelScope.launch {
            _isLoading.value = true
            try {
                _pageData.value = mediaRepository.getAlbumPageData()
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun setSortMode(mode: AlbumSortMode) {
        _sortMode.value = mode
    }

    /** 相册页读取权限被拒时收掉加载态，展示空状态提示而不是一直「正在整理相册」 */
    fun onMediaPermissionDenied() {
        _isLoading.value = false
        _pageData.value = AlbumPageData(albums = emptyList(), memories = emptyList())
    }
}
