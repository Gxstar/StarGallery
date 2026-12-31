# 图片详情页编辑功能改造方案 v2：裁切旋转 + 明度/色彩调整 + LUT

> 状态：方案已按确认意修订，**视觉稿已出（`design/photo_editor_mockup.html` / `.png`）**，未改任何业务代码
> 适用分支：当前 `StarGallery`（`minSdk 35 / compileSdk 37 / targetSdk 36`，ViewBinding + Navigation + Hilt + Room，无 Compose）
> 已确认：只输出 SDR；编辑页底色按"深色中性画布 + 面板跟随主题"；LUT 有内置且支持导入 `.cube`；功能含基础裁切旋转、明度调整、色度调整、LUT 应用

---

## 0. 一句话结论

现有"编辑"= 调一下 UCrop 的现成裁剪 Activity，把结果另存成 `EDIT_*.jpg` 新副本，风格和功能都不归我们管。改造方向：**在详情页后新增一个自研全屏编辑页（新增 Navigation destination，不动详情页渲染/网格/扫描任何链路）**，在一个页面里提供三个工具——**「裁剪」「调整」「LUT」**：

- **裁剪**：自研裁剪交互（自由/预设比例 + 90° 旋转 + 水平/垂直翻转），**彻底替代 UCrop**（上线稳定后删依赖、Manifest 声明、旧裁剪代码）；
- **调整**：**明度**（曝光/对比度/高光/阴影/白色/黑色）+ **色彩**（饱和度/自然饱和度/色温/色调），AGSL 实时预览；
- **LUT**：内置 6~8 个自研风格 + 导入 `.cube`（3D/1D）、强度滑块、缩略图列表、长按删除。

保存仍走现有「MediaStore 占位 → finalize → EXIF 拷贝修正 → 入库」模式，统一输出 SDR sRGB 新副本，原图与其他功能零影响。

---

## 1. 现状盘点

### 1.1 现有调用链（证据均来自当前代码）

| 环节 | 位置 | 实际行为 |
|---|---|---|
| 入口 | `PhotoDetailFragment.kt:410-411` | `btnEdit`（竖屏三键胶囊）、`btnDockEdit`（横屏单行 Dock）都调 `startEditCurrentPhoto()` |
| 拦截 | `PhotoDetailFragment.kt:435-446` | 仅拦截 `isRaw`、`isVideo`（GIF 没拦，会误进 UCrop） |
| 启动 | `PhotoDetailFragment.kt:448-461` | `UCrop.of(photo.uri, cache/crop_*.jpg).start(requireContext(), cropLauncher)`，白底黑字工具栏 + `Theme.AppCompat.Light.NoActionBar` 的独立 Activity（`AndroidManifest.xml:55`） |
| 回调 | `PhotoDetailFragment.kt:122-130` | 拿到裁剪临时文件后进确认弹窗 |
| 确认保存 | `PhotoDetailFragment.kt:464-512` | `copyAllExif` → `MediaRepository.createImageCopyPlaceholder(photo)`（新建同相册 `EDIT_<ts>.jpg`，`IS_PENDING=1`）→ 流拷贝 → `finalizeImageCopy` → `saved` 则 `refreshCurrentPhoto()` |
| 回传结果 | `PhotoDetailFragment.kt:168-170` | 监听了 `"photo_edited"` fragment result，但**全工程没有任何发送方**（遗留的空管线） |
| 依赖 | `app/build.gradle.kts:150`、`libs.versions.toml:79,155` | 只有 `yalantis:ucrop:2.2.11`，没有任何滤镜/LUT/图像处理库 |
| 详情大图渲染 | `PhotoPageViewHolder.kt` | `GlideZoomImageView` + `DecodePlanner` 决策（JXL/AVIF/子采样/整图），HDR 由 `DetailColorModeController` 管 |
| 新图入库 | `MediaScanner.kt:446` | `syncSpecificPhotos(ids)` → `syncItems` 写入 Room，post-process 生成缩略图 + 异步 EXIF |

### 1.2 现状问题清单

1. **能力不对口**：只有裁剪/旋转/翻转，没有明度、色彩、LUT。
2. **UI 是借来的**：UCrop 白底黑字 Activity 和项目液态玻璃浮动控件完全割裂；图标、字体、弹窗都不是一套设计语言。
3. **保存后新图"凭空出现"**：`createImageCopyPlaceholder` 生成新 MediaStore 条目（新 `_ID`），但详情页只调 `refreshCurrentPhoto()` 重读**原** photo id 的 Room 记录，新图要等下次扫描才进 Room/网格；详情页 pager 永远不知道新图存在。
4. **GIF 漏网**：`startEditCurrentPhoto()` 只拦 RAW/视频，GIF 进了 UCrop。
5. **`"photo_edited"` 监听是空管道**：目前没人发送，正好启用。
6. **EXIF 隐患**：`copyAllExif` 整包复制 `TAG_COLOR_SPACE`、`TAG_SOFTWARE`；若导出为 sRGB 而源图是 Display P3，EXIF 会撒谎。

### 1.3 必须保持不动的部分

- `PhotoPageViewHolder` / `DecodePlanner` / `DetailColorModeController` / `AvifRegionDecoder` / ZoomImage 的详情页渲染链路。
- `PhotoDao`、`MediaScanner` 既有扫描/对账逻辑、`ThumbnailManager`、`SortUtils`、`FilterState` / `PhotosViewModel`。
- 收藏/隐藏/删除/分享/信息面板/壁纸等详情页操作。
- `createImageCopyPlaceholder` / `finalizeImageCopy` / `deletePlaceholder` / `copyAllExif` 现有语义。

---

## 2. 目标与非目标

### v1 目标（已按确认意锁定）

1. **基础裁切旋转**（自研，替换 UCrop）
   - 自由裁切；预设比例：原始、1:1、4:3、3:4、16:9、9:16（按原图横竖自动对调横竖版比例）；
   - 90° 步进旋转、水平翻转、垂直翻转、重置；
   - 裁剪态实时预览：裁剪框四角/四边手柄拖拽、框外遮罩、3×3 九宫格参考线；
   - 取消裁剪还原进入前状态；确认后进入调整/LUT 的预览底图。
2. **明度调整**：曝光、对比度、高光、阴影、白色、黑色。
3. **色度调整**：饱和度、自然饱和度、色温、色调。
4. **LUT 应用**：内置自研 LUT 6~8 个 + 导入 `.cube`（3D 为主、兼容 1D）、强度滑块、缩略图列表、长按删除自定义 LUT；导入的 LUT 重启后仍保留。
5. **通用编辑能力**：实时预览、撤销/重做、重置当前/全部、长按画面对比原图、全屏沉浸、返回未保存确认。
6. **保存**：统一输出 **SDR sRGB JPEG（质量 95）新副本**（`createImageCopyPlaceholder` 同相册生成新图，不覆盖原图），EXIF 拷贝并修正关键标签，入库生成缩略图，回详情页并提示。

### 非目标（v1 明确不做）
- 拉直（straighten 角度微调）/透视矫正/自动增强/智能构图；
- 修复、人像、贴纸、文字、拼接、画笔；
- RAW 域编辑、视频编辑、GIF 动图编辑（沿用拦截并补上 GIF）；
- HDR gainmap 保留 / HDR 输出（已确认只输出 SDR）；
- 透明 PNG/WebP 保留 alpha（v1 统一 JPEG，透明区域落白底；见 §11 Q3）；
- 编辑参数持久化/历史记录（关闭页面即丢弃，保存后烘进新图）。

