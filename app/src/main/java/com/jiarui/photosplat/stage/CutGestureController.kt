package com.jiarui.photosplat.stage

import android.util.Log
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.tracking.hand.HandAim
import com.pico.spatial.tracking.hand.HandJoint
import com.pico.spatial.tracking.hand.HandPose
import com.pico.spatial.tracking.hand.HandTrackingData
import com.pico.spatial.tracking.hand.HandTrackingProvider
import kotlin.math.abs

private const val TAG = "PhotoSplat"

/** 两点定线切割的三个阶段。 */
internal enum class CutPhase {
    /** 等第一次捏合，定起点 P0。 */
    IDLE,

    /** 已记录 P0，等松手、移开、再捏一次定 P1。 */
    WAITING_P1,

    /** 直线已生成，等待面板确认。 */
    PREVIEW,
}

/**
 * 两点定出来的切割平面，所有向量都在 **Stage 内容空间**（root 局部空间）。
 *
 * [normal] 恒等于 `cross(dir, gaze)`：平面同时包含笔画方向和视线方向，
 * 从用户眼睛看过去切面正好退化成他画的那条线，所以没有视差。
 *
 * 代价是眼睛近似落在平面内，"靠近/远离我"退化成"线的上方/下方（或左/右）"，
 * 所以确认面板给的是「保留上方 / 保留下方」这类文案。
 */
internal data class CutPlane(
    val point: Vector3,
    val normal: Vector3,
    val dir: Vector3,
    val start: Vector3,
    val end: Vector3,
)

/** 切割手势控制器向页面要的东西，以及回写的结果。 */
internal interface CutHost {
    /** Stage 内容空间的参照实体（identity）。手部/眼睛的全局坐标先换算到它的局部空间。 */
    val stageRoot: Entity?

    /** 高斯模型节点。切面最后要换算到它的局部空间才能发给服务端。 */
    val modelNode: Entity?

    /** 眼睛位置（Stage 空间）。 */
    val eyeStage: Vector3

    /** 视线方向（Stage 空间，单位向量）。眼动拿不到时由头显朝向兜底。 */
    val gazeStage: Vector3

    /** 模型包围盒中心（Stage 空间，已含 1.15 倍外扩）。射线就打这个盒子上。 */
    val modelBoundsCenter: Vector3

    /** 模型包围盒半长（Stage 空间，已含 1.15 倍外扩）。 */
    val modelBoundsHalfExtent: Vector3

    /** 确认面板中心（Stage 空间）。在这里捏合要忽略，避免和按钮点击打架。 */
    val panelCenterStage: Vector3

    fun onCutPhase(phase: CutPhase)

    /** P0 落点标记（null = 清除）。 */
    fun onCutMark(point: Vector3?)

    fun onCutPlane(plane: CutPlane?)

    fun onCutStatus(text: String)
}

/**
 * 两点定线切割状态机：IDLE →（捏合记 P0）→ WAITING_P1 →（再捏合记 P1）→ PREVIEW。
 *
 * 不采样连续轨迹：两次捏合各取一个"手部射线 ∩ 模型包围盒"的交点，
 * 中间移动时什么都不画，避免手抖把线画成毛线团。
 *
 * 纯同步、无挂起，由页面的 16ms 循环驱动 tick()，和 PickupController 一致。
 */
