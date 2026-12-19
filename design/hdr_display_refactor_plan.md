# HDR 展示功能重构方案（草案 v1）

> 目标：把详情页 HDR 展示做成「唯一策略、唯一入口、状态可预测」的链路；开关真实生效；窗口色彩模式切换不再引发 LiquidGlass 白屏/闪白等附带问题；不牵动其它已正常的功能。
>
> 本文只做规划，未改业务代码。现状结论来自代码审计 + 真机验证（关闭开关后打开 HDR 黑白图，`dumpsys window` 仍为 `COLOR_MODE_HDR`）。

---

## 1. 范围

**做**
- 详情页图片展示的色彩模式决策与窗口控制（HDR / WIDE / DEFAULT）。
- 设置开关（超动态显示）的语义、持久化、实时生效。
- 解码路径调度（沿用现有解码器实现，重新组织决策与回调）。
- 与窗口色彩模式切换相关的 LiquidGlass 渲染器协调（消除白屏/闪白）。
- HDR 元数据/标签检测的重复与语义问题（可分期）。

**不做（本次不碰）**
- 不更换 / 不升级解码库与版本（Glide 5.0.9、zoomimage 1.6.0、jxl-coder 2.6.1、avif-coder 2.2.1）。
- 不改 Room schema（`PhotoEntity.isHdr` 保留）。
- 不改 LiquidGlass 视觉配方、各页面布局、信息卡毛玻璃实现。
- 不改列表缩略图 / EXIF / 搜索 / 排序 / 多选 / 收藏 / 删除 / 分享逻辑。
- 不新增视频 HDR 展示（视频仍走 ExoPlayer 现状）。

---

## 2. 现状链路与问题

### 2.1 现状链路（关键位置）

| 层 | 位置 | 行为 |
|---|---|---|
| 开关 | `util/HdrDisplayManager.kt` | SharedPreferences `stargallery_prefs` / `hdr_display_enabled`，默认 true，无变更通知 |
| 设置 UI | `ui/settings/SettingsFragment.kt` | `switchHdrDisplay` 读写 HdrDisplayManager，读写本身正确 |
| 传参 | `PhotoDetailFragment.setupViewPager` → `PhotoPagerAdapter` → `createViewHolder` | 传 lambda `{ hdrDisplayManager.isHdrDisplayEnabled }`，仅 load 时读 |
| 解码调度 | `PhotoPageViewHolder.loadImage`（L260 起） | 5 条路：AVIF 自适应 / JPEG·HEIC 候选 probe→原生整图 / JXL 直连 / 大图子采样 / Glide 整图。**只有 `shouldProbeHdr`（L277）读开关** |
| 模式判定 | `PhotoPageViewHolder.colorModeForBitmap`（L650） | `hasGainmap()`/PQ/HLG→HDR；`isWideGamut`→WIDE；**不读开关** |
| 窗口写入 | `PhotoPageViewHolder.applyWindowColorMode`（L671）及 L330/425/478/481/521/628；`isActive` setter（L88，只恢复 HDR 不恢复 WIDE）；`reapplyWindowColorMode`（L692）；`resetWindowColorMode`（L701） | 各自 `Handler.post` 改 `activity.window.colorMode`，无统一状态，无去重 |
| 生命周期 | `PhotoDetailFragment`：内 onResume→reapply（L703）、onPause→复位 DEFAULT+通知（L717）、onDestroyView→clear+复位（L739）；`PhotosFragment`/`AlbumDetailFragment.onResume` 复位 DEFAULT | 复位/恢复分散，开关不参与 |
| 玻璃兜底 | `MainActivity.onPhotoDetailWindowColorModeReset` / `resetBottomGlassRenderers`；`GlassStyler.resetLensRenderer`（反射清 `lensRenderer`） | 仅回主页面时重置底部 nav/search 两个玻璃；详情页内玻璃与切页切换未覆盖 |
| 标签 | `MediaScanner.detectUltraHdr` ×3 调用；`ExifExtractor.detectUltraHdr` 重复实现；`Photo.isUltraHdr` 实为「是否 JPEG」 | 仅 JPEG XMP 找 `hdr-gain-map`；HEIC/AVIF/JXL 的 HDR 无标签 |