### 2.1 格式支持矩阵（编辑页解码范围）

编辑页解码目标只有一个：**得到一张 8-bit sRGB 的预览 Bitmap（长边 ≤2048）**，导出同样落 8-bit sRGB JPEG。判定标准就是"能否稳定解出一帧静态 SDR 位图"：

| 源格式 | 预览解码路线 | 编辑/导出 | 说明 |
| --- | --- | --- | --- |
| JPEG / JPG（含 Ultra HDR） | `ImageDecoder`（targetColorSpace=sRGB, targetSize≤2048）→ 回退 `BitmapFactory` | ✅ | Ultra HDR 源丢弃 gainmap，只输出 SDR |
| PNG | `ImageDecoder` / `BitmapFactory` | ✅ | 透明区域合成白底（Q3 默认） |
| WebP（静态） | `ImageDecoder` | ✅ | |
| WebP（动图）/ GIF | `ImageDecoder` 取首帧 | ❌ 入口拦截 | 只取首帧会丢动效，统一 toast「暂不支持动图编辑」（补上现状 UCrop 未拦 GIF 的漏洞） |
| HEIC / HEIF | `ImageDecoder` | ✅ | 10-bit/HDR 源 tone-map 到 SDR；多帧只取主图 |
| AVIF | `ImageDecoder` 优先；失败回退 `HeifCoder().decodeSampled` | ✅ | 复用 `AvifRegionDecoder` 既有路线；10/12-bit、4:2:2/4:4:4 走 libavif |
| JXL（JPEG XL） | `JxlCoder.decodeSampled` | ✅ | 复用 `ThumbnailManager.decodeJxlThumbnail` 同参；16-bit 输出转 `ARGB_8888` |
| BMP | `ImageDecoder` / `BitmapFactory` | ✅ | |
| TIFF | — | ❌ | 原生解不了，不在网格主链路，解码失败落错误态提示 |
| RAW 容器：DNG / ARW / CR2 / CR3 / NEF / ORF / RAF / RW2 / PEF | — | ❌ v1 不支持 | 入口拦截，理由见下 |
| `.rae` | — | — | 不是图片格式（TrueZIP 加密压缩包；中文语境里常是 **RAW** 的错别字），不做处理 |

**RAW 为什么不进 v1（现状核对结论）**
- 判定口径粗：`Photo.isRaw` 用 `mimeType.startsWith("image/x-")`（仅排除 ico/bmp/png/rgb/xbm/xpm 少数例外），真正的 RAW MIME 会命中，但任何未知 `image/x-*` 也会被当作 RAW。
- 扫描/缩略图不支持：网格只收 MediaStore `MEDIA_TYPE_IMAGE` 条目，ARW/CR2/CR3/NEF/RAF 等在 AOSP MediaStore 里多数根本不是 image；`ThumbnailManager.generateThumbnail` 对 `image/x-*` 直接返回 null（JXL/AVIF 例外）→ RAW 没有缩略图。
- 解码不可预期：详情页 `DecodePlanner` 把 RAW 一律推去 `SUBSAMPLED`（Glide 子采样），Android 原生 `ImageDecoder`/`BitmapFactory` 没有 RAW demosaic，能否出图取决于厂商 ROM 或文件内嵌预览。
- 输出语义不符：本方案统一输出 8-bit SDR JPEG，就算解出 RAW 内嵌预览，位深与宽容度也全被丢弃；真正的 RAW 编辑需要 libraw 一类原生解码依赖，与「零新增第三方依赖」冲突。
- 结论：编辑入口显式拦截 `photo.isRaw` → toast「暂不支持 RAW 格式编辑，请先导出 JPG 后重试」；若确有需求，另立 v2 评估（DNG 内嵌预览 / 引入 libraw），不混进本轮。

**入口兜底**：打开编辑页时先做一次解码探测，任何格式/损坏文件/超大图导致预览加载失败，统一进错误态并提示，不只依赖 MIME 白名单一条路；GIF/动图/RAW 在入口点击处直接拦截，不进编辑页。

---

## 3. 页面与交互设计（视觉稿见 `design/photo_editor_mockup.png`）

### 3.1 整体结构

```
┌───────────────────────────────────────────┐
│  ✕                 [ 按住对比 ]      [ 完成 ]│ ← 顶栏：玻璃圆钮 + 胶囊（沿用详情页配方）
├───────────────────────────────────────────┤
│                                           │
│                 照片画布                    │ ← 深色中性画布（恒 #131316）
│            （fitCenter，留白）              │   照片实时预览（RenderEffect）
│                                           │
│                                           │
├───────────────────────────────────────────┤
│  ────                                      │ ← 底部面板（跟随主题：日白 / 夜深）
│  ↶  ↷  ↺                  [ 裁剪 ] [ 调整 ] [ LUT ] │
│  ┌ 明度 ┬ 色彩 ┐                            │
│  │  曝光      ────●────      +0.4          │
│  │  对比度    ────●────      +12           │
│  │  高光      ───●─────      -35           │
│  │  阴影      ────●────      +20           │
│  │  白色      ────●────      +5            │
│  │  黑色      ────●────      -8            │
│  └────────────────────────────────────────┘
└───────────────────────────────────────────┘
```

设计原则：
- **画布恒为深色中性灰**（`#131316`），照片最突出，日/夜主题都清晰；不违反"浅色模式详情页保持浅底"的既有决定（编辑页是独立全屏页）。
- **玻璃控件沿用详情页/底部导航同一配方**：46dp 正圆或 40dp 高胶囊、`blurAmount=0.055`、`glassTint=@color/nav_glass_tint`、`adaptiveTint=false`、系统 `elevation=6dp` + 圆角 outline、`ripple_circle` 水波纹（细节照 `AGENTS.md` 玻璃规则）。
- **底部面板跟随应用主题**：日间白面（#FFFFFF，顶部 28dp 圆角、顶部细描边/柔和上阴影），夜间自动走深色 surface 资源；强调色走既有 `@color/accent`（日 `#007AFF` / 夜 `#0A84FF`）。
- **顶栏**：左「关闭」46dp 玻璃圆钮；中「按住对比」玻璃胶囊（透明底白字，按住直接显示原图，松手恢复）；右「完成」胶囊（`isDirty=false` 时禁用降透明度，有修改时强调色实心 `#007AFF` 白字）。
- **底部工具**：三个图标 tab「裁剪」「调整」「LUT」，选中强调色，未选中 `#8E8E93`；默认进入「调整」。点裁剪切到裁剪模式。
- **面板头部**：左侧当前面板标题+重置（重置回到该面板默认），右侧撤销/重做圆键（禁用态 30% 透明）；撤销栈全局覆盖裁剪/调整/LUT。

### 3.2 裁剪模式

