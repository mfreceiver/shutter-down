// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.grid.LazyGridItemScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset

/**
 * 动效 token（克制原则）。时长三档 + 两条强调缓动 + 标准缓动，集中在此处，避免各屏散落魔数。
 *
 * **安全边界（不变量 6）**：锁相关内容（LockGate / StartupGate 的内容切换）永不使用本文件的任何
 * 退出/交叉动画——回前台首帧之前必须已上锁，不能让旧内容在动画里多停留一帧。
 */
internal object Motion {
    const val Short = 150
    const val Medium = 250
    const val Long = 350

    /** M3 Emphasized Decelerate：进入。 */
    val EmphasizedDecelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)

    /** M3 Emphasized Accelerate：退出。 */
    val EmphasizedAccelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)

    /** 标准缓动（等价 FastOutSlowIn）。 */
    val Standard = FastOutSlowInEasing

    fun <T> short(): FiniteAnimationSpec<T> = tween(Short, easing = Standard)
    fun <T> medium(): FiniteAnimationSpec<T> = tween(Medium, easing = Standard)
    fun <T> long(): FiniteAnimationSpec<T> = tween(Long, easing = Standard)
    fun <T> enter(durationMillis: Int = Medium): FiniteAnimationSpec<T> = tween(durationMillis, easing = EmphasizedDecelerate)
    fun <T> exit(durationMillis: Int = Short): FiniteAnimationSpec<T> = tween(durationMillis, easing = EmphasizedAccelerate)

    /**
     * 全局顶栏收放（CollapsibleChrome）的缓动，随方向与 photo 路由转场一致：进入沉浸查看器 = 与 photoEnter 同为
     * EmphasizedDecelerate；返回（顶栏展开）= 与 photoLeave 同为 EmphasizedAccelerate。时长同为 Long。
     */
    fun chromeEasing(toImmersive: Boolean): CubicBezierEasing =
        if (toImmersive) EmphasizedDecelerate else EmphasizedAccelerate

    fun <T> chrome(toImmersive: Boolean): FiniteAnimationSpec<T> = tween(Long, easing = chromeEasing(toImmersive))

    // ---- 2026-11-08（增加动画）新增 token / helper ----

    /** 进度条平滑时长（字节/张数进度是离散上报，线性 300ms 抹成匀速推进；仅视觉）。 */
    const val Progress = 300

    /** 进度条平滑规格：线性缓动，避免阶梯进度在每次上报时"先快后慢"。 */
    fun <T> progress(): FiniteAnimationSpec<T> = tween(Progress, easing = LinearEasing)

    /** 选取态/启用态等"颜色或透明度"类的小状态切换：Short 150ms 标准缓动（= [short]，语义别名）。 */
    fun <T> state(): FiniteAnimationSpec<T> = short()

    /** 显隐：进入 Medium 250ms（EmphasizedDecelerate）淡入 + 纵向展开。 */
    val AppearEnter get() = fadeIn(enter<Float>()) + expandVertically(enter())

    /** 显隐：退出 Medium 250ms（EmphasizedAccelerate）淡出 + 纵向收起。 */
    val AppearExit get() = fadeOut(exit<Float>(Medium)) + shrinkVertically(exit(Medium))

    /**
     * 同位替换的淡入淡出（顶栏标题、导航图标、操作区等）：Short 150ms 交叉淡化，尺寸变化走 [SizeTransform] 默认动画
     * （clip = false，避免裁掉阴影/涟漪）。**不得用于 LockGate / StartupGate 的内容切换（不变量 6）。**
     */
    fun fadeThrough(): ContentTransform =
        ContentTransform(
            targetContentEnter = fadeIn(short<Float>()),
            initialContentExit = fadeOut(short<Float>()),
            sizeTransform = SizeTransform(clip = false),
        )

    /**
     * 系统「移除动画」/ 动画时长缩放：Compose 的 animate*AsState / AnimatedVisibility / animateItem / Animatable 已自动
     * 跟随系统 ANIMATOR_DURATION_SCALE（MotionDurationScale，缩放为 0 时直接到位）；但 Coil 的 crossfade 不跟随，
     * 故在此集中读取。读取失败（异常）按 1f（正常动画）处理。
     *
     * 缩略图每个格子、每次请求都会调用，故短时缓存（[SCALE_CACHE_MS]）而不是每次读 Settings.Global（一次 ContentResolver
     * 查询）；用户在系统里改了动画开关，最迟 [SCALE_CACHE_MS] 后新请求即按新值处理（关动画时 crossfade=0 的行为不变）。
     */
    fun animatorScale(context: Context): Float {
        val now = SystemClock.elapsedRealtime()
        val readAt = scaleReadAt
        if (readAt != NEVER_READ && now - readAt in 0 until SCALE_CACHE_MS) return cachedScale
        val fresh = runCatching { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) }
            .getOrDefault(1f)
        cachedScale = fresh
        scaleReadAt = now
        return fresh
    }

    private const val SCALE_CACHE_MS = 2_000L
    private const val NEVER_READ = -1L // 注意：本对象内 `Long` 是时长常量（350），不能写 Long.MIN_VALUE
    @Volatile private var cachedScale = 1f
    @Volatile private var scaleReadAt = NEVER_READ

    /** 用户是否在系统里关闭了动画（开发者选项「动画时长缩放」= 关，或无障碍「移除动画」）。 */
    fun isReduced(context: Context): Boolean = animatorScale(context) == 0f

    /** Coil 缩略图淡入时长：移除动画时为 0（不渐显），否则 [Short]。 */
    fun crossfadeMillis(context: Context): Int = if (isReduced(context)) 0 else Short
}