### 2.2 已确认问题

1. **开关只约束一条路径**：关闭开关后，JPEG/HEIC HDR 图走普通 Glide 子采样，但 `imageLoadListener` 仍按位图属性（`hasGainmap()`）把窗口切 `COLOR_MODE_HDR`；AVIF/JXL 两条路连 `shouldProbeHdr` 都不经过；`isActive`/`reapplyWindowColorMode` 也不看开关。
2. **开关无实时性**：无偏好变更监听；详情页打开期间切开关不生效。
3. **窗口模式多头写入**：同一时刻 2 个相邻页（offscreenLimit=1）各自解码完成、各自 post 改窗口；切页、recycle、onPause、onResume 互相覆盖；WIDE 与 HDR 恢复策略不对称；模式相同也会重复赋值，导致多次 SurfaceFlinger 重配。
4. **附带玻璃白屏**：`window.colorMode` 每次真实切换都可能让已 attach 的 LiquidGlassView 的 AGSL lensRenderer 录到空内容而持续渲染白块。当前只在「回主页面」重置底部两个玻璃，覆盖不全且是事后补丁。
5. **标签检测不完整/重复**：两份 `detectUltraHdr`；HEIC/AVIF/JXL HDR 无标签；`Photo.isUltraHdr` 命名误导（实为所有 JPEG）。

---

## 3. 设计原则

1. **单一真相源**：有效展示模式 = `f(内容属性, HDR 开关)`，只在一个地方计算。
2. **单一窗口写者**：详情页里只有 `DetailColorModeController` 能写 `window.colorMode`；ViewHolder/Adapter/Fragment 不再各自 post。
3. **内容与策略分离**：`DisplayModeResolver` 只看位图内容（HDR/WIDE/DEFAULT）；`HdrDisplayManager` 策略决定是否放行 HDR。
4. **幂等 + 去重**：目标模式与当前应用模式相同则 no-op；所有状态变更在主线程串行处理。
5. **开关语义显式化**：开关只控制 HDR 动态范围（推荐）；WIDE 色域是否受控作为独立策略开关（见 §4 待确认）。
6. **解码实现保留**：jxl-coder / avif-coder / ImageDecoder / Glide 子采样已被大量样张验证，不重写解码本身，只重写「调度与状态」。
7. **模式变化即协调玻璃**：任何 `appliedMode` 变化（含详情页内翻页 HDR↔SDR、开关切换）统一通知玻璃注册表重置 lensRenderer。

---

## 4. 目标架构

```
PhotoDetailFragment
 ├─ DetailColorModeController         // 唯一写 window.colorMode 的状态机
 │    ├─ 输入: activePageId / pageResolvedModes / resumed / hdrEnabled
 │    ├─ 输出: window.colorMode（去重后）
 │    ├─ onModeChanged → GlassStyler.resetAllAttached() （post 一帧）
 │    └─ onPause → 复位 DEFAULT + 通知 MainActivity（兜底保留）
 ├─ PhotoPagerAdapter / PhotoPageViewHolder   // 只负责显示、手势、缩放、进度
 │    ├─ DecodePlanner.plan(photo, maxDim, hdrEnabled) → 解码路径
 │    ├─ 沿用现有 5 条解码实现
 │    └─ onImageReady(photoId, bitmap) → DisplayModeResolver.from(bitmap) → controller
 ├─ HdrDisplayManager (StateFlow<Boolean>)     // 开关唯一真相源
 └─ GlassStyler（弱引用注册表 + resetLensRenderer）
```

### 4.1 关键类型（草案）

```kotlin
// ui/detail/display/DisplayMode.kt
enum class DisplayMode { DEFAULT, WIDE, HDR }

object DisplayModeResolver {
    /** 只根据位图内容判断：gainmap / PQ / HLG → HDR；isWideGamut → WIDE；否则 DEFAULT */
    fun fromBitmap(bitmap: Bitmap?): DisplayMode

    /** 叠加开关策略后的最终模式：关闭时 HDR 永不出现在结果中 */
    fun applyPolicy(requested: DisplayMode, hdrEnabled: Boolean, allowWide: Boolean = true): DisplayMode
}
```