进入裁剪模式后：
- **顶栏**：左「取消」→ 还原进入裁剪前的几何状态并回到「调整」面板；右「完成裁剪」→ 提交几何变换（可继续调整/LUT），并回到上一个面板；中间标题「裁剪与旋转」。
- **画布**：照片按当前几何（旋转/翻转）显示，框外遮罩 `rgba(0,0,0,.55)`，裁剪框 1.5dp 白描边 + 3×3 网格线（35% 白）+ 四角 L 形手柄（命中区 ≥44dp，视觉 3dp 白线）+ 四边中点短条；拖动时保持当前比例（自由比例可任意）；裁剪框最小边 64dp。
- **底部面板**（比调整面板矮）：
  - 第一行比例 chips（横向滚动）：自由、原始、1:1、4:3、3:4、16:9、9:16；选中胶囊实心强调色/白字，未选中浅灰底深字；
  - 第二行 4 个工具钮：旋转 90°（步进，每次 +90°）、水平翻转、垂直翻转、重置；44dp 触控区 + 图标 + 12sp 标签；
  - 旋转/翻转时同步变换归一化裁剪框，框跟随内容不漂移；切换比例按当前图像中心裁剪到最大适配框。
- **底栏页签常驻**（2026-12 调整）：裁剪态下三页签仍显示且「裁剪」高亮（见 3.1；设计稿 04 屏为隐藏页签的旧版）。
  - 点「调整 / LUT」离开裁剪时**绝不隐式提交裁剪**：裁剪框/旋转/翻转与进入裁剪时一致（无改动）→ 直接退出并切换；
  - 有未提交改动 → 弹确认「应用当前裁剪？」：应用裁剪（作为一次可撤销操作提交后切到目标工具）/ 放弃裁剪（丢弃草稿后切到目标工具）/ 继续裁剪（留在裁剪态，点弹层外部同此）。
  - 顶部「取消 / 完成裁剪」语义不变，仍是裁剪态的显式丢弃 / 提交路径。

### 3.3 调整面板

- 分段控件「明度 | 色彩」（胶囊分段，滑块式选中，等宽 50%）：
  - **明度**（6）：曝光（-2.0~+2.0 EV，步进 0.1，显示 `+0.4`）、对比度、高光、阴影、白色、黑色（后 5 项 -100~+100，显示整数 `+12`）；
  - **色彩**（4）：饱和度、自然饱和度、色温、色调（-100~+100）。
- 列表纵向滚动（面板内容最大高度约 38% 屏高，列表滚动，不遮顶栏）。
- **自定义滑杆 `EditorSliderView`**：轨道 3dp 圆角、已选区从**中心零点**向当前值方向填充（强调色），未选区 `#E5E5EA`；中心 1dp 短刻度；滑块 20dp 白圆 + 4dp 柔和投影，按下放大 1.15× + 轻震动；拖动时数值实时刷新、超过 0 显示 `+`；双击轨道/滑杆归零；整行可点按聚焦？——不抢手势，整行仅滑杆区响应；每行右侧固定宽数值列（等宽数字 `tabular-nums`）。
- 每项 `contentDescription` 包含名称与当前值（如"曝光，+0.4 EV"），滑杆加 `AccessibilityNodeInfo.RangeInfo`。

### 3.4 LUT 面板

- 头部：标题「LUT」+「重置」（回到无 LUT）；右上文字钮「导入 .cube」。
- **横向缩略图条**：首项"无"（原图小样）；随后"内置"分组（6~8 个，圆角 12dp 方形缩略图，64~72dp）；末尾「+ 导入」虚线瓷砖（也可点右上导入）；导入后的自定义 LUT 排在其后，长按弹"删除该 LUT"确认。
- 缩略图是**固定小样图**（64px 预览图）对每个 LUT 套用后的结果（CPU 计算，内存缓存），不是用户当前照片（避免每次参数变化重算全部缩略图；参数不变性：缩略图只表示 LUT 风格本身）。
- 选中：强调色 2dp 描边 + 右下角对勾小徽标；下方一行显示选中名称（如"秋日暖阳"）。
- **强度**：选中 LUT（非"无"）时出现 `强度` 滑杆，0~100%，默认 100%，中心零点不适用（从左填充）；无 LUT 时隐藏。
- 导入：SAF `OpenDocument(arrayOf("*/*"))`——`.cube` 常被识别为 `application/octet-stream`/`text/plain`，不能按 MIME 过滤；读入后校验内容含 `LUT_3D_SIZE` / `LUT_1D_SIZE`，上限 64MB，拷贝到 `filesDir/luts/<sha1>.cube`；失败 toast 且不影响当前状态。

### 3.5 横屏适配（遵循项目横屏约定）

- 参考 `AGENTS.md`：`MainActivity configChanges="orientation|screenSize|screenLayout"` 旋转不重建，**不新增 layout-land，走 `onConfigurationChanged` 运行时切换**（或面板在横屏时改为右侧 320dp 竖栏 + 画布占左侧；v1 可先保持底部面板 + 最大高度压缩）。
- 顶栏/面板 insets 处理与详情页一致：`systemBars` 加在容器 padding 上，不塞进玻璃块内部。

---

## 4. 关键技术选型

### 4.1 为什么 AGSL

项目 `minSdk = 35`（Android 15），直接可用：
- `RuntimeShader`（AGSL，API 33+）写像素级着色器；
- `RenderEffect.createRuntimeShaderEffect`（API 31+）零拷贝把任意 View 绘制内容交给 shader；
- `HardwareRenderer` + `RenderNode` + `ImageReader`（API 34+ 公开）离屏按原分辨率渲染读回（已核对项目 SDK `android-37` jar 的签名：`HardwareRenderer.setContentRoot(RenderNode)`、`createRenderRequest()` 返回 `FrameRenderRequest.syncAndDraw()`、`RenderNode.setRenderEffect(RenderEffect)`）；
- `ImageDecoder.setTargetColorSpace(ColorSpace.get(SRGB))` 统一解码 sRGB。
- 不引入任何第三方滤镜/LUT/图像处理库。

### 4.2 预览管线

1. **解码**：`EditImageDecoder` 把 `photo.uri` 解成**长边 ≤2048px 的 upright（EXIF 已应用）ARGB_8888 sRGB** `basePreviewBitmap`：
   - 普通 JPEG/PNG/WebP/HEIC：`ImageDecoder`（`setTargetSize` 等比、`setTargetColorSpace(SRGB)`、`setAllocator(SOFTWARE)`）；
   - JXL：`JxlCoder.decodeSampled`（同 `PhotoPageViewHolder.kt:287`）；
   - AVIF 原生不支持的样本：`HeifCoder().decodeSampled`（同 `PhotoPageViewHolder.kt:384`、`ThumbnailManager`）；
   - 直连库解码后按 `ExifInterface.TAG_ORIENTATION` 手动矩阵补正方向；
   - 全出口保证方向正确（upright）。
2. **几何**：`basePreviewBitmap` 经 `EditGeometry`（裁剪、旋转、翻转）生成 `displayPreviewBitmap`（≤2048，`Matrix` + `Bitmap.createBitmap`，开销毫秒级）。裁剪态拖拽时只改 overlay/框，不重建位图；确认裁剪时重建一次。参数调整不重建位图。
3. **调色**：普通 `ImageView`（**不复用** `GlideZoomImageView`，完全绕开 ZoomImage/子采样/HDR 控制）承载 `displayPreviewBitmap`，`scaleType=fitCenter`；
   `ImageView.setRenderEffect(RenderEffect.createRuntimeShaderEffect(shader, "image"))`；
   拖滑杆只改 uniforms + 重新 `setRenderEffect`/`invalidate`，零解码、零分配。
