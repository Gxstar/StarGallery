---
name: Mobile UI Design
description: 设计并实现好看的移动端界面（Material Design 3 + StarGallery 液态玻璃风格）。涉及 UI 设计、界面实现、视觉规范、配色字体间距、设计审查时使用。
---

# 移动端界面设计

为 StarGallery（Android / Kotlin / XML / Material）设计并实现高质量界面。目标：产出符合统一设计系统、在真机/模拟器上验证过的"好看且可用"的界面。

## 何时使用

- 设计新界面或重做现有界面
- 实现 XML 布局 / 视图 / 组件
- 需要配色、字体、间距、圆角、阴影等视觉规范
- 对界面做设计审查（对比度、一致性、可访问性）

## 核心设计原则（Material Design 3）

- **触控目标 ≥ 48dp**；图标常用 24dp，圆钮常用 46dp
- **间距走 4dp 网格**：4 / 8 / 12 / 16 / 24，不要自造任意值
- **圆角**：卡片 12–16dp；胶囊/正圆按钮用 `min(w,h)/2`
- **层级靠 elevation + 柔和阴影**，不要只靠描边；白底上玻璃显形靠阴影 + tint
- **动效**：转场 200–300ms；缓动用 `DecelerateInterpolator` / `FastOutSlowInInterpolator`
- **双主题**：day / night 都要检查，颜色用 `@color/...` 资源而非硬编码

## StarGallery 设计系统

液态玻璃配方、配色、字体层级、间距规范与关键坑位见 `references/design-system.md`。**实现前必读**，尤其是玻璃 `backdropSource`、`edgeHighlightOpacity` 量纲、阴影裁切这几条——都是踩过的坑。

## 工作流

1. **明确目标**：要设计/修改哪个屏幕，用户任务是什么。
2. **视觉概念稿（可选）**：需要先看视觉方向时，生成**自包含 HTML 网页版 mockup**（内嵌样式与截图，可直接浏览器打开/转 PDF）。不依赖图像模型；`generate_image` 仅在其模型可用时作为补充。
3. **实现**：按 `references/design-system.md` 的设计系统写 Android XML / Material 布局，复用现有资源与组件。
4. **真机验证**：用 `mobile` MCP 在模拟器/真机上看效果——
   - `mobile_list_elements_on_screen` 读界面层级（拿元素 ref，精准操作）
   - `mobile_take_screenshot` / `mobile_save_screenshot` 看视觉
   - `mobile_click_on_screen_at_coordinates` 等做交互验证
5. **迭代**：按下方审查清单逐项检查，不达标就改。

## 设计审查清单

- [ ] 文字/图标在底色上对比度足够（尤其深色照片上的玻璃次级文字用 `detail_glass_text_secondary`）
- [ ] day / night 双主题都验证过
- [ ] 触控目标 ≥ 48dp，inset 用 `systemBars`（不塞进玻璃内部 padding）
- [ ] 每个玻璃块都 `enableDynamicBackground=true`，翻页/拖动时无"卡住"的玻璃块
- [ ] 阴影未被父容器裁切（`clipChildren=false` + `clipToPadding=false`）
- [ ] 颜色/间距/圆角与设计系统 token 一致，没有自造值
- [ ] 按压反馈用 `@drawable/ripple_circle`（圆形 mask），不用矩形 ripple