```kotlin
// util/HdrDisplayManager.kt（保持类名/现有 API 兼容，内部升级）
@Singleton
class HdrDisplayManager @Inject constructor(sharedPreferences: SharedPreferences) {
    // 用 SharedPreferences.OnSharedPreferenceChangeListener 驱动（注意 listener 必须强引用存为成员，
    // SharedPreferencesImpl 内部是 WeakHashMap）
    val enabled: StateFlow<Boolean>
    val isHdrDisplayEnabled: Boolean get() = enabled.value
    fun setHdrDisplayEnabled(enabled: Boolean)   // 写盘，StateFlow 自动发射
}
```

```kotlin
// ui/detail/display/DetailColorModeController.kt
class DetailColorModeController(
    private val activityProvider: () -> Activity?,
    private val hdrManager: HdrDisplayManager,
    private val onHdrPolicyChanged: (enabled: Boolean) -> Unit  // 用于触发当前页重载
) {
    fun onResumed()                                  // resumed=true; applyIfNeeded()
    fun onPaused()                                   // 复位 DEFAULT (若非 DEFAULT 通知 MainActivity)
    fun setActivePage(photoId: Long?)                // 切页：已知模式立刻应用；未知等 onImageReady
    fun onImageReady(photoId: Long, mode: DisplayMode) // 记录并（若为当前页且 resumed）应用
    fun onPageRemoved(photoId: Long)
    fun release()                                    // 清理监听与 handler
    // 内部：resolvedModes: LruCache<Long, DisplayMode>; appliedMode: DisplayMode
    //       applyIfNeeded() 只在 target != applied 时调 window.colorMode
    //       每次 appliedMode 真正变化后 post 一帧调用 GlassStyler.resetAllAttached()
}
```

```kotlin
// ui/detail/display/DecodePlanner.kt
sealed interface DecodePlan {
    object AvifAdaptive : DecodePlan
    object JxlDirect : DecodePlan
    object HdrNativeFull : DecodePlan      // 仅 hdrEnabled && 候选
    object Subsampled : DecodePlan
    object FullImage : DecodePlan
}
fun plan(photo: Photo, maxDimension: Int, hdrEnabled: Boolean): DecodePlan
```

### 4.2 开关语义矩阵（默认推荐策略 A）

| 内容 | 开关开 | 开关关（A：只关 HDR，保留 WIDE，推荐） | 开关关（B：彻底 SDR） |
|---|---|---|---|
| Ultra HDR JPEG（gainmap） | HDR · 原生整图 ImageDecoder | DEFAULT · SDR 子采样（不 probe/不原生 HDR 整图） | DEFAULT |
| HEIC（gainmap / PQ / HLG） | HDR · 原生整图 | DEFAULT · SDR 子采样 | DEFAULT |
| P3 广色域 SDR（JPEG/HEIC/AVIF） | WIDE | WIDE | DEFAULT |
| AVIF HDR（可原生解） | HDR · native；失败回 libavif → WIDE 保底 | DEFAULT（走现有 AVIF 解码但不切 HDR） | DEFAULT |
| JXL 16-bit | WIDE（RGBA_F16） | WIDE | DEFAULT |
| sRGB PNG/JPEG | DEFAULT | DEFAULT | DEFAULT |

> 关闭开关时窗口不得出现 `COLOR_MODE_HDR`，且 HDR 图不再走 `HdrNativeFull`；带 gainmap 的位图在 DEFAULT 窗口下系统不会应用 gainmap。策略 B 仅需把 `allowWide=false`，其余设计不变。
>
> AVIF/JXL 在关闭时的「位图本身仍是 F16/PQ」问题：先用窗口 DEFAULT 兜底（观感为 SDR tone-map）；Phase 3 再实验 `ImageDecoder.setTargetColorSpace(SRGB)` 与 jxl/avif 库的 SDR 配置，实测收益后再开。

### 4.3 状态机规则（DetailColorModeController）