4. **对比原图**：按住时 `setRenderEffect(null)`（显示同一几何下的未调色底图；裁剪未确认时显示进入裁剪前状态）；松手恢复。

### 4.3 导出管线

**主路径（GPU 离屏，同一份 AGSL）**：
1. 全分辨率、upright、sRGB 解码源位图（同 §4.2 分支；直连库同样补方向；`ImageDecoder` 目标 sRGB；不保留 gainmap）；
2. 计算输出尺寸：`outW/outH = round(cropRect.width/height × 旋转后源图尺寸)`；
3. 建立 `RenderNode(0,0,outW,outH)`，把源位图按几何矩阵（翻转→旋转→平移缩放裁剪）画入；`node.setRenderEffect(RenderEffect.createRuntimeShaderEffect(shader, "image"))`——几何与调色**同一次 GPU pass**；shader 的 uniforms/LUT 与预览完全一致；
4. `HardwareRenderer`：`setSurface(imageReader.surface)` + `setOpaque(true)` + `setContentRoot(node)` + `createRenderRequest().syncAndDraw()` → `ImageReader.acquireNextImage()`（RGBA_8888，去 rowStride padding）→ 直接 `Bitmap.compress(JPEG, 95)` 写入 `openOutputStream`；
5. 收尾：`image.close()`、`imageReader.close()`、`renderer.destroy()`、`node.discardDisplayList()`。

**兜底/参考：CPU 分块实现**（`CpuEditRenderer`）
- 与 shader 等价的逐像素数学（几何坐标逆映射 + 线性域调整 + sRGB 三线性查 LUT），Kotlin 并行分 tile 处理、原地写回同一张可写 Bitmap 后压缩（只保留 1 份全图内存）；
- 触发：GPU 离屏失败/`syncAndDraw` 非 `SYNC_OK`；输出长边 >8192 或像素 >50MP 时改走 CPU 分块（按内存预算，必要时提示降采样后导出）；
- 兼作单测 golden 参考（GPU/CPU 误差目标 ≤2/255）。

**导出格式与 EXIF**：
- 统一 JPEG quality 95，sRGB；不输出 HDR/gainmap；
- `copyAllExif(sourceUri, destUri, outW, outH)`（现有方法，已强制 `ORIENTATION=1` 并更新宽高）；
- **必改标签**：`TAG_COLOR_SPACE = sRGB`（覆盖源 P3）、`TAG_SOFTWARE = "StarGallery Edit"`；
- 失败/取消：`deletePlaceholder` 回滚，不产生幽灵图。

### 4.4 色彩管线（AGSL 内部）

1. sRGB 解码值 → 线性域（标准分段 EOTF）；
2. 线性域：白平衡（色温/色调 RGB 增益）→ 曝光 (`×2^ev`) → 白色/黑色场 → 高光/阴影（亮度软掩码）→ 对比度（绕 0.18）；
3. 饱和度/自然饱和度（保亮度，自然饱和度按当前色度加权）；
4. 线性 → sRGB OETF；
5. sRGB 域：3D LUT 查表（三线性）→ `mix(调色结果, LUT 输出, 强度)`；
6. 输出 sRGB。

- 调整在线性域、LUT 在 sRGB 域（`.cube` 常规按 sRGB 输入；Log LUT 属后续输入空间选项，v1 不做，界面不暴露）。
- 全链路处理预乘 alpha：解预乘 → 处理 → 重新预乘（透明源在 JPEG 输出时白底）。

### 4.5 LUT 表示与采样

- 解析 `.cube`（`CubeLutParser`）：`LUT_3D_SIZE n` / `LUT_1D_SIZE n`、`TITLE`、`DOMAIN_MIN/MAX`、`#` 注释、空行；**数据顺序 R 变化最快 → G → B**（`index = r + g*n + b*n²`）；校验行数 = n³ / n；1D 采样为等效 3D（size ≤65）统一处理；限制 64MB、数值钳制到 [0,1]。
- GPU atlas：按 `cols = ceil(sqrt(N))` 平铺 N 个切片（N=33 → 6×6 tile → 198×198；N=65 → 9×8 → 585×520），公式：
  - 切片 b 的 tile 左上角 `((b % cols) * N, (b / cols) * N)`；
  - 采样坐标 `(r,g,b)` → `(((b%cols)*N + r + .5)/(cols*N), ((b/cols)*N + g + .5)/(rows*N))`。
- AGSL 没有 `setInputBitmap`，LUT 用 `setInputShader("lut", BitmapShader(atlas, CLAMP, CLAMP))`（已核对 API）；不依赖采样器滤波，**手写三线性**（8 次 `lut.eval`），跨设备确定。
- 强度混合在 sRGB 域；预览 atlas 用 33³/17³，导出用 33³（源 ≤65³ 时按 ≤65 保留；超过或纹理限制则重采样 33³）。
- 内置 LUT 放 `assets/luts/*.cube`（自研生成脚本产出，授权干净）；导入存 `filesDir/luts/`，清单由文件名扫描 + `SharedPreferences` 维护；解析结果 `LruCache`。
- LUT 列表缩略图：用 64px 固定小样经 `CpuEditRenderer` 套 LUT 生成（毫秒级），内存缓存。

---

## 5. 数据与接口设计

### 5.1 数据模型（`ui/editor/model/`）

```kotlin
@Parcelize
data class EditAdjustments(
    // 明度
    val exposureEv: Float = 0f,   // -2..2
    val contrast: Float = 0f,     // -100..100
    val highlights: Float = 0f,
    val shadows: Float = 0f,
    val whites: Float = 0f,
    val blacks: Float = 0f,
    // 色彩
    val saturation: Float = 0f,
    val vibrance: Float = 0f,
    val temperature: Float = 0f,
    val tint: Float = 0f
) : Parcelable {
    val isDefault: Boolean get() = this == EditAdjustments()
}

@Parcelize
data class EditGeometry(
    val cropLeft: Float = 0f,   // 归一化，基于「旋转/翻转后的图像」坐标系
    val cropTop: Float = 0f,
    val cropRight: Float = 1f,
    val cropBottom: Float = 1f,
    val quarterTurns: Int = 0,  // 0..3，顺时针 90° 步进
    val flipH: Boolean = false,
    val flipV: Boolean = false
) : Parcelable {
    val isDefault: Boolean get() = this == EditGeometry()
    // 变换约定：upright 源图 → flipH/flipV → 顺时针 rotate(90°×quarterTurns) → 按旋转后坐标系归一化裁剪
    // 旋转/翻转时同步映射 crop 矩形，裁剪框不漂移
}

data class LutSelection(val id: String, val name: String, val strength: Float = 1f)

data class EditState(
    val geometry: EditGeometry = EditGeometry(),
    val adjustments: EditAdjustments = EditAdjustments(),
    val lut: LutSelection? = null
) {
    val isDirty: Boolean get() = !geometry.isDefault || !adjustments.isDefault || lut != null
}
```

### 5.2 新增模块与类职责（包 `ui/editor/`）

