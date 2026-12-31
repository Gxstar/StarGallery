package com.gxstar.stargallery.ui.editor

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.gxstar.stargallery.R
import com.gxstar.stargallery.data.model.Photo
import com.gxstar.stargallery.ui.editor.crop.CropGeometryOps
import com.gxstar.stargallery.ui.editor.crop.NormRect
import com.gxstar.stargallery.ui.editor.lut.Lut3D
import com.gxstar.stargallery.ui.editor.lut.LutAtlasData
import com.gxstar.stargallery.ui.editor.lut.LutEntry
import com.gxstar.stargallery.ui.editor.lut.LutImportResult
import com.gxstar.stargallery.ui.editor.lut.LutRepository
import com.gxstar.stargallery.ui.editor.model.AdjustCategory
import com.gxstar.stargallery.ui.editor.model.AdjustParam
import com.gxstar.stargallery.ui.editor.model.EditAdjustments
import com.gxstar.stargallery.ui.editor.model.EditGeometry
import com.gxstar.stargallery.ui.editor.model.EditState
import com.gxstar.stargallery.ui.editor.model.EditorTool
import com.gxstar.stargallery.ui.editor.model.LutSelection
import com.gxstar.stargallery.ui.editor.render.EditImageDecoder
import com.gxstar.stargallery.ui.editor.render.EditorBitmapOps
import com.gxstar.stargallery.ui.editor.save.EditorSaver
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class PhotoEditorViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    @ApplicationContext private val appContext: Context,
    private val lutRepository: LutRepository,
    private val editorSaver: EditorSaver
) : ViewModel() {

    sealed class EditorEvent {
        data class Toast(val resId: Int, val arg: String? = null) : EditorEvent()
        data class Saved(val newPhotoId: Long) : EditorEvent()
    }

    val photo: Photo? = savedStateHandle.get<Photo>("photo")

    private val _editState = MutableStateFlow(EditState())
    val editState: StateFlow<EditState> = _editState.asStateFlow()

    private val _tool = MutableStateFlow(EditorTool.ADJUST)
    val tool: StateFlow<EditorTool> = _tool.asStateFlow()

    private val _adjustCategory = MutableStateFlow(AdjustCategory.TONE)
    val adjustCategory: StateFlow<AdjustCategory> = _adjustCategory.asStateFlow()

    private val _cropMode = MutableStateFlow(false)
    val cropMode: StateFlow<Boolean> = _cropMode.asStateFlow()

    /** 裁剪态工作几何（实时跟随 overlay / 旋转 / 翻转，确认前不进入状态栈） */
    private val _cropDraft = MutableStateFlow<EditGeometry?>(null)
    val cropDraft: StateFlow<EditGeometry?> = _cropDraft.asStateFlow()

    private val _loading = MutableStateFlow(true)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _loadFailed = MutableStateFlow(false)
    val loadFailed: StateFlow<Boolean> = _loadFailed.asStateFlow()

    private val _previewBitmap = MutableStateFlow<Bitmap?>(null)
    val previewBitmap: StateFlow<Bitmap?> = _previewBitmap.asStateFlow()

    private val _cropFullBitmap = MutableStateFlow<Bitmap?>(null)
    val cropFullBitmap: StateFlow<Bitmap?> = _cropFullBitmap.asStateFlow()

    private val _canUndo = MutableStateFlow(false)
    val canUndo: StateFlow<Boolean> = _canUndo.asStateFlow()

    private val _canRedo = MutableStateFlow(false)
    val canRedo: StateFlow<Boolean> = _canRedo.asStateFlow()

    private val _saving = MutableStateFlow(false)
    val saving: StateFlow<Boolean> = _saving.asStateFlow()

    private val _saveProgress = MutableStateFlow(0)
    val saveProgress: StateFlow<Int> = _saveProgress.asStateFlow()

    private val _lutEntries = MutableStateFlow<List<LutEntry>>(emptyList())
    val lutEntries: StateFlow<List<LutEntry>> = _lutEntries.asStateFlow()

    private val _lutAtlas = MutableStateFlow<LutAtlasData?>(null)
    val lutAtlas: StateFlow<LutAtlasData?> = _lutAtlas.asStateFlow()

    /** 缩略图小样切换（照片解码完成）时自增，驱动 LUT 缩略图重建 */
    private val _lutThumbVersion = MutableStateFlow(0)
    val lutThumbVersion: StateFlow<Int> = _lutThumbVersion.asStateFlow()

    private val _events = MutableSharedFlow<EditorEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<EditorEvent> = _events.asSharedFlow()

    private var baseBitmap: Bitmap? = null
    private var lastRenderedGeometry: EditGeometry? = null
    private var previewJob: Job? = null
    private var cropBitmapJob: Job? = null
    private var lutAtlasJob: Job? = null
    private var saveJob: Job? = null

    private val undoStack = ArrayDeque<EditState>()
    private val redoStack = ArrayDeque<EditState>()
    private var gestureStart: EditState? = null
    private var cropEnterState: EditState? = null
    private var cropReturnTool: EditorTool = EditorTool.ADJUST

    init {
        viewModelScope.launch {
            lutRepository.refresh()
            lutRepository.entries.collect { _lutEntries.value = it }
        }
        if (photo == null) {
            _loading.value = false
            _loadFailed.value = true
        } else {
            viewModelScope.launch { loadPreview(photo) }
        }
    }

    private suspend fun loadPreview(photo: Photo) {
        val decoded = withContext(Dispatchers.IO) { EditImageDecoder.decodePreview(appContext, photo) }
        if (decoded == null) {
            _loading.value = false
            _loadFailed.value = true
            return
        }
        baseBitmap = decoded
        // LUT 缩略图使用当前照片的中心方图小样（与设计稿一致），生成前先清掉旧缓存
        withContext(Dispatchers.Default) { lutRepository.setThumbnailSource(decoded) }
        _lutThumbVersion.value = _lutThumbVersion.value + 1
        _previewBitmap.value = decoded
        lastRenderedGeometry = EditGeometry()
        _loading.value = false
        if (_cropMode.value) scheduleCropBitmap(_cropDraft.value ?: EditGeometry())
    }

    // ---------------------------------------------------------------------------------------------
    // 面板 / 分类切换
    // ---------------------------------------------------------------------------------------------

    /** 裁剪框/旋转/翻转相对进入裁剪时是否有未提交改动 */
    fun isCropDraftDirty(): Boolean = _cropMode.value && _cropDraft.value != cropEnterState?.geometry

    fun selectTool(tool: EditorTool) {
        // 裁剪态无改动：直接退出裁剪并切到目标工具（等价于丢弃一份空草稿，不产生撤销记录）。
        // 有改动时由此处直接返回，由界面弹「应用 / 放弃 / 继续裁剪」确认，绝不隐式提交裁剪。
        if (_cropMode.value) {
            if (isCropDraftDirty()) return
            cancelCrop()
        }
        _tool.value = tool
    }

    /** 裁剪确认「应用裁剪」：提交当前裁剪（一次可撤销操作）并切到目标工具 */
    fun applyCropAndSelectTool(tool: EditorTool) {
        if (_cropMode.value) confirmCrop()
        _tool.value = tool
    }

    /** 裁剪确认「放弃裁剪」：丢弃裁剪草稿并切到目标工具 */
    fun discardCropAndSelectTool(tool: EditorTool) {
        if (_cropMode.value) cancelCrop()
        _tool.value = tool
    }

    fun selectAdjustCategory(category: AdjustCategory) {
        _adjustCategory.value = category
    }

    // ---------------------------------------------------------------------------------------------
    // 参数调整（滑杆实时预览；抬手才入撤销栈）
    // ---------------------------------------------------------------------------------------------

    fun beginGesture() {
        if (gestureStart == null) gestureStart = _editState.value
    }

    fun onAdjustValueChanged(param: AdjustParam, value: Float, finished: Boolean) {
        val cur = _editState.value
        val adj = cur.adjustments.with(param, value)
        if (gestureStart == null) gestureStart = cur
        if (adj != cur.adjustments) {
            _editState.value = cur.copy(adjustments = adj)
        }
        if (finished) endGesture()
    }

    fun endGesture() {
        val start = gestureStart ?: return
        gestureStart = null
        val cur = _editState.value
        if (cur != start) {
            pushUndo(start)
            redoStack.clear()
            updateHistoryFlags()
        }
    }

    fun resetCurrentPanel() {
        when (_tool.value) {
            EditorTool.ADJUST -> commit(_editState.value.copy(adjustments = EditAdjustments()))
            EditorTool.LUT -> commit(_editState.value.copy(lut = null))
            else -> Unit
        }
    }

    private fun commit(newState: EditState) {
        val old = _editState.value
        if (newState == old) return
        pushUndo(old)
        redoStack.clear()
        _editState.value = newState
        updateHistoryFlags()
        afterStateReplaced(old, newState)
    }

    private fun afterStateReplaced(old: EditState, new: EditState) {
        if (old.lut?.id != new.lut?.id) {
            _lutAtlas.value = null
            syncLutAtlas(new.lut)
        }
        if (old.geometry != new.geometry) {
            schedulePreviewUpdate(new.geometry)
        }
    }

    fun undo() {
        val prev = undoStack.removeLastOrNull() ?: return
        val cur = _editState.value
        redoStack.addLast(cur)
        _editState.value = prev
        updateHistoryFlags()
        afterStateReplaced(cur, prev)
    }

    fun redo() {
        val next = redoStack.removeLastOrNull() ?: return
        val cur = _editState.value
        undoStack.addLast(cur)
        _editState.value = next
        updateHistoryFlags()
        afterStateReplaced(cur, next)
    }

    private fun pushUndo(state: EditState) {
        undoStack.addLast(state)
        while (undoStack.size > MAX_HISTORY) undoStack.removeFirst()
    }

    private fun updateHistoryFlags() {
        _canUndo.value = undoStack.isNotEmpty()
        _canRedo.value = redoStack.isNotEmpty()
    }

    // ---------------------------------------------------------------------------------------------
    // 预览位图（几何变化时后台重建；调色不重建位图）
    // ---------------------------------------------------------------------------------------------

    private fun schedulePreviewUpdate(geometry: EditGeometry) {
        val base = baseBitmap ?: return
        if (geometry == lastRenderedGeometry) return
        lastRenderedGeometry = geometry
        previewJob?.cancel()
        previewJob = viewModelScope.launch {
            val bmp = withContext(Dispatchers.Default) { EditorBitmapOps.applyGeometry(base, geometry) }
            _previewBitmap.value = bmp
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 裁剪模式
    // ---------------------------------------------------------------------------------------------

    fun enterCropMode() {
        if (_cropMode.value || _loading.value || baseBitmap == null) return
        val cur = _editState.value
        cropEnterState = cur
        cropReturnTool = if (_tool.value == EditorTool.LUT) EditorTool.LUT else EditorTool.ADJUST
        _cropDraft.value = cur.geometry
        _cropMode.value = true
        scheduleCropBitmap(cur.geometry)
    }

    private fun scheduleCropBitmap(draft: EditGeometry) {
        val base = baseBitmap ?: return
        cropBitmapJob?.cancel()
        cropBitmapJob = viewModelScope.launch {
            val bmp = withContext(Dispatchers.Default) { EditorBitmapOps.applyDisplayOnly(base, draft) }
            _cropFullBitmap.value = bmp
        }
    }

    fun onCropRectChanged(rect: NormRect) {
        val draft = _cropDraft.value ?: return
        _cropDraft.value = CropGeometryOps.withCrop(draft, rect)
    }

    fun cropRotate90() {
        val draft = _cropDraft.value ?: return
        val next = CropGeometryOps.rotate90(draft)
        _cropDraft.value = next
        scheduleCropBitmap(next)
    }

    fun cropFlipHorizontal() {
        val draft = _cropDraft.value ?: return
        val next = CropGeometryOps.flipHorizontal(draft)
        _cropDraft.value = next
        scheduleCropBitmap(next)
    }

    fun cropFlipVertical() {
        val draft = _cropDraft.value ?: return
        val next = CropGeometryOps.flipVertical(draft)
        _cropDraft.value = next
        scheduleCropBitmap(next)
    }

    /** 裁剪态重置：几何回到初始（旋转/翻转/裁剪全部还原），不改其它调整 */
    fun cropResetGeometry() {
        val draft = _cropDraft.value ?: return
        val reset = EditGeometry()
        if (draft.quarterTurns == 0 && !draft.flipH && !draft.flipV) {
            // 仅裁剪框被改过：保留当前显示方向，还原裁剪框
            _cropDraft.value = draft.copy(cropLeft = 0f, cropTop = 0f, cropRight = 1f, cropBottom = 1f)
        } else {
            _cropDraft.value = reset
            scheduleCropBitmap(reset)
        }
    }

    fun cancelCrop() {
        if (!_cropMode.value) return
        _cropMode.value = false
        _cropDraft.value = null
        cropEnterState = null
        // 画布恢复为进入裁剪前的几何（_editState 从未在裁剪期变更，无需回滚）
        val geo = _editState.value.geometry
        if (lastRenderedGeometry != geo) {
            lastRenderedGeometry = null
            schedulePreviewUpdate(geo)
        }
    }

    fun confirmCrop() {
        if (!_cropMode.value) return
        val draft = _cropDraft.value ?: return
        val before = cropEnterState ?: _editState.value
        _cropMode.value = false
        _cropDraft.value = null
        cropEnterState = null
        val newState = before.copy(geometry = draft)
        if (newState.geometry != before.geometry) {
            // 确认裁剪作为一次独立操作入撤销栈（裁剪期间的中间态不入栈）
            val cur = _editState.value
            if (cur == before) {
                pushUndo(before)
                redoStack.clear()
                _editState.value = newState
                updateHistoryFlags()
                afterStateReplaced(before, newState)
            } else {
                commit(newState)
            }
        }
        _tool.value = cropReturnTool
    }

    // ---------------------------------------------------------------------------------------------
    // LUT
    // ---------------------------------------------------------------------------------------------

    fun selectLut(entry: LutEntry?) {
        val cur = _editState.value
        val newSelection = entry?.let { e ->
            val keepStrength = cur.lut?.takeIf { it.id == e.id }?.strength ?: 1f
            LutSelection(e.id, e.name, keepStrength)
        }
        commit(cur.copy(lut = newSelection))
    }

    fun onLutStrengthChanged(valuePercent: Float, finished: Boolean) {
        val cur = _editState.value
        val lut = cur.lut ?: return
        if (gestureStart == null) gestureStart = cur
        val newStrength = (valuePercent / 100f).coerceIn(0f, 1f)
        if (newStrength != lut.strength) {
            _editState.value = cur.copy(lut = lut.copy(strength = newStrength))
        }
        if (finished) endGesture()
    }

    private fun syncLutAtlas(selection: LutSelection?) {
        lutAtlasJob?.cancel()
        if (selection == null) {
            _lutAtlas.value = null
            return
        }
        lutAtlasJob = viewModelScope.launch {
            val entry = _lutEntries.value.firstOrNull { it.id == selection.id }
            if (entry == null) {
                // 列表可能尚未加载完成，等下一次列表刷新后再试
                lutRepository.refresh()
                val retry = lutRepository.entries.value.firstOrNull { it.id == selection.id }
                if (retry == null) {
                    if (_editState.value.lut?.id == selection.id) {
                        _editState.value = _editState.value.copy(lut = null)
                    }
                    return@launch
                }
                val atlas = lutRepository.atlasFor(retry)
                if (_editState.value.lut?.id == selection.id) _lutAtlas.value = atlas
                return@launch
            }
            val atlas = lutRepository.atlasFor(entry)
            if (_editState.value.lut?.id == selection.id) _lutAtlas.value = atlas
        }
    }

    suspend fun lutThumbnail(entry: LutEntry): Bitmap? = lutRepository.thumbnailFor(entry)

    fun originalLutThumbnail(): Bitmap = lutRepository.originalThumbnail()

    /** upright 源图宽高比（用于裁剪面板「原始」比例） */
    fun originalAspectRatio(): Float? {
        val base = baseBitmap ?: return null
        return if (base.height > 0) base.width.toFloat() / base.height else null
    }

    fun importLut(uri: Uri, suggestedName: String?) {
        viewModelScope.launch {
            when (val result = lutRepository.importCube(uri, suggestedName)) {
                is LutImportResult.Success -> {
                    _events.emit(EditorEvent.Toast(R.string.editor_lut_imported, result.entry.name))
                    selectLut(result.entry)
                }
                is LutImportResult.Failure -> {
                    _events.emit(EditorEvent.Toast(R.string.editor_lut_import_failed))
                }
            }
        }
    }

    fun deleteLut(entry: LutEntry) {
        if (entry.builtin) return
        viewModelScope.launch {
            val removed = lutRepository.deleteCustom(entry)
            if (removed) {
                if (_editState.value.lut?.id == entry.id) {
                    commit(_editState.value.copy(lut = null))
                }
                _events.emit(EditorEvent.Toast(R.string.editor_lut_deleted, entry.name))
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 保存
    // ---------------------------------------------------------------------------------------------

    fun save() {
        val p = photo ?: return
        if (_saving.value) return
        val state = _editState.value
        _saving.value = true
        _saveProgress.value = 0
        saveJob = viewModelScope.launch {
            var cancelled = false
            try {
                val lutSelection = state.lut
                var entry = lutSelection?.let { sel -> _lutEntries.value.firstOrNull { it.id == sel.id } }
                if (lutSelection != null && entry == null) {
                    lutRepository.refresh()
                    entry = lutRepository.entries.value.firstOrNull { it.id == lutSelection.id }
                }
                val lut: Lut3D? = entry?.let { lutRepository.loadLut(it) }
                // 保存时 LUT 图集可能尚未加载完成（刚选完立即点完成）：这里显式等待/获取
                val atlas = if (lutSelection != null && entry != null) {
                    _lutAtlas.value ?: lutRepository.atlasFor(entry)
                } else {
                    null
                }
                val result = editorSaver.save(p, state, lut, atlas) { progress ->
                    _saveProgress.value = progress
                }
                when (result) {
                    is EditorSaver.Result.Saved -> {
                        _events.emit(EditorEvent.Saved(result.newPhotoId))
                    }
                    is EditorSaver.Result.Failed -> {
                        _events.emit(EditorEvent.Toast(R.string.save_failed))
                    }
                    is EditorSaver.Result.Cancelled -> {
                        cancelled = true
                    }
                }
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            } finally {
                _saving.value = false
                _saveProgress.value = 0
                if (cancelled) {
                    withContext(NonCancellable) {
                        _events.emit(EditorEvent.Toast(R.string.editor_save_cancelled))
                    }
                }
            }
        }
    }

    fun cancelSave() {
        saveJob?.cancel()
    }

    companion object {
        private const val MAX_HISTORY = 50
    }
}