- `targetMode`：
  - `!resumed || activePageId == null` → `DEFAULT`
  - 否则 `resolvedModes[activePageId]` 若存在 → `applyPolicy(mode, hdrEnabled, allowWide)`
  - 若当前页尚未解码完成：保持 `appliedMode` 不变（不提前猜），等 `onImageReady` 后一次切到位（与现状「图片就绪才切」一致，避免额外重配/闪帧）。
- 事件与动作：

| 事件 | 动作 |
|---|---|
| `onResumed` | 若 active 页已有 resolved 模式则立即应用（经策略过滤）；否则保持 DEFAULT 等解码 |
| 切页 `setActivePage` | 更新 active；若目标页已缓存模式且 resumed → 立即应用；否则等待该页 `onImageReady` |
| `onImageReady(photoId, mode)` | 写入 `resolvedModes`；若 `photoId == activePageId && resumed` → 应用 |
| 开关变化 | 重新计算 target：关闭时若 `applied==HDR` 立即切 `DEFAULT`（回落策略 A 下为 WIDE/DEFAULT），并去抖触发当前页按新策略重载；开启时重载当前页以获取 HDR 位图 |
| `onPaused` | 复位 `DEFAULT`；若此前非 DEFAULT 通知 `MainActivity.onPhotoDetailWindowColorModeReset()` |
| `release`（onDestroyView） | 复位 DEFAULT、清理监听/删除缓存、取消 pending 任务 |
| `appliedMode` 发生变化 | 写 `window.colorMode`；post 一帧调用 `GlassStyler.resetAllAttached()` |

- **去重**：`applyIfNeeded()` 比较 `targetMode` 与 `appliedMode`，相同不写窗口（消除重复 SurfaceFlinger 重配）。
- **并发**：全部在主线程；删除 ViewHolder 内 `hdrHandler` 与各 `Handler.post`；controller 内单一 pending 任务（可复用 `Handler` 或 `View.post`）。
- **不留遗留状态**：`lastAppliedColorMode`/`isActive` 里的 HDR 恢复、`reapplyWindowColorMode`/`resetWindowColorMode` 全部删除，状态改由 controller 管理。

---

## 5. 解码调度（保留实现、重排控制）

- `PhotoPageViewHolder.loadImage` 改为：
  ```kotlin
  val hdrEnabled = hdrDisplayManager.isHdrDisplayEnabled
  when (DecodePlanner.plan(photo, maxDimension, hdrEnabled)) { ... 原 5 条实现 ... }
  ```
  每个实现完成后的统一回调：
  ```kotlin
  private fun deliver(photo: Photo, bitmap: Bitmap?) {
      if (bitmap == null) return
      val resolved = DisplayModeResolver.applyPolicy(DisplayModeResolver.fromBitmap(bitmap), hdrEnabled)
      modeController.onImageReady(photo.id, resolved)
      // 仅更新 UI（setImageBitmap / 进度条 / 边界状态）
  }
  ```
- 各解码路径不再调用 `applyWindowColorMode`。
- **关闭开关时的路径约束**：
  - JPEG/HEIC（含 `photo.isHdr`）：`DecodePlan` 直接走 `Subsampled` / `FullImage`，不再 `checkHdrAndLoad`、不再 `HdrNativeFull`。
  - AVIF：仍走 `AvifAdaptive`（格式支持所需），但结果经 `applyPolicy` 过滤；`nativeProbe` 不再影响窗口模式。
  - JXL：仍走 `JxlDirect`，结果经 `applyPolicy` 过滤。
- **HDR 开启时**：保持现路径：AVIF 自适应；JPEG/HEIC 候选 probe → `HdrNativeFull`；非候选 → 子采样/整图；JXL 直连。
- **`PhotoDetailViewModel` / `refreshCurrentPhoto` / `photo_edited`**：重载路径仍走 `bind()`；controller 的 `resolvedModes` 在重载后由 `onImageReady` 覆盖。
- **打开时切换开关的即时重载**：Fragment 监听 `hdrManager.enabled`（`repeatOnLifecycle(STARTED)`）：变化时 `pagerAdapter.reloadActivePage()`（仅当前页，去抖；保留缩略图顶住与取消旧 job），同时 controller 先按策略把窗口切到安全模式。

