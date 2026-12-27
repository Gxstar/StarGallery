# StarGallery 设计系统

实现 mobile-ui-design 相关界面前必读。所有值都是项目已定稿的配方，**不要自造**。

## 1. 液态玻璃配方（详情页六块玻璃 + 底部导航，同一套）

视觉基准是系统相册（HyperOS）底部胶囊，最终定调为"更透而不是更白"。

**材质参数（XML/代码一致）：**
- `glassMaterial = regular`（不要用 `clear`——clear 自带压暗层，压白底发灰）
- `blurAmount = "0.055"`（**0~1 比例值，不是像素**）
- `glassTint = @color/nav_glass_tint`（day `#40FFFFFF` 25% 白 / night `#401C1C1E`）
- `glassTintStrength = "1.0"`
- `adaptiveTint = false`

**库参数（小控件尺度，按官方 demo 校准）：**
- `enableEdgeHighlight = true`，`edgeHighlightOpacity = 80f`（**量纲 0–100**；误填 0.5f≈0.5% 等于关闭，是"只有描边没高光"的元凶）
- `enableSensorHighlight = true`
- `dispersionStrength = 0.10f`，`saturation = 150f`
- `bevelWidth = 14dp`，`refractionHeight = 7dp`，`edgeSoftness = 3dp`（代码里 `14f * density` 等，px）
- `pressScale` 保持库默认 0.95

**关键坑位（都踩过）：**
- `backdropSource` **必须手动指到内容根容器**（详情页 `rootContainer`，底部导航 `rootLayout`）。库默认捕获"直接父容器"，玻璃挂在透明容器里会拍到空面板 → 玻璃永远是死灰。
- **没有白纱/灰描边**：`detail_glass_fill` / `detail_glass_stroke` 均透明，内层 shell 只是占位。玻璃的白色只由 `nav_glass_tint` 25% 白承担。旧 80% 白纱配方已废。
- **阴影不用库的 `enableShadow`**（它按 View 矩形画灰色块，圆钮会露方形边角）。改用系统 `elevation = 6dp` + 自定义圆角 `ViewOutlineProvider`（`outline.setRoundRect(0,0,w,h, min(w,h)/2)`）。
- **父容器必须 `clipChildren=false` + `clipToPadding=false`**：底部工具栏被玻璃贴满时，向下溢出的阴影会被裁平，露出白底像"白块盖住阴影"。
- **按压水波纹**用 `@drawable/ripple_circle`（oval mask），不要用 `?attr/selectableItemBackgroundBorderless`（矩形 mask，圆钮上会出方形灰底）。
- **每个玻璃块都要 `enableDynamicBackground=true`**，漏一块翻页时那块会卡住不跟随。
- **不要自绘光泽层**（试过 GlassSheenDrawable，白底上突兀已删）。白底显形靠 tint 白 + 完整阴影 + 库 rim。

## 2. 配色

| 资源 | day | night | 用途 |
|------|-----|-------|------|
| `nav_glass_tint` | `#40FFFFFF` | `#401C1C1E` | 玻璃 tint（25% 散射） |
| `nav_item_active` | `#000000` | （白） | 导航选中前景 |
| `nav_item_idle` | `#3A3A40` | （灰白） | 导航未选中前景 |
| `glass_indicator_bg` | `#29000000` | `#29FFFFFF` | 选中镜片（半透明，随底色自适应） |
| `detail_glass_text_secondary` | `#3C3C3E` | `#D1D1D6` | 玻璃上次级文字（bold） |
| `heart_red` | — | — | 收藏实心红心 |

- 详情页背景保持浅色白底（`rootContainer = ?attr/colorSurface`），**不要改深色底**。
- 玻璃上次级文字必须用 `detail_glass_text_secondary` + bold，普通 `text_secondary` 压在透底玻璃上会融掉。

## 3. 底部导航（浮动液态玻璃胶囊）

- 尺寸定死 XML：`176dp × 56dp`，`cornerRadius = 28dp`，左右居中，`marginBottom = 12dp`
- 宽度 = 4dp padding + 2 × 84dp 导航项 + 4dp padding。**容器宽度不由代码按屏宽计算**（旧的 `applyBottomNavWidth()` 已删，会覆盖 XML 宽度）
- 选中镜片：底层单个 `navIndicator`（`bg_nav_indicator`，四边 inset 3/4dp + 24dp 圆角），`syncGlassNavSelection()` 用 ValueAnimator 把 `translationX` 从 0 滑到 84dp，与页面切换 300ms 同步
- 前景色 `applyNavSelectionProgress(progress)` 用 `ArgbEvaluator` 在 active/idle 间按进度插值，和镜片位移同一 animator
- insets：`systemBars.bottom` 加到 `bottomMargin`，基础 12dp

## 4. 详情页顶/底浮动玻璃（六块）

- 顶部 `topOverlay`：`glassBack`（46dp 正圆，左 18dp）+ `glassDateCapsule`（46dp 胶囊，tvDate/tvInfo 双行）+ `glassMore`（46dp 正圆，右 18dp）
- 底部 `bottomOverlay`：`filmstrip`（44dp 横向 RV）+ `bottomBar` 行（`glassShare` 46dp 圆 / `glassActions` 46dp 三键胶囊 / `glassDelete` 46dp 圆）
- inset 只加在容器上：`topOverlay.paddingTop = systemBars.top`、`bottomOverlay.paddingBottom = 12dp + systemBars.bottom`。**绝不把 inset 塞进玻璃内部 padding**
- 底栏纯图标（24dp，tint `nav_item_active`），无文字标签

## 5. 字体 / 间距 / 圆角速查

- 间距：4dp 网格（4/8/12/16/24）
- 圆角：卡片 12–16dp；正圆/胶囊 `min(w,h)/2`
- 图标 24dp；圆钮 46dp；导航项高 56dp
- 分组头"N张"小字：12sp `text_secondary`，基线对齐
- 缩略图角标（HDR/RAW/过期）：`bg_thumb_tag`（4dp 圆角 + 60% 黑）

## 6. 验证手段

- 模拟器/真机用 `mobile` MCP：`mobile_list_elements_on_screen`（读层级拿 ref）、`mobile_take_screenshot`（看视觉）、`mobile_click_on_screen_at_coordinates`（交互）
- 截图对比 day / night 两套主题
- 玻璃效果重点检查：无死灰块、无方形 ripple、阴影不被裁、翻页无卡住