/**
 * AnimatedContent / AnimatedVisibility 内容的"可交互"判定（纯函数，可单测）：只有目标态为 [EnterExitState.Visible]
 * （含进入中）才可交互；退出中的旧内容（目标态 PostExit）在淡出的 150ms 内仍在屏幕上、仍能被点到，
 * 点击会读到"最新"外部状态而误操作（如返回图库后点淡出中的返回箭头 → 弹掉起始目的地）。
 */
internal fun isInteractiveEnterExit(target: EnterExitState): Boolean = target == EnterExitState.Visible

/** 当前内容是否未处于退出中（读 [AnimatedVisibilityScope.transition] 的目标态）；组合期与点击回调内均可调用。 */
internal fun AnimatedVisibilityScope.isSettled(): Boolean = isInteractiveEnterExit(transition.targetState)

/**
 * [interactive] 为 false 时在 Initial 阶段先于子节点吞掉全部指针事件，子按钮收不到点击（同 CollapsibleChrome 的做法）。
 * 与点击回调内的 [isSettled] 复核搭配：前者拦触摸，后者兜底（无障碍点击等不经指针事件的路径）。
 */
internal fun Modifier.blockPointerUnless(interactive: Boolean): Modifier =
    if (interactive) this else this.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
        }
    }

/** 容器内容尺寸变化（展开/收起、行增删）平滑过渡：Medium 250ms。 */
internal fun Modifier.motionSize(): Modifier = this.animateContentSize(animationSpec = Motion.medium())

/** 列表项增删/重排：淡入 150ms、位移弹簧 MediumLow（仅用于已稳定 key 的 item；index-key 的列表不加）。 */
internal fun Modifier.motionItem(scope: LazyItemScope): Modifier = with(scope) {
    this@motionItem.animateItem(
        fadeInSpec = tween(Motion.Short, easing = Motion.Standard),
        placementSpec = spring(stiffness = Spring.StiffnessMediumLow, visibilityThreshold = IntOffset.VisibilityThreshold),
        fadeOutSpec = tween(Motion.Short, easing = Motion.Standard),
    )
}

internal fun Modifier.motionItem(scope: LazyGridItemScope): Modifier = with(scope) {
    this@motionItem.animateItem(
        fadeInSpec = tween(Motion.Short, easing = Motion.Standard),
        placementSpec = spring(stiffness = Spring.StiffnessMediumLow, visibilityThreshold = IntOffset.VisibilityThreshold),
        fadeOutSpec = tween(Motion.Short, easing = Motion.Standard),
    )
}