| 类 | 职责 |
|---|---|
| `PhotoEditorFragment` | 页面、SafeArgs 取 `photo`、顶栏/面板拼装、裁剪模式切换、返回拦截、沉浸式、横屏切换、`setFragmentResult("photo_edited")` |
| `PhotoEditorViewModel` | `EditState`、undo/redo 栈（上限 50，抬手才入栈）、解码预览、导出任务调度/取消、`LutRepository`/`EditorSaver` 注入 |
| `crop/CropOverlayView` | 裁剪框绘制/命中与拖拽（角/边手柄、比例约束、最小尺寸、遮罩、九宫格）；输出归一化 cropRect |
| `crop/CropGeometryOps.kt` | 纯函数：旋转/翻转时 cropRect 映射、比例适配最大框、几何矩阵计算（预览 + 导出共用，可单测） |
| `render/EditImageDecoder` | 预览/全尺寸解码（JXL/AVIF/HEIC/ImageDecoder 分支、强制 sRGB、方向应用） |
| `render/EditorShader` | AGSL 源码 + uniform 绑定（`apply(shader, adjustments, lutAtlas, lutStrength)`） |
| `render/PreviewRenderer` | 预览 `RenderEffect` 挂载/更新、对比开关 |
| `render/EditExporter` | GPU 离屏导出（HardwareRenderer + RenderNode + ImageReader）+ CPU 兜底 + 进度/取消 |
| `render/CpuEditRenderer` | 与 shader 等价的 CPU 实现（几何坐标映射 + 调色 + 三线性 LUT），单测参考与兜底 |
| `lut/CubeLutParser` | `.cube` 解析/校验/1D→3D |
| `lut/LutAtlas` | 3D LUT → 2D atlas Bitmap（grid 布局） |
| `lut/LutRepository` | 内置清单（assets）、导入拷贝、LruCache、缩略图生成、删除自定义 |
| `save/EditorSaver` | 占位→写流→EXIF 拷贝+修正→finalize→失败回滚→`syncSpecificPhotos`→返回新 id |
| `ui/EditorSliderView` | 自绘滑杆（中心零点/左侧填充两模式、步进、双击归零、气泡、无障碍 RangeInfo） |
| `ui/EditorPanelViews`（如需要） | 调整面板/LUT 面板的 View 逻辑或统一由 Fragment 管理 |

### 5.3 Shader 骨架（展开见实现阶段）

```glsl
uniform shader image;
uniform shader lut;
uniform float uExposure, uContrast, uHighlights, uShadows, uWhites, uBlacks;
uniform float uSaturation, uVibrance, uTemperature, uTint;
uniform float uHasLut, uLutStrength, uLutSize, uLutCols;
```
- `srgbToLinear` / `linearToSrgb` 分段函数；`luma = dot(rgb, vec3(.2126,.7152,.0722))`；
- 调整顺序：白平衡 → 曝光 → 黑白场 → 高光/阴影（软掩码）→ 对比 → 饱和/自然饱和（保亮度）→ 转 sRGB → LUT 三线性 → 强度 mix；
- 解预乘 → 处理 → 预乘；`RuntimeShader.setFloatUniform` 每次全量重设（避免旧值残留）；
- `image.eval(fragCoord)` 不做 uv 缩放（预览走 RenderEffect 时坐标即视图像素；导出时由 RenderNode 把图像画到输出尺寸，`image.eval` 坐标系与输出一致）；LUT 坐标独立计算，不受几何影响。

### 5.4 保存时序（`EditorSaver`）

```
点击完成
  → disable UI + 进度（0..100，可取消）
  → 1) createImageCopyPlaceholder(photo)  // 复用现有实现，生成同相册 EDIT_<ts>.jpg (IS_PENDING=1)
  → 2) EditExporter 导出 JPEG 95 写入 openOutputStream
       · 失败/取消 → deletePlaceholder → 提示 → 留在编辑页
  → 3) copyAllExif(photo.uri, tempUri, outW, outH)  // 现有方法，ORIENTATION=1、宽高更新
  → 4) 覆盖 EXIF：TAG_COLOR_SPACE=sRGB、TAG_SOFTWARE="StarGallery Edit"
  → 5) finalizeImageCopy(tempUri) → 失败 deletePlaceholder + 报错
  → 6) 查询新 MediaStore _ID → mediaScanner.syncSpecificPhotos(listOf(newId))
       // Room 立即出现新图；缩略图 + EXIF 由既有 post-process 异步生成
  → 7) setFragmentResult("photo_edited", bundle: new_photo_id, source_photo_id)
  → 8) toast "已保存" → navigateUp()
```

- 详情页现有监听 `setFragmentResultListener("photo_edited")`（`PhotoDetailFragment.kt:168`）正好启用：收到后 `refreshCurrentPhoto()`（保持既有行为）；v1 默认**不自动跳到新图**（见 §11 Q2）。
- 不重复造保存逻辑：旧 `startCrop` 的"保存/拷贝"代码随 UCrop 退役一并删除，统一走 `EditorSaver`。
- 取消/失败/进程被杀：`IS_PENDING=1` 占位不会进扫描，`deletePlaceholder` 双保险。

### 5.5 导航与改动点

`nav_graph.xml`：
```xml
<fragment android:id="@+id/photoDetailFragment" ...>
    <action
        android:id="@+id/action_photoDetailFragment_to_photoEditorFragment"
        app:destination="@id/photoEditorFragment"
        app:enterAnim="@anim/slide_in_right" app:exitAnim="@anim/slide_out_left"
        app:popEnterAnim="@anim/slide_in_left" app:popExitAnim="@anim/slide_out_right" />
</fragment>

<fragment
    android:id="@+id/photoEditorFragment"
    android:name="com.gxstar.stargallery.ui.editor.PhotoEditorFragment"
    android:label="Photo Editor">
    <argument android:name="photo" app:argType="com.gxstar.stargallery.data.model.Photo" />
</fragment>
```
- `photoDetailFragment` 目前是终端 destination（无 out action），必须新增 action；
- 底栏显隐由 `NavController.addOnDestinationChangedListener` 按 destination 决定（只显示 home/albums），编辑页自动隐藏，无需改逻辑；
- `PhotoDetailFragment.startEditCurrentPhoto()` 改为跳转编辑页 + 拦截 `isGif`（新增文案 `edit_gif_unsupported`）；删除 `UCrop` import/`cropLauncher`/`startCrop`/`showCropConfirmDialog`/`cropTempFile`（裁剪 UI 已由编辑页自研替代）；
- 编辑页保存结果通过现有 `"photo_edited"` 结果键回传。

---

## 6. 与现有功能的隔离矩阵