internal class CutGestureController(
    private val hands: HandTrackingProvider,
    private val host: CutHost,
) {
    var phase: CutPhase = CutPhase.IDLE
        private set

    var plane: CutPlane? = null
        private set

    var active: Boolean = false
        private set

    private var p0: Vector3? = null
    private var lastPressed = false
    private var idleFrames = 100
    private var phaseSince = 0L

    fun begin() {
        active = true
        p0 = null
        plane = null
        lastPressed = false
        idleFrames = 100
        phaseSince = System.currentTimeMillis()
        setPhase(CutPhase.IDLE)
        host.onCutMark(null)
        host.onCutPlane(null)
        host.onCutStatus("捏一下，定起点")
    }

    fun end() {
        active = false
        p0 = null
        plane = null
        host.onCutMark(null)
        host.onCutPlane(null)
    }

    /** 面板上的「取消」：清掉两个点，回到等捏合。 */
    fun cancel() {
        p0 = null
        plane = null
        lastPressed = true // 避免同一帧的捏合立刻被当成新的起点
        phaseSince = System.currentTimeMillis()
        setPhase(CutPhase.IDLE)
        host.onCutMark(null)
        host.onCutPlane(null)
        host.onCutStatus("已取消，捏一下重新定起点")
    }

    /**
     * 把切面换算到模型局部坐标系。
     *
     * 点用 `node.convertPositionFrom(p, root)` 直接求逆（SDK 内部处理非均匀缩放和 ySign/zSign 的负号）；
     * 法线用两点差分，避开逆转置矩阵，也不会被负缩放的方向搞反。
     */
    fun toModelSpace(): Pair<Vector3, Vector3>? {
        val p = plane ?: return null
        val node = host.modelNode ?: return null
        val root = host.stageRoot ?: return null
        val pm = node.convertPositionFrom(p.point, root)
        val shifted = node.convertPositionFrom(p.point + p.normal * 0.01f, root)
        val nm = (shifted - pm).normalize()
        if (!nm.isFinite() || nm.length() < 1e-4f) return null
        return pm to nm
    }

    fun tick() {
        if (!active || phase == CutPhase.PREVIEW) return
        val root = host.stageRoot ?: return
        val data = runCatching { hands.latestData }.getOrNull() ?: return

        val sample = sampleHand(data, root)
        val pressed = sample != null
        val rising = pressed && !lastPressed && idleFrames >= 2
        if (pressed) idleFrames = 0 else idleFrames++
        lastPressed = pressed

        val now = System.currentTimeMillis()
        if (now - phaseSince > TIMEOUT_MS) {
            p0 = null
            phaseSince = now
            setPhase(CutPhase.IDLE)
            host.onCutMark(null)
            host.onCutStatus("太久没动作，重新捏一下定起点")
            return
        }

        when (phase) {
            CutPhase.IDLE -> {
                if (!rising) return
                val s = sample ?: return
                val reject = gate(s)
                if (reject != null) {
                    host.onCutStatus(reject)
                    return
                }
                val hit = intersect(s.origin, s.dir) ?: run {
                    host.onCutStatus("手没指向模型，先指过去再捏")
                    return
                }
                p0 = hit
                phaseSince = now
                setPhase(CutPhase.WAITING_P1)
                host.onCutMark(hit)
                host.onCutStatus("起点已记录 · 松手移到终点，再捏一下")
                Log.i(TAG, "cut P0=$hit")
            }

            CutPhase.WAITING_P1 -> {
                if (!rising) return
                val s = sample ?: return
                val reject = gate(s)
                if (reject != null) {
                    host.onCutStatus(reject)
                    return
                }
                val hit = intersect(s.origin, s.dir) ?: run {
                    host.onCutStatus("没打到模型，再指一次")
                    return
                }
                val a = p0 ?: return
                val span = distance(a, hit)
                if (span < MIN_SPAN_METERS) {
                    host.onCutStatus("两点太近（${(span * 100).toInt()}cm），再捏一次定终点")
                    return
                }
                buildPlane(a, hit)
            }

            CutPhase.PREVIEW -> Unit
        }
    }

    // ------------------------------------------------------------------ 内部

    private fun buildPlane(a: Vector3, b: Vector3) {
        val dir = (b - a).normalize()
        val gaze = host.gazeStage
        var n = Vector3.cross(dir, gaze)
        if (n.length() < DEGENERATE) {
            // 两个点几乎沿视线方向排布：退而用世界竖直方向定平面，至少不会炸
            n = Vector3.cross(dir, Vector3(0f, 1f, 0f))
            if (n.length() < DEGENERATE) n = Vector3.cross(dir, Vector3(1f, 0f, 0f))
        }
        if (n.length() < 1e-5f) {
            p0 = null
            phaseSince = System.currentTimeMillis()
            setPhase(CutPhase.IDLE)
            host.onCutMark(null)
            host.onCutStatus("这一刀方向不确定，换个位置再定两点")
            return
        }
        val normal = n.normalize()
        // 平面点取"模型中心在这条线上的投影"，刀口才会正落在模型上
        val center = host.modelBoundsCenter
        val along = Vector3.dot(center - a, dir)
        val point = a + dir * along

        plane = CutPlane(point = point, normal = normal, dir = dir, start = a, end = b)
        phaseSince = System.currentTimeMillis()
        setPhase(CutPhase.PREVIEW)
        host.onCutPlane(plane)
        host.onCutStatus("直线已生成 · 选择保留哪一侧")
        Log.i(TAG, "cut P1=$b plane point=$point normal=$normal")
    }

    /**
     * 手部射线与**模型包围盒**求交（slab 法），返回射线进入盒子的那个点。
     *
     * 3DGS 没有物理碰撞体，这是唯一能拿到"贴着模型表面的 3D 点"的办法。
     * 盒子在 enterCutMode 时已经按 1.15 倍外扩过，保证打到高斯点边缘时也能命中。
     */
    private fun intersect(origin: Vector3, dir: Vector3): Vector3? {
        val c = host.modelBoundsCenter
        val h = host.modelBoundsHalfExtent
        if (h.x <= 1e-4f || h.y <= 1e-4f || h.z <= 1e-4f) return null

        // 手已经伸进盒子里了：这一帧没有"表面交点"，跳过，避免点扎进模型内部
        if (abs(origin.x - c.x) <= h.x &&
            abs(origin.y - c.y) <= h.y &&
            abs(origin.z - c.z) <= h.z
        ) return null

        var tMin = 0.02f
        var tMax = 6f
        for (axis in 0..2) {
            val o = when (axis) { 0 -> origin.x; 1 -> origin.y; else -> origin.z }
            val d = when (axis) { 0 -> dir.x; 1 -> dir.y; else -> dir.z }
            val cc = when (axis) { 0 -> c.x; 1 -> c.y; else -> c.z }
            val hh = when (axis) { 0 -> h.x; 1 -> h.y; else -> h.z }
            if (abs(d) < 1e-6f) {
                if (abs(o - cc) > hh) return null
            } else {
                var t1 = (cc - hh - o) / d
                var t2 = (cc + hh - o) / d
                if (t1 > t2) {
                    val tmp = t1
                    t1 = t2
                    t2 = tmp
                }
                if (t1 > tMin) tMin = t1
                if (t2 < tMax) tMax = t2
                if (tMin > tMax) return null
            }
        }
        return origin + dir * tMin
    }

    /** 空间闸门：捏合的位置要离面板够远、别贴着眼睛。 */
    private fun gate(s: Sample): String? {
        if (distance(s.pinch, host.panelCenterStage) < PANEL_EXCLUDE_METERS) {
            return "别在面板上捏，手往模型那边挪一点"
        }
        if (distance(s.pinch, host.eyeStage) < 0.12f) return "离眼睛太近，往前伸一点"
        return null
    }

    private class Sample(val origin: Vector3, val dir: Vector3, val pinch: Vector3)

    /** 取捏合那只手的射线：优先 SDK 的 HandAim，退化到"食指根 → 食指尖"。 */
    private fun sampleHand(data: HandTrackingData, root: Entity): Sample? {
        var found: Sample? = null
        listOf(data.right to data.rightAim, data.left to data.leftAim).forEach { (hand, aim) ->
            if (found != null || hand == null || !hand.isTracked()) return@forEach
            val thumb = hand.get(HandJoint.Index.THUMB_TIP).position
            val index = hand.get(HandJoint.Index.INDEX_TIP).position
            if (distance(thumb, index) >= PINCH_ON_METERS) return@forEach
            val pinchRaw = Vector3(
                (thumb.x + index.x) * 0.5f,
                (thumb.y + index.y) * 0.5f,
                (thumb.z + index.z) * 0.5f,
            )
            val ray = rayOf(hand, aim, root) ?: return@forEach
            val pinch = runCatching { root.convertPositionFrom(pinchRaw, null) }.getOrNull()
                ?: return@forEach
            found = Sample(ray.first, ray.second, pinch)
        }
        return found
    }

    private fun rayOf(hand: HandPose, aim: HandAim?, root: Entity): Pair<Vector3, Vector3>? {
        val originRaw: Vector3
        val dirRaw: Vector3
        if (aim != null && aim.isReady) {
            originRaw = aim.aimPose.position
            dirRaw = aim.aimPose.rotation.rotateVector(Vector3(0f, 0f, -1f))
        } else {
            val prox = hand.get(HandJoint.Index.INDEX_PROXIMAL).position
            val tip = hand.get(HandJoint.Index.INDEX_TIP).position
            val v = tip - prox
            if (v.length() < 1e-4f) return null
            originRaw = prox
            dirRaw = v.normalize()
        }
        // 方向也走换算：root 不是 identity 时直接用全局方向会有偏差
        val a = runCatching { root.convertPositionFrom(originRaw, null) }.getOrNull() ?: return null
        val b = runCatching {
            root.convertPositionFrom(originRaw + dirRaw * 0.2f, null)
        }.getOrNull() ?: return null
        val d = b - a
        if (d.length() < 1e-5f) return null
        return a to d.normalize()
    }

    private fun HandPose.isTracked(): Boolean {
        val wrist = this[HandJoint.Index.WRIST].position
        if (wrist.length() < 1e-3f) return false
        if ((this[HandJoint.Index.MIDDLE_PROXIMAL].position - wrist).length() < 0.03f) return false
        if ((this[HandJoint.Index.MIDDLE_TIP].position - wrist).length() < 0.03f) return false
        return true
    }

    private fun setPhase(next: CutPhase) {
        phase = next
        host.onCutPhase(next)
    }

    private companion object {
        /** 捏合判定（拇指-食指间距，米）。 */
        const val PINCH_ON_METERS = 0.032f

        /** 两点最小间距：太短的话方向噪声会把切面甩歪。 */
        const val MIN_SPAN_METERS = 0.10f

        /** cross 长度小于这个值说明两点连线和视线几乎平行，切面方向不可信。 */
        const val DEGENERATE = 0.15f

        /** 确认面板附近的排除半径（米）。 */
        const val PANEL_EXCLUDE_METERS = 0.40f

        const val TIMEOUT_MS = 30_000L
    }
}