---

## 6. LiquidGlass 协调（根治白屏/闪白）

- `GlassStyler` 增加**弱引用注册表**：
  - `fun register(glass: LiquidGlassView)`（`apply()` 内自动调用；详情页 6 块自配玻璃在 `setupGlassOverlays` 内显式调用）
  - `fun resetAllAttached()`：遍历已 attach 且 `isShown` 的注册视图，逐个 `resetLensRenderer()`（已有反射实现；失败只打日志）
- `DetailColorModeController` 在 `appliedMode` 真正变化后 `post` 到下一帧调用 `resetAllAttached()`（合并同一帧多次变化）。
- `MainActivity` 现有 `pendingBottomGlassReset` 作为「离开详情回主页面」兜底保留（无副作用），或改为由 controller 统一通知；先保留。
- 这样覆盖的窗口模式变化场景：详情内 HDR↔SDR↔WIDE 翻页、开关切换、onPause/onResume、退出复位、主题/旋转重建。
- 详情页 6 块玻璃与底部 dock 2 块玻璃均纳入注册表；信息卡不使用 LiquidGlass，不受影响。

---

## 7. 文件改动清单

**新增**
- `ui/detail/display/DisplayMode.kt`（枚举 + Resolver + 策略过滤）
- `ui/detail/display/DetailColorModeController.kt`（状态机 + 玻璃协调通知）
- `ui/detail/display/DecodePlanner.kt`（解码路径决策）
- `data/local/hdr/HdrDetector.kt`（Phase 3：合并两份 detectUltraHdr；可选扩展 HEIC/AVIF 标签）

**修改**
- `util/HdrDisplayManager.kt`：StateFlow + 变更监听；保留 `isHdrDisplayEnabled`/`setHdrDisplayEnabled` 兼容
- `ui/detail/PhotoPageViewHolder.kt`：删除 `hdrDisplayEnabled` lambda、`ColorMode`、`colorModeForBitmap`、`applyWindowColorMode`、`isActive` 色彩逻辑、`reapplyWindowColorMode`、`resetWindowColorMode`、`hdrHandler`；构造参数改收 controller；`loadImage` 使用 `DecodePlanner`；各路径统一 `deliver()`
- `ui/detail/PhotoPagerAdapter.kt`：不再传 `hdrDisplayEnabled`；`activePosition` 变更回调到 controller；提供 `reloadActivePage()` / `getViewHolder(position)` 清理
- `ui/detail/PhotoDetailFragment.kt`：创建并接线 controller（onResume/onPause/onDestroyView、page change、切页、删除）；监听 `hdrManager.enabled` 即时重载；删除 `reapplyWindowColorMode` 调用
- `ui/common/GlassStyler.kt`：注册表 + `resetAllAttached()`（保留 `resetLensRenderer`）
- `MainActivity.kt`：保持兜底；视 controller 通知是否完全覆盖再决定是否精简
- Phase 3 才动：`MediaScanner.kt`、`ExifExtractor.kt`、`data/model/Photo.kt`（`isUltraHdr` 语义）、`PhotoInfoBottomSheet.kt` / `PhotoGridViewHolder.kt`（标签展示如需调整）
- 保留但需观察：`PhotosFragment.kt` / `AlbumDetailFragment.kt` 的 onResume 复位 DEFAULT（安全网，重构后若确认冗余再删）

**不动**
`libs.versions.toml` 与依赖、`PhotoEntity`/Room、`layout_*`、玻璃参数、`FrostedBackdropDrawable`、信息卡逻辑、`ThumbnailManager`、`AvifRegionDecoder`、视频/GIF 路径。

---

## 8. 分阶段实施

### Phase 0 — 基线与测试骨架
- 记录当前各格式的 logcat 加载路径与窗口模式（作为对照）。
- 为 `DisplayModeResolver.applyPolicy`、`DecodePlanner`、controller 状态机补单元测试（纯 JVM/fake）。
- 保存当前截图（列表、HDR/SDR/WIDE 详情、信息卡、夜间）作为回归对照。