| 现有能力 | 是否改动 | 隔离方式 / 理由 |
|---|---|---|
| 详情页翻页/缩放/胶片条/玻璃控件 | **不改** | 编辑页是独立 destination；不触碰 `PhotoPageViewHolder`、`PhotoPagerAdapter`、详情页布局 |
| 网格、排序、分组、搜索、EXIF 筛选 | **不改** | 新图入库只是多一条 Room 记录，既有 `PhotoDao.getAllPhotosFlow()` 自动推送；不碰 `PhotosViewModel`/`FilterState`/`SortUtils` |
| 扫描 & 对账 | **不改** | 保存后复用 `MediaScanner.syncSpecificPhotos()`；现有扫描接口语义不变 |
| 收藏/隐藏/删除/回收站/分享/信息面板 | **不改** | 编辑页只读 `photo`，不调用这些 API |
| 原图数据 | **不改** | 只读源 Uri；永远另存新副本，不覆盖、不改 EXIF、不动收藏/隐藏 |
| 旧缩略图缓存 | **不改** | 新图新 ID → 新缩略图文件，旧图缓存不受影响 |
| 权限模型 | **不改** | MediaStore 写自己创建的条目沿用现有路径；LUT 导入用 SAF，无需存储权限 |
| 详情页 HDR / 色彩模式 | **不改** | 编辑页独立解码到 SDR sRGB；新图 `isHdr=false` 由扫描器重探测 |
| 旋转/配置变更 | 局部新增 | `MainActivity` 不重建；编辑页 ViewModel 持状态，`onConfigurationChanged` 切面板布局 |
| 导航底栏/返回栈 | 局部新增 | 仅新增 1 个 destination + 1 个 action |
| UCrop 依赖与 `UCropActivity` | **v1 后退役** | 新编辑页上线自测通过后：删除 `libs.ucrop`、`app/build.gradle.kts:150`、`libs.versions.toml:79,155`、`AndroidManifest.xml:55`、旧裁剪代码；不再需要任何图像处理第三方库 |
| 构建依赖 | **零新增** | 全平台 API（AGSL/RuntimeShader/HardwareRenderer/RenderNode/ImageReader/ImageDecoder）+ 现有 JxlCoder/HeifCoder/`android.media.ExifInterface` |

---

## 7. 文件级改动清单

### 新增（`app/src/main/java/com/gxstar/stargallery/ui/editor/`）
- `PhotoEditorFragment.kt`
- `PhotoEditorViewModel.kt`
- `model/EditState.kt`（`EditGeometry`、`EditAdjustments`、`LutSelection`、`EditState`）
- `crop/CropOverlayView.kt`、`crop/CropGeometryOps.kt`
- `render/EditImageDecoder.kt`、`render/EditorShader.kt`、`render/PreviewRenderer.kt`、`render/EditExporter.kt`、`render/CpuEditRenderer.kt`
- `lut/CubeLutParser.kt`、`lut/LutAtlas.kt`、`lut/LutRepository.kt`
- `save/EditorSaver.kt`
- `ui/EditorSliderView.kt`

### 新增资源
- `res/layout/fragment_photo_editor.xml`（单布局 + 运行时适配横屏；遵循项目"不依赖 layout-land"约定）
- `res/layout/view_editor_slider.xml`、`res/layout/item_lut_option.xml`（或代码组装）
- `res/values/strings_editor.xml`（+ `values-en/strings_editor.xml`）
- 图标（部分复用现有 `ic_sliders`/`ic_close`/`ic_check_white`）：裁剪、旋转、水平翻转、垂直翻转、撤销、重做、对比、导入
- `assets/luts/*.cube`（6~8 个自研内置 LUT）

### 修改
| 文件 | 改动 |
|---|---|
| `res/navigation/nav_graph.xml` | 新增 `action_photoDetailFragment_to_photoEditorFragment` + `photoEditorFragment` destination（`photo` 参数） |
| `ui/detail/PhotoDetailFragment.kt` | 入口跳转编辑页；拦截 GIF；删除 UCrop 相关字段/方法/import；`"photo_edited"` 监听保留 |
| `data/repository/MediaRepository.kt` | 可选新增 `saveEditedJpeg(source, write)` 仅作包装；不改现有方法 |
| `res/values/colors.xml` / `values-night`（如缺） | 编辑页画布/面板专属颜色（`editor_canvas`、`editor_panel_bg` 等），不改现有 token |
| `res/values/strings.xml` | 补 `edit_gif_unsupported` 等（其余放 strings_editor） |
| **删除（M5）** | `AndroidManifest.xml:55` UCropActivity、`app/build.gradle.kts:150`、`libs.versions.toml:79,155` |

---

## 8. 分阶段实施计划

| 阶段 | 内容 | 验收 |
|---|---|---|
| **M0 骨架与解码** | `photoEditorFragment` + action + 入口跳转；全屏沉浸/返回确认；`EditImageDecoder`；预览 ImageView；`PhotoDetailFragment` 移除 UCrop 启动逻辑（旧裁剪代码暂留/删） | JPEG/PNG/WebP/HEIC/JXL/AVIF 进编辑页方向正确显示；RAW/视频/GIF 拦截；返回不影响详情页；深/浅色主题页面结构正确 |
| **M1 裁剪旋转** | `CropOverlayView`、`CropGeometryOps`、比例 chips、旋转/翻转/重置、取消/完成裁剪、几何应用预览 | 各比例裁剪与旋转/翻转前后预览一致；裁剪框不越界、最小尺寸有效；取消还原；旋转/翻转后裁剪框不漂移；方向处理正确 |
| **M2 调整（明度+色彩）** | `EditorShade` + `PreviewRenderer`；10 个滑杆（明度/色彩分段）；`EditorSliderView`；撤销/重做/重置；长按对比 | 拖滑杆 60fps 流畅；10 参数极限值不崩不色偏；撤销/重做/重置/对比精确一致；无双指/滑动冲突 |
| **M3 LUT** | `CubeLutParser`/`LutAtlas`/`LutRepository`；LUT 面板（缩略图、选中、强度、导入、长按删除） | 导入标准 3D `.cube` 与参考实现误差 ≤2/255；1D/异常/超大文件处理；切换无卡顿；重启后已导入 LUT 仍在 |
| **M4 导出与保存入库** | `EditExporter`（GPU + CPU 兜底）、`EditorSaver`；`"photo_edited"` 回传；进度/取消；大图策略 | 全分辨率 JPEG 与预览观感一致；EXIF（方向/宽高/色彩空间/软件）正确；新图 1 秒内入 Room/网格；原图文件/EXIF/缩略图/收藏隐藏不变；取消/失败无占位残留；>50MP 不 OOM |
| **M5 打磨与清理** | 横屏布局、动效/触感、无障碍、单测补齐；删除 ucrop 依赖/Manifest/旧代码；`assembleDebug testDebugUnitTest` | 回归全部详情页/网格/筛选/收藏/删除/旋转/深色/部分授权项；构建通过 |

---

## 9. 风险与对策

| 风险 | 影响 | 对策 |
|---|---|---|
| AGSL 在不同 GPU 上数值细节差异 | 预览/导出色差 | 显式 clamp、LUT 手写三线性、golden 单测允许 ≤2/255 |
| `HardwareRenderer` 离屏失败 | 无法导出 | CPU 分块兜底；按 `syncAndDraw` 返回/异常降级 + 埋点 |
| 超大图/纹理上限（>8192、>50MP） | 失败/OOM | 阈值自动切换 CPU 分块；内存预算内解码，必要时提示降采样 |
| 旋转/翻转 + 裁剪坐标系错位 | 导出裁错区域/方向错 | `CropGeometryOps` 纯函数单测覆盖 4 象限 × 翻转 × 裁剪；EXIF orientation 先归一；样例图人工对照 |
| HDR/广色域源（Ultra HDR、P3、10-bit AVIF/JXL） | 色偏/动态范围丢失（已确认接受） | 强制解码 sRGB、忽略 gainmap；EXIF 覆盖 ColorSpace；文案说明 SDR 输出 |
| `copyAllExif` 复制源 P3 的 ColorSpace | 系统相册色彩误读 | 保存时固定覆盖 `TAG_COLOR_SPACE=sRGB`、`TAG_SOFTWARE` |
| 新图入库不及时 | 网格看不到新图 | 显式 `syncSpecificPhotos(newId)`，不依赖 ContentObserver 时序；`"photo_edited"` 回传 |
| `.cube` 异常/大文件 | 崩溃/OOM | 大小与行数上限、逐行解析、异常统一 toast；单测覆盖 |
| 内置 LUT 版权 | 合规 | 只用自研脚本事先生成或用户提供明确授权文件 |
| 透明源图输出 JPEG | 透明区域变黑/白 | 导出前铺白底；见 §11 Q3 |
| 编辑页状态进程被杀丢失 | 调参白做 | v1 接受；后续可 `SavedStateHandle` |

