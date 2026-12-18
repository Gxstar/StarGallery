package com.gxstar.stargallery

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.animation.DecelerateInterpolator
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowInsetsCompat
import androidx.navigation.NavController
import androidx.navigation.NavOptions
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.ui.setupWithNavController
import com.gxstar.stargallery.databinding.ActivityMainBinding
import com.gxstar.stargallery.ui.common.GlassStyler
import dagger.hilt.android.AndroidEntryPoint
import kotlin.math.abs

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var navController: NavController
    private lateinit var swipeDetector: GestureDetector

    /** 导航选中镜片的当前进度：0=照片，1=相册。动画从这里插值到目标，避免快速连点跳变。 */
    private var navSelectionProgress = 0f
    private var navSelectionAnimator: ValueAnimator? = null
    private val argbEvaluator = ArgbEvaluator()

    /**
     * 本次手势是否从「可横向滚动的子容器」（如相册页回忆轮播）开始。
     * 这类手势交给子 View 自己滚动，不再参与首页 tab 的左右滑动切换，
     * 否则横滑回忆会同时触发 onFling 导致误切到照片页。
     */
    private var suppressTabSwipeForGesture = false

    /** 当前页面（照片/相册）注入的底部搜索圆点击回调 */
    private var bottomSearchOwner: Any? = null
    private var bottomSearchAction: (() -> Unit)? = null

    /** 搜索态/多选态时临时隐藏底部搜索圆（用 INVISIBLE 保持 tab 胶囊位置不跳动） */
    private var bottomSearchVisible = true

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        // 必须放在 Activity 层：FragmentContainerView 是 ViewGroup，子 View（RecyclerView）
        // 消费 ACTION_DOWN 后父容器的 OnTouchListener 永远不会被调用，手势收不到任何事件。
        // 这里只喂给 detector、不消费，super 照常分发，不影响网格滚动和详情页 ViewPager2。
        if (::swipeDetector.isInitialized) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    suppressTabSwipeForGesture = isTouchOnHorizontalScroller(ev.rawX, ev.rawY)
                }
            }
            if (!suppressTabSwipeForGesture) {
                swipeDetector.onTouchEvent(ev)
            }
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                suppressTabSwipeForGesture = false
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    /**
     * 判断屏幕坐标是否落在可横向滚动的 RecyclerView 内（仅当前可见、且确实有横向滚动余量）。
     * 单张回忆卡时没有滚动余量，仍允许用左右滑切 tab。
     */
    private fun isTouchOnHorizontalScroller(screenX: Float, screenY: Float): Boolean {
        val root = findViewById<View>(android.R.id.content) ?: return false
        return findHorizontalScrollerAt(root, screenX, screenY)
    }

    private fun findHorizontalScrollerAt(view: View, screenX: Float, screenY: Float): Boolean {
        if (view.visibility != View.VISIBLE) return false
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        val left = location[0]
        val top = location[1]
        if (screenX < left || screenX >= left + view.width ||
            screenY < top || screenY >= top + view.height
        ) return false

        if (view is androidx.recyclerview.widget.RecyclerView &&
            view.layoutManager?.canScrollHorizontally() == true &&
            (view.canScrollHorizontally(1) || view.canScrollHorizontally(-1))
        ) {
            return true
        }
        if (view is ViewGroup) {
            for (i in view.childCount - 1 downTo 0) {
                if (findHorizontalScrollerAt(view.getChildAt(i), screenX, screenY)) return true
            }
        }
        return false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 安装 SplashScreen (必须在 super.onCreate 之前调用)
        installSplashScreen()
        
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        
        // 显式确保系统栏透明（双重保险）
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        
        // 允许内容绘制到刘海屏区域（minSdk 35，直接启用）
        window.attributes.layoutInDisplayCutoutMode =
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupNavigation()
        setupBackPressedCallback()
        setupWindowInsets()
    }

    /**
     * 处理底部导航栏的 Insets，确保其在各机型上都能正确显示并避开系统导航栏
     * 针对悬浮样式的 bottom_nav，通过调整 Margin 来实现适配
     */
    private fun setupWindowInsets() {
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.bottomDock) { view, windowInsets ->
            val insets = windowInsets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            val params = view.layoutParams as ViewGroup.MarginLayoutParams

            // 基础 Margin (12dp) 加上系统导航栏的高度（对齐系统相册的贴底间距）
            val baseMarginBottom = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, 12f, resources.displayMetrics
            ).toInt()

            params.bottomMargin = baseMarginBottom + insets.bottom
            view.layoutParams = params

            windowInsets
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 屏幕旋转后重新应用底部导航栏的 insets（宽度由布局定死，不再按屏宽重算）
        binding.bottomDock.requestApplyInsets()
        // 屏幕旋转后重算导航形态（底部导航 / 侧边导航）
        applyNavigationVisibility()
    }

    private fun setupNavigation() {
        val navHostFragment = supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as NavHostFragment
        navController = navHostFragment.navController

        setupGlassNavBar()
        setupSwipeNavigation()
        // rail 不用 setupWithNavController：它用默认 NavOptions 硬切，没有切换动画。
        // 改成和手机端底部导航同一入口 navigateToTab（方向感知滑动过渡），
        // 选中态由下面的 onDestinationChangedListener 手动同步。
        binding.navigationRail.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.photosFragment -> { navigateToTab(R.id.photosFragment); true }
                R.id.albumsFragment -> { navigateToTab(R.id.albumsFragment); true }
                else -> false
            }
        }

        // 监听导航目标变化：同步 rail 菜单选中态 + 玻璃导航条选中态 + 控制导航栏（底部/侧边）显示/隐藏
        // 仅在首页网格和相册列表两个主页面显示，其余页面一律隐藏
        navController.addOnDestinationChangedListener { _, destination, _ ->
            binding.navigationRail.menu.findItem(destination.id)?.isChecked = true
            syncGlassNavSelection(destination.id)
            // 离开主页面再回来时恢复搜索圆可见（搜索/多选态在页面 view 重建时会重新设置）
            if (destination.id == R.id.photosFragment || destination.id == R.id.albumsFragment) {
                bottomSearchVisible = true
            }
            applyNavigationVisibility()
        }
        binding.navigationRail.menu.findItem(
            navController.currentDestination?.id ?: R.id.photosFragment
        )?.isChecked = true
        syncGlassNavSelection(navController.currentDestination?.id ?: R.id.photosFragment)
        applyNavigationVisibility()
    }

    /**
     * 浮动玻璃导航条。
     *
     * 自绘两个导航项而非使用 Material 的 BottomNavigationView：
     * 后者在 80dp 及以下会折叠文字标签、需 96dp 才稳定显示，条身过厚。
     *
     * 材质与详情页六块玻璃同一配方（2026-12 定稿，按 QWEA0 demo 校准）：
     * regular + blurAmount 0.055（比例值）+ glassTint 25% 白（nav_glass_tint）+ tintStrength 1.0
     * + adaptiveTint 关（无白纱层）；边缘高光 80f（量纲 0-100）+ 传感器高光 + 色散 0.10 +
     * bevel 14dp / refraction 7dp / edgeSoftness 3dp；阴影用系统 elevation 6dp + 圆角 outline。
     * 三个坑：
     * 1. `enableDynamicBackground` 没有 XML 属性，只能代码开启，否则玻璃只采样首帧。
     * 2. `backdropSource` 必须显式指到内容根容器，默认采样「直接父容器」会拍到空面板 → 死灰。
     * 3. `enableShadow` 是矩形灰块，必须关；改用 elevation 时父容器需 clipChildren=false。
     */
    private fun setupGlassNavBar() {
        GlassStyler.apply(binding.bottomNavGlass, binding.rootLayout)
        GlassStyler.apply(binding.bottomSearchGlass, binding.rootLayout)

        binding.btnSearchDock.setOnClickListener { bottomSearchAction?.invoke() }
        binding.navItemPhotos.setOnClickListener { navigateToTab(R.id.photosFragment) }
        binding.navItemAlbums.setOnClickListener { navigateToTab(R.id.albumsFragment) }

        // 选中镜片与前景色的初始定位由 setupNavigation 末尾的 syncGlassNavSelection 完成
    }

    /**
     * 当前主页面（照片/相册 Fragment）绑定底部搜索圆。
     * owner 用于防止旧页面 onDestroyView 时清掉新页面刚注册的回调。
     */
    fun bindBottomSearch(owner: Any, action: () -> Unit) {
        bottomSearchOwner = owner
        bottomSearchAction = action
        updateBottomSearchVisibility()
    }

    fun unbindBottomSearch(owner: Any) {
        if (bottomSearchOwner === owner) {
            bottomSearchOwner = null
            bottomSearchAction = null
        }
    }

    /** 搜索态/多选态临时隐藏搜索圆；用 INVISIBLE 保留占位，tab 胶囊不会横跳 */
    fun setBottomSearchVisible(visible: Boolean) {
        if (bottomSearchVisible == visible) return
        bottomSearchVisible = visible
        updateBottomSearchVisibility()
    }

    private fun updateBottomSearchVisibility() {
        if (!::binding.isInitialized) return
        val currentId = navController.currentDestination?.id
        val isMain = currentId == R.id.photosFragment || currentId == R.id.albumsFragment
        // 隐藏时用 GONE：tab 胶囊单独居中，避免整体向左偏 30dp 的失衡
        binding.bottomSearchGlass.visibility =
            if (isMain && bottomSearchVisible) View.VISIBLE else View.GONE
    }

    /**
     * 两个顶层 tab 之间切换。
     *
     * 照片页与相册页是平级的顶级页面：切换时把当前顶级页移出回退栈并保存其状态
     * （saveState），目标页若之前保存过状态则恢复（restoreState）。这样回退栈始终只
     * 有当前这一个顶级页——在相册页按系统返回会和照片页一样直接退出到桌面，
     * 不会退回照片页，同时由 Navigation 保存/恢复各 tab 的页面状态。
     *
     * 转场方向：去相册=整体向左滑（相册从右入、照片向左出）；回照片=反向。
     * 这里显式传 NavOptions 指定四段动画，不再依赖 action 上的动画配置。
     */
    private fun navigateToTab(destinationId: Int) {
        if (navController.currentDestination?.id == destinationId) return

        val toAlbums = destinationId == R.id.albumsFragment
        val currentId = navController.currentDestination?.id
        val options = NavOptions.Builder()
            .setEnterAnim(if (toAlbums) R.anim.slide_in_right else R.anim.slide_in_left)
            .setExitAnim(if (toAlbums) R.anim.slide_out_left else R.anim.slide_out_right)
            .setPopEnterAnim(if (toAlbums) R.anim.slide_in_left else R.anim.slide_in_right)
            .setPopExitAnim(if (toAlbums) R.anim.slide_out_left else R.anim.slide_out_right)
            .setLaunchSingleTop(true)
            .setRestoreState(true)
            .apply {
                if (currentId == R.id.photosFragment || currentId == R.id.albumsFragment) {
                    setPopUpTo(currentId, true, true)
                }
            }
            .build()

        navController.navigate(destinationId, null, options)
    }

    /**
     * 首页两个 tab 左右滑动切换：只创建 GestureDetector，事件由 Activity 的
     * dispatchTouchEvent() 喂入（见该方法注释：不能挂在 nav host 容器的
     * OnTouchListener 上，ViewGroup 的子 View 会吃掉事件）。
     *
     * 只喂不消费，网格滚动、详情页 ViewPager2、按钮全部照常工作；
     * onFling 里再判断当前 destination，只在 photosFragment / albumsFragment 之间生效。
     *
     * 这是 fling 触发的整页 slide（复用 nav_graph 上的 action 动画），不是跟手拖拽。
     */
    private fun setupSwipeNavigation() {
        val density = resources.displayMetrics.density
        val distanceThreshold = SWIPE_DISTANCE_DP * density
        val velocityThreshold = SWIPE_VELOCITY_DP * density
        swipeDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                if (e1 == null) return false
                val currentId = navController.currentDestination?.id
                if (currentId != R.id.photosFragment && currentId != R.id.albumsFragment) return false

                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if (abs(dx) < distanceThreshold || abs(dx) <= abs(dy)) return false
                if (abs(velocityX) < velocityThreshold) return false

                // 左滑前进到相册，右滑返回图库
                navigateToTab(if (dx < 0) R.id.albumsFragment else R.id.photosFragment)
                return true
            }
        })
    }

    /**
     * 把当前导航目的地反映到选中镜片：镜片平移 + 图标/文字颜色渐变合在同一个
     * ValueAnimator 里，duration 与页面切换动画（300ms）一致，两者同步推进。
     * 进度 0=照片、1=相册，动画从 navSelectionProgress 当前值出发，快速连点也不跳变。
     */
    private fun syncGlassNavSelection(destinationId: Int) {
        val target = if (destinationId == R.id.albumsFragment) 1f else 0f
        navSelectionAnimator?.cancel()
        if (navSelectionProgress == target) {
            applyNavSelectionProgress(target)
            return
        }
        navSelectionAnimator = ValueAnimator.ofFloat(navSelectionProgress, target).apply {
            duration = NAV_SELECTION_DURATION_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { applyNavSelectionProgress(it.animatedValue as Float) }
            start()
        }
    }

    /** 按进度 0~1 同时定位镜片、渐变两个 tab 的前景中心色。 */
    private fun applyNavSelectionProgress(progress: Float) {
        navSelectionProgress = progress
        // 镜片从 photos 位置（marginStart 4dp）平移一个 tab 宽到 albums 位置
        binding.navIndicator.translationX = progress * TAB_WIDTH_PX * resources.displayMetrics.density

        val idleColor = ContextCompat.getColor(this, R.color.nav_item_idle)
        val activeColor = ContextCompat.getColor(this, R.color.nav_item_active)
        // progress=0：照片 active / 相册 idle；progress=1：反过来
        paintNavItem(
            binding.ivNavPhotos, binding.tvNavPhotos,
            argbEvaluator.evaluate(progress, activeColor, idleColor) as Int
        )
        paintNavItem(
            binding.ivNavAlbums, binding.tvNavAlbums,
            argbEvaluator.evaluate(progress, idleColor, activeColor) as Int
        )
    }

    /**
     * 导航项前景色。导航胶囊是薄白纱玻璃 + adaptiveTint 明暗自适应，
     * 网格页背后以白色 surface 为主，前景色取 day/night 资源：
     * 选中近黑（夜间纯白），未选中中性灰。颜色由动画按进度插值得到。
     */
    private fun paintNavItem(
        icon: android.widget.ImageView,
        label: android.widget.TextView,
        color: Int
    ) {
        icon.setColorFilter(color)
        label.setTextColor(color)
    }

    /** 详情页把 HDR/广色域窗口色彩模式复位默认后置位，回到主页面时兑现一次渲染器重置 */
    private var pendingBottomGlassReset = false

    /**
     * 由 PhotoDetailFragment 在离开详情、窗口色彩模式从 HDR/WIDE 复位为默认时调用。
     * 见 [resetBottomGlassRenderers] 的说明。
     */
    fun onPhotoDetailWindowColorModeReset() {
        pendingBottomGlassReset = true
        // 导航 destination 回调可能早于 Fragment.onPause（此时已是主页面），
        // 所以在这里也尝试兑现，不能只等 applyNavigationVisibility
        maybeScheduleBottomGlassReset()
    }

    /** 已回到主页面且有待兑现的重置时，安排一次（+ 转场结束后兜底一次）渲染器重建 */
    private fun maybeScheduleBottomGlassReset() {
        if (!pendingBottomGlassReset) return
        val id = navController.currentDestination?.id
        if (id != R.id.photosFragment && id != R.id.albumsFragment) return
        pendingBottomGlassReset = false
        binding.bottomDock.post { resetBottomGlassRenderers() }
        binding.bottomDock.postDelayed({ resetBottomGlassRenderers() }, 320)
    }

    /**
     * 重建底部两个常驻玻璃的 AGSL 镜头渲染器。
     *
     * 底部导航/搜索胶囊是 Activity 级常驻视图，走库的 GlassLensRenderer（RenderNode 录制 + RuntimeShader）。
     * 浏览 HDR 照片时窗口切到 COLOR_MODE_HDR，打开信息卡 Dialog 后退出、窗口再切回 DEFAULT，
     * 旧渲染器的录制内容会停留在空白结果：玻璃每帧重绘都是白色，滚动也不恢复，只有切后台重新
     * attach 才正常（顶栏胶囊是 Fragment 内视图，返回时随页面重建所以不受影响）。
     * 这里在回到主页面、窗口已切回默认后重置渲染器，让下一帧按当前 SDR 窗口重建。
     */
    private fun resetBottomGlassRenderers() {
        GlassStyler.resetLensRenderer(binding.bottomNavGlass)
        GlassStyler.resetLensRenderer(binding.bottomSearchGlass)
    }

    /**
     * 平板（宽度 >= 600dp）使用左侧 NavigationRail，手机使用底部 BottomNavigationView。
     * 仅在首页网格与相册列表两个主页面显示导航，其余页面（详情/设置等）一律隐藏。
     * 同时处理屏幕旋转后的导航形态切换。
     *
     * 显隐作用在玻璃外层：底部导航现在由 bottomNavGlass 承载尺寸与可见性，
     * 内层 BottomNavigationView 只负责菜单内容。
     */
    private fun applyNavigationVisibility() {
        val isTablet = resources.configuration.screenWidthDp >= 600
        val currentId = navController.currentDestination?.id
        val isMain = currentId == R.id.photosFragment || currentId == R.id.albumsFragment
        binding.navigationRail.visibility = if (isMain && isTablet) View.VISIBLE else View.GONE
        binding.bottomDock.visibility = if (isMain) View.VISIBLE else View.GONE
        // 平板用左侧 rail 时隐藏 tab 胶囊，但底部 dock 的搜索圆仍保留
        binding.bottomNavGlass.visibility = if (isTablet) View.GONE else View.VISIBLE
        updateBottomSearchVisibility()
        if (isMain) {
            maybeScheduleBottomGlassReset()
        }
        // 平板模式只剩搜索圆：贴右下角而不是孤零零悬在底部正中
        val lp = binding.bottomDock.layoutParams as androidx.constraintlayout.widget.ConstraintLayout.LayoutParams
        val targetBias = if (isMain && isTablet) 1f else 0.5f
        val targetEnd = if (isMain && isTablet) (16f * resources.displayMetrics.density).toInt() else 0
        val targetStart = 0
        if (lp.horizontalBias != targetBias || lp.marginEnd != targetEnd || lp.marginStart != targetStart) {
            lp.horizontalBias = targetBias
            lp.marginEnd = targetEnd
            lp.marginStart = targetStart
            binding.bottomDock.layoutParams = lp
        }
    }
    
    private fun setupBackPressedCallback() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // 临时禁用自身再转发，让其他 OnBackPressedCallback（如选择模式退出）
                // 有机会优先处理；所有 Fragment 一视同仁，原先的 if/else 两分支完全相同。
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        })
    }

    companion object {
        private const val SWIPE_DISTANCE_DP = 120f
        private const val SWIPE_VELOCITY_DP = 120f
        /** 单个 tab 宽（dp），与 activity_main(.xml) 里 navItem 的 84dp 一致 */
        private const val TAB_WIDTH_PX = 84f
        /** 选中镜片过渡时长，与 nav_graph 的 slide 动画 300ms 对齐 */
        private const val NAV_SELECTION_DURATION_MS = 300L
    }

}