### Phase 1 — 策略生效（低风险，先修开关）
1. `HdrDisplayManager` 升 StateFlow + 监听。
2. 新增 `DisplayModeResolver`（含 `applyPolicy`）。
3. `PhotoPageViewHolder` 所有 `colorModeForBitmap(...)` 结果经过 `applyPolicy`；`isActive`/`reapplyWindowColorMode` 删除或过滤；关闭时 `DecodePlanner` 不再走 `HdrNativeFull`。
4. 详情页监听开关变化，当前页重载。
- 验收：关闭开关后任意 HDR 图详情 `dumpsys window` 无 `COLOR_MODE_HDR`；开启正常；开关即时生效。

### Phase 2 — 状态机收口 + 玻璃协调
1. 新增 `DetailColorModeController`，接管所有窗口写入与生命周期。
2. 迁移 Fragment / Adapter / ViewHolder；删除 VH 内 `hdrHandler` 与色彩方法。
3. `GlassStyler` 注册表 + 模式变化 post 重置；详情页 6 块玻璃注册。
4. 回归翻页（HDR↔SDR↔WIDE）、信息卡→返回、切后台、主题/旋转、相册入口。
- 验收：窗口模式与状态机一致、无互相覆盖；主页面 dock 与详情页玻璃不再白屏/闪白；回列表底部导航正常。

### Phase 3 — 解码规划显式化 + 标签整理
1. `DecodePlanner` 落地，`loadImage` 分支收敛（解码实现保持原样）。
2. 关闭 HDR 时 SDR 解码配置实验（`ImageDecoder.setTargetColorSpace(SRGB)`；jxl/avif 配置能力确认），有效再启用，否则维持窗口 DEFAULT 兜底。
3. 合并 `MediaScanner`/`ExifExtractor` 的 `detectUltraHdr` 为 `HdrDetector`；修正 `Photo.isUltraHdr` 的命名/语义（仅作为 JPEG 格式判断），扫描逻辑行为不变。
4. 可选：HEIC/AVIF/JXL 的 HDR 标签扩展（先评估扫描性能，必要时后置单独做）。
- 验收：现有格式全部可显示、可缩放、子采样正常；开关矩阵全部符合 §4.2。

### Phase 4 — 打磨与回归
- 日志分级（保留现 `PhotoPage` 关键日志或统一前缀）。
- 全量真机回归矩阵 + 截图存档。
- 每个 Phase 独立提交，可单独 revert。

---

## 9. 回归测试矩阵

**格式 × 开关**
- Ultra HDR JPEG（22:16 黑白图等现成样张）、HEIC（P3 / gainmap / PQ / HLG）、AVIF（4:2:0、4:4:4）、JXL（16-bit）、普通 P3 JPEG/HEIC、sRGB PNG、大图（≥2000 / ≥4096）、RAW、视频、GIF。
- 开关开/关各测一轮；关闭时重点验证 `dumpsys window` 无 `COLOR_MODE_HDR`，开启时 HDR 图有高亮且 SDR 图不误切。

**交互路径**
- 直接进入；左右滑 HDR↔SDR↔WIDE 多轮；快速连续滑；胶片条跳转；打开/关闭信息卡；删除当前照片 / 最后一张；编辑保存（`photo_edited`）；切后台再回；系统深浅色切换；主题切换；横竖屏旋转；从相册详情进入；设置页切换开关（列表打开时 / 详情打开时）；退出到列表。

**硬性验收**
- 关闭开关：任意路径不出现 `COLOR_MODE_HDR`；开关状态跨重进、跨页面保持正确。
- 开启开关：HDR 图正确 HDR；SDR 图维持 DEFAULT；WIDE 图色彩正确；切页无残留模式。
- 列表底部导航玻璃、详情页顶/底栏玻璃：全部路径切换后不白、不闪白、无冻结。
- 无新增崩溃/ANR；缩放/子采样、视频/GIF、信息卡、EXIF、收藏/删除、搜索/筛选行为不变。