---

## 10. 测试与验收清单

**单元测试**
- `CropGeometryOps`：默认几何 → 恒等；90°/180°/270° 旋转；翻转；旋转后裁剪矩形映射；输出尺寸公式；比例最大框计算。
- `CubeLutParser`：3D/1D/注释/DOMAIN/行数不符/空文件/超范围/超大文件拒绝；R-G-B 索引顺序。
- `LutAtlas`：atlas 坐标公式与参考实现一致；N=17/33/65 的 cols/rows 与边界。
- `CpuEditRenderer`：默认参数输出==输入（±1/255）；±1EV 曝光 ≈×2/÷2；恒等 LUT 不变；强度 0/1 端点；几何裁剪像素取样正确。
- `EditorSaver` / EXIF：输出宽高、Orientation=1、ColorSpace=sRGB、Software 写入正确。

**手动/集成验收**
- 入口：竖屏 `btnEdit`、横屏 `btnDockEdit` 都进编辑页；RAW/视频/GIF 提示不支持不崩。
- 格式：JPEG、PNG、WebP、HEIC、JXL、AVIF 各 1 张，横/竖/EXIF 旋转/镜像方向正确。
- 裁剪：自由裁切、各预设比例、旋转 90°×多次、水平/垂直翻转组合、重置、取消；确认后调整/LUT 基于裁剪结果，重新进裁剪框贴合当前图。
- 调整：明度 6 项 + 色彩 4 项 ±极限不崩；预览即时；撤销/重做/重置/长按对比正确。
- LUT：内置可选；导入 `.cube` 成功（含 1D 样本）；强度 0/50/100 过渡自然；删除自定义；进页面默认无 LUT；缩略图正确。
- 保存：生成 `EDIT_*.jpg` 新图，内容与预览一致；原图（文件哈希/缩略图/收藏/隐藏/EXIF）完全不变；新图立即进网格且缩略图正常；详情页不崩、翻页正常；取消/失败无残留。
- 回归：收藏、删除、回收站、分享、信息面板、筛选/排序、HDR 展示、旋转、深色模式、部分授权提示条。
- 构建：`./gradlew assembleDebug testDebugUnitTest` 通过。

---

## 11. 已确认决策与剩余小项

**已确认**
- ✅ 输出只保留 SDR（sRGB JPEG 95，不保留 HDR gainmap）。
- ✅ 编辑页底色：深色中性画布（恒 `#131316`）+ 底部面板跟随主题（日白 / 夜深）+ 顶栏沿用玻璃控件配方。
- ✅ LUT：内置自研 6~8 个 + 支持导入 `.cube`。
- ✅ 功能范围：基础裁切旋转 + 明度调整 + 色度调整 + LUT。

**剩余小项（不阻塞开工，给默认值）**
- **Q1 内置 LUT 名单**：默认按「秋日暖阳 / 青橙 / 复古胶片 / 清冷 / 黑白 / 奶油 / 莫兰迪」出 7 个（自研脚本生成）；名称/风格可替换。
- **Q2 保存后详情页行为**：默认 A——回详情页看原图，新图随 Room 自动出现在网格；不自动切换 pager（若想保存后跳新图，改 B，需要处理筛选/相册/回忆模式下新图不在当前集合的情况）。**裁切/调色与保存是否选择"保存后立刻跳转新图"——等你一句话。**
- **Q3 透明源图**：默认输出 JPEG 白底；如要保留透明则源为 PNG/WebP 且含 alpha 时输出 PNG（需要扩编码分支与 EXIF 兼容）。
- **Q4 拉直（straighten 微调）**：v1 默认不做，仅有 90° 步进旋转；后续可加成裁剪面板里的角度旋钮。
- **Q5 裁剪比例集合**：默认 自由 / 原始 / 1:1 / 4:3 / 3:4 / 16:9 / 9:16。

---

## 12. 实现记录与验证（v1 已落地）

**代码落地**
- 新增 `ui/editor/` 整套模块：`model/EditState`、`crop/CropGeometryOps + CropOverlayView`、`render/EditorShader + ColorMath + PreviewRenderer + CpuEditRenderer + EditImageDecoder + EditExporter + EditorBitmapOps`、`lut/CubeLutParser + LutAtlas + LutRepository`、`save/EditorSaver`、`ui/EditorSliderView`、`PhotoEditorViewModel`、`PhotoEditorFragment`、`PhotoEditorLutAdapter`。
- 详情页 `PhotoDetailFragment` 编辑入口改跳 `photoEditorFragment`（SafeArgs 传 `Photo`）；导航图新增 destination 与 action。
- **UCrop 完全移除**：`libs.versions.toml` / `app/build.gradle.kts` 依赖、`AndroidManifest.xml` UCropActivity、详情页旧裁剪代码全部删除；零新增第三方依赖。
- 布局/资源：`fragment_photo_editor`（`editorRoot → editorRow → mainColumn(topBar + canvasContainer) + bottomPanel`）、`view_editor_slider_row`、`item_lut_option`、`item_lut_import`、`bg_editor_panel(_land)`、`colors_editor`（values + values-night）、`strings_editor`（中/英）等。
- 内置 LUT：`tools/generate_builtin_luts.py` 生成 7 个 `.cube`（17³）到 `app/src/main/assets/luts/`。

**自动化验证**
- 单测（`./gradlew :app:testDebugUnitTest` 全绿）：`CropGeometryOpsTest`、`CubeLutParserTest`、`ColorMathTest`、`EditImageDecoderFitTest`。
- `:app:assembleDebug` 通过。

**模拟器（API 36，swiftshader）端到端冒烟**
- 打开/退出编辑页、脏状态关闭确认（放弃编辑？/继续编辑/放弃）、撤销/重做。
- 调整：曝光拖动 → 值变化 + 预览实时变亮；对比度 +100；切换明度/色彩分段；重置。
- LUT：7 个内置可选、显示强度滑块；导入 `/sdcard/Download/candy.cube` 成功（我的 1、出现 candy 瓦片），应用到预览；长按自定义瓦片 → 删除确认 → 删除后回到“我的 0”且 `files/luts` 清空。
- 裁剪：自由/原始/1:1 比例、90° 旋转（裁剪框跟随内容）、水平/垂直翻转、拖拽角点（含屏幕边缘手势避让）、完成裁剪回预览。
- 保存：`EDIT_<ts>.jpg`（JPEG 95），GPU 导出路径；校验 EXIF Orientation=1、ExifIFD ColorSpace=1、Software="StarGallery Edit"、尺寸与预览一致；MediaStore 入库、缩略图生成、网格刷新。
- 透明 PNG：白色底合成后输出。
- 按住对比：按住显示原图，松开恢复。
- 横屏（`user_rotation 1`）：右侧面板 + 左侧画布，状态栏/导航栏图标对比正确，滑块不裁切。
- 深色模式（`cmd uimode night yes`）：面板 `#1C1C1E`、文字/滑块可读。
- GIF：入口 Toast「GIF 动图暂不支持编辑」，不进入编辑页。