---

## 10. 风险与缓解

| 风险 | 缓解 |
|---|---|
| 切页时序变化导致闪烁/首帧异常 | controller 保持「图片就绪才切」；仅在 `target != applied` 时写；缩略图预热保留；真机逐帧检查 |
| 开关即时重载闪一下 / 解码耗时 | 保留缩略图顶住、取消旧 job、去抖（仅当前页） |
| 关闭 HDR 后 AVIF/JXL 位图仍高位深 | 先保证窗口 DEFAULT（系统 SDR tone-map）；Phase 3 实验 SDR 目标色域/配置后再决定是否加强 |
| 反射访问库私有 `lensRenderer` | 已在用；封装在 `GlassStyler`，失败仅日志；升级库时需复核字段 |
| 玻璃重置造成性能抖动 | 只在模式真实变化后重置一次（合并同帧），不是每页都重置 |
| 标签检测扩展影响扫描性能 | 后置独立评估；主链路不依赖标签 |
| 误伤其它功能 | 不改 UI/DB/Gradle/解码库；分阶段提交与回归矩阵 |

---

## 11. 待确认决策（实施前拍板）

1. **关闭「超动态显示」时 WIDE 广色域如何处理？**
   - **A（推荐）**：只关 HDR 动态范围，P3/宽色域仍走 `WIDE_COLOR_GAMUT`（色彩准确，HDR 高亮不再出现）。
   - **B**：关闭即全部回到 SDR，窗口恒 `DEFAULT`（P3 也会按 sRGB 显示）。
2. **详情页打开期间切换开关**：是否立即重载当前页使画面按新策略重新解码？（推荐：是；关闭时先立刻切窗口，再重载）
3. **HDR 标签检测（HEIC/AVIF/JXL）**：本次一起做，还是主链路重构完成后单独做？（推荐：后置，避免扩大扫描性能影响面）

---

*（方案完）*

---

## 12. 实施状态（2026-12-19，已完成代码重构，待真机回归）

已确认决策：**开关语义 A**（只关 HDR 动态范围，保留 WIDE 广色域）；**详情页开关变化即时重载当前页/已加载页**；**HDR 标签扩展（HEIC/AVIF/JXL）后置，本次不做**。

已完成（本地编译通过 + `testDebugUnitTest` 通过）：
- 新增 `ui/detail/display/DisplayMode.kt`（DisplayMode / DisplayTraits / DisplayModeResolver）
- 新增 `ui/detail/display/DecodePlanner.kt`（解码路径选择，纯逻辑）
- 新增 `ui/detail/display/DetailColorModeController.kt`（唯一窗口色彩模式写者 + 玻璃重置协调）
- 新增 `data/local/hdr/HdrDetector.kt`（合并 MediaScanner / ExifExtractor 的重复检测）
- 改造 `HdrDisplayManager`（StateFlow + SharedPreferences 监听，保持旧 API 兼容）
- 改造 `PhotoPageViewHolder`（删除内嵌 ColorMode/hdrHandler/reapply/reset；只上报解码位图；视频/GIF 上报 DEFAULT；新增 reload）
- 改造 `PhotoPagerAdapter`（接入 modeController、activePosition 同步、reloadAllLoadedPages、删除/淘汰页通知）
- 改造 `PhotoDetailFragment`（控制器接线、onResume/onPause/onDestroyView、开关实时监听、玻璃注册、删除后同步）
- 改造 `GlassStyler`（弱引用注册表 + `resetAllAttached()`）
- 精简 `MainActivity`（移除上一轮的 pendingBottomGlassReset 兜底，改由控制器统一负责）
- `Photo.isUltraHdr` 更名为 `isJpeg`（仅格式语义）
- 新增单测 `DisplayModeResolverTest`、`DecodePlannerTest`

待办：连回真机后按 §9 回归矩阵验证（开关开/关 × 格式 × 切页/信息卡/返回/后台/主题/旋转），重点确认关闭开关时 `dumpsys window` 不再出现 `COLOR_MODE_HDR`、底部导航与详情页玻璃无白屏/闪白。