**已知说明 / 未真机覆盖**
- 新副本落在 `Pictures/` 根目录（沿用 `MediaRepository.createImageCopyPlaceholder` 原行为，未设 `RELATIVE_PATH`，与旧裁剪一致，避免相册目录写权限问题）。
- 保存中「取消」分支、CPU 兜底路径（>4096 或 >16MP / 无 GPU 导出）、TIFF/RAW 错误态、JXL 解码未在模拟器实测（逻辑/单测覆盖）。
- 保存后不自动切到新图（Q2 默认 A）。

---

## 13. 按设计稿对齐（2026-12-20 第二轮）

对照 `design/photo_editor_mockup.png` 逐项修正，重拍 `design/verify_editor_*.png` 并更新 `design/editor_design_vs_actual.png` 对照图。

**布局与交互改动**
- **工具页签移入面板底部**：`toolTabs` 由 `mainColumn` 移到 `bottomPanel` 末尾（前加 `panelSpacer` weight=1），竖屏位于面板底部、横屏位于右侧面板底部；裁剪模式隐藏页签。
- **预览留边**：非裁剪态 `canvasContainer` 左右 padding 24dp（`PREVIEW_SIDE_MARGIN_DP`），不再贴满屏宽；裁剪态仍用 `gestureInset + 6dp` 避免边缘手势冲突。
- **调整面板高度**：`updatePanelHeights()` 按当前分段行数（明度 6 行 / 色彩 4 行，`SLIDER_ROW_HEIGHT_DP = 50`）计算 `slidersScroll` 高度 = `min(行数×50dp+6dp, 上限)`，上限竖屏 40% 屏高、横屏 `max(112dp, 屏高-192dp)`；4 行色彩面板不再留大片空白。
- **裁剪与旋转页顶栏**：左上改为「取消」文字玻璃胶囊（`tvCancelCrop`，`btnClose` 隐藏）；居中改为纯文字标题（`tvCropTitle`，中间玻璃胶囊隐藏）；裁剪框外为 55% 黑遮罩（原图仍可见）。
- **LUT 面板**：缩略图改用当前照片实时套 LUT 生成（`LutRepository.setThumbnailSource()` + ViewModel `lutThumbVersion` 通知重建，切照片自动刷新，无照片时回退程序化小样）；选中角标移右下角并溢出卡片（`clipChildren=false`，`marginEnd/Bottom=-5dp`）；新增选中名称行（名称 + 内置/自定义标签 + 右侧「强度 72%」）；强度行仅留「强度」+ 滑杆（`paddingEnd=40dp` 避开边缘返回手势），新增底部提示行；「＋ 导入 .cube」带加号。
- **顶栏**：新增半圆对比图标 `ic_editor_compare`（`◐ 按住对比`）；顶栏玻璃与图标/文字取固定深底白字色（`editor_glass_tint` `#401C1C1E`、`editor_top_fg` 白色），不随日夜主题翻转；曝光等数值去掉 EV 后缀（`+0.4` / `0.0`），与设计稿一致。
- **页签 LUT 图标**：`ic_editor_lut` 由半圆改为设计稿同款三层叠片（描边矢量）。

**实现中修掉的问题**
- 顶栏关闭图标在浅色主题下为黑色（`nav_item_active` 日间为 `#000000`）→ 固定白色前景。
- 强度滑杆 100% 时滑块落在屏幕右侧边缘返回手势区，拖动误触系统返回 → 行尾 `paddingEnd=40dp`。
- LUT 缩略图首次生成早于预览图加载 → `lutThumbVersion` 驱动二次重建，确保使用当前照片。

**回归验证（模拟器 API 36，重装后重测）**
- 单测 `./gradlew :app:testDebugUnitTest` 全绿，`:app:assembleDebug` 通过。
- 四组截图按设计稿状态（+0.4/+12/-35/+20/+5/-8；+18/+24/+12/-6；秋日暖阳 72%；4:3）重拍并与设计稿对照。
- 撤销/重做按步生效；按住对比期间预览切原图、松手恢复；自定义 LUT 导入（`candy.cube`）→ 缩略图用当前照片 → 长按删除二次确认 → 文件与偏好清空；切换到另一张照片后 LUT 缩略图跟随重建。
- 保存回归：调色 + 旋转 90° 保存 → `EDIT_<ts>.jpg` 尺寸交换（1024×1536）、EXIF Orientation=1、ColorSpace=1、Software="StarGallery Edit"、原 AIGC UserComment 保留，MediaStore 入库，返回详情页。
- 横屏（调色/ LUT / 裁剪三态）：右侧面板 + 底部页签、滑杆区可滚动、无裁切错位。
- 深色模式：顶栏保持深底白字，面板 `#1C1C1E` 可读。
- GIF：点击编辑 Toast「GIF 动图暂不支持编辑」。

**仍存差异（可接受）**
- 调整页签图标沿用详情页同款横向滑杆（设计稿为竖向推子），保持详情页入口与编辑页一致。
- 裁剪默认选中「自由」（原图全幅），设计稿默认 4:3。
- 新副本仍落在 `Pictures/` 根目录（既有行为）。

---

## 14. 修复记录：从编辑页返回详情页变回列表第一张

**现象**：在详情页打开任意非首张照片 → 编辑 → 返回（取消/放弃/保存皆会触发），详情页变成列表第一张照片，胶片条高亮也回到第一项。

**根因**：详情页 → 编辑页是导航替换，详情 Fragment 的视图被销毁、返回时重建（Fragment 实例与 ViewModel 保留）：
1. `setupViewPager()` 每次重建都会新建空的 `PhotoPagerAdapter`，ViewPager2 当前项归零；
2. Fragment 字段 `hasInitialPositionBeenSet` 仍是 `true`，`observeData()` 跳过「定位初始位置」分支，直接 `submitList`；
3. pager 停在 0 号位触发 `onPageSelected(0)` → `viewModel.setPosition(0)`，把当前照片/位置改成列表第一张（后续收藏/编辑/刷新都作用到错照片上）。
4. 另外 `getInitialPosition()` 只认导航参数 `initialPhotoId`，即使用户在详情页滑到别的照片，重建后也会跳回最初打开的那张。

**修复**
- `PhotoDetailFragment.setupViewPager()`：进入即 `hasInitialPositionBeenSet = false`，重建视图后重新走一次初始定位；`onPageSelected` 在定位完成前不写回 `viewModel.setPosition()`（只更新 `activePosition`/胶片条），防止默认 0 号位覆盖当前照片。
- `PhotoDetailViewModel.getInitialPosition()`：优先按 `_currentPhotoId` 在当前列表定位（保留离开时那张），找不到再退回 `initialPhotoId`，最后 0。

**验证（模拟器 API 36）**：从详情页第 3 张进入编辑返回 → 仍为第 3 张；滑到第 4、5 张后进编辑返回 → 仍在第 4、5 张（含胶片条高亮）；调色保存返回 → 仍在被编辑的源照片（新副本另存并入库）；编辑后返回弹「放弃编辑？」点「放弃」→ 仍在原照片；返回后再次翻页正常。单测 + `assembleDebug` 通过。
