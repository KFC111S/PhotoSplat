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

/** 两点定线切割的两个阶段。 */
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
 * [normal] = cross(dir, gaze)：平面同时包含笔画方向和视线方向，
 * 从用户眼睛看过去切面正好退化成那条线，所以没有视差。
 * 平面是无限大的，[point] 的深度不影响切割结果。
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

    /** 眼睛位置（Stage 空间），只用于面板闸门。 */
    val eyeStage: Vector3

    /** 视线方向（Stage 空间，单位向量）。只用于算切面法线。 */
    val gazeStage: Vector3

    /** 碰撞盒中心（Stage 空间）。 */
    val modelBoundsCenter: Vector3

    /** 碰撞盒半长（Stage 空间）。 */
    val modelBoundsHalfExtent: Vector3

    /** 面板中心（Stage 空间）。在这里捏合要忽略，避免和按钮点击打架。 */
    val panelCenterStage: Vector3

    fun onCutPhase(phase: CutPhase)

    /** 起点标记 / 起点的实时候选点（null = 清除）。 */
    fun onCutMark(point: Vector3?)

    /** 终点的实时候选点（null = 清除）。 */
    fun onCutMark2(point: Vector3?)

    fun onCutPlane(plane: CutPlane?)

    fun onCutStatus(text: String)
}

/**
 * 两点定线切割状态机。
 *
 * 关键手感：**按住时实时显示落点候选，松手才真正落点**。
 * 之前是"捏下的那一瞬间就落点"，用户很难在那一刻刚好瞄准，
 * 所以总觉得点放不准；现在可以按住 → 看着光球调整 → 松手确认。
 *
 * 取点保持最初那版：手部射线 ∩ 碰撞盒 AABB 的进入点。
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
    /** 正在按住拖动画线（P0 已落点，松手时生成切割线）。 */
    private var dragging = false
    private var lastPressed = false

    /** 捏合锁存：按下用严格阈值，松开用宽松阈值。 */
    private var pinchLatched = false

    /** 起手蓄力：必须连续松开 ARM_FRAMES 帧才允许落点，防误触。 */
    private var armed = false

    /** 按住期间最新的**有效**候选点，松手时用它落点。 */
    private var aimHit: Vector3? = null

    /** 候选点的时间戳：松手瞬间手型会变、射线可能瞬间打空，靠它兜住。 */
    private var aimAt = 0L

    private var idleFrames = 100
    private var phaseSince = 0L

    fun begin() {
        active = true
        p0 = null
        dragging = false
        plane = null
        // 进切割模式这一下是"点按钮"的捏合，手还捏着，必须先松开再蓄力
        lastPressed = true
        pinchLatched = false
        armed = true
        aimHit = null
        idleFrames = 0
        phaseSince = System.currentTimeMillis()
        setPhase(CutPhase.IDLE)
        host.onCutMark(null)
        host.onCutMark2(null)
        host.onCutPlane(null)
        host.onCutStatus("按住模型上一点，拖到另一点后松手")
    }

    fun end() {
        active = false
        reset()
    }

    fun cancel() {
        reset()
        host.onCutStatus("已取消，重新按住捏合")
    }

    /**
     * 清空本次取点与预览，回到 IDLE。
     *
     * 只复位切割状态，不动 [active]（由 begin/end 管理）。
     * 取消、结束、以及下一次 begin 前都走这里，避免 phase/P0/P1/光球残留。
     */
    fun reset() {
        p0 = null
        dragging = false
        plane = null
        aimHit = null
        aimAt = 0L
        // 取消后再捏就应该立刻能看到候选点；误触由 lastPressed + aimHit=null 兜住
        // （点按钮那一下松手时没有候选点，不会落点）。
        armed = true
        pinchLatched = false
        lastPressed = true
        idleFrames = 0
        phaseSince = System.currentTimeMillis()
        setPhase(CutPhase.IDLE)
        host.onCutMark(null)
        host.onCutMark2(null)
        host.onCutPlane(null)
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

        val sample = sampleHand(data, root, if (pinchLatched) PINCH_OFF_METERS else PINCH_ON_METERS)
        pinchLatched = sample != null

        val pressed = sample != null
        if (pressed) {
            idleFrames = 0
        } else {
            idleFrames++
            if (idleFrames >= ARM_FRAMES) armed = true
        }
        val falling = !pressed && lastPressed
        lastPressed = pressed
        if (falling) Log.i(TAG, "cut release armed=$armed dragging=$dragging hit=$aimHit phase=$phase")

        val now = System.currentTimeMillis()
        if (phase == CutPhase.IDLE && !dragging && now - phaseSince > TIMEOUT_MS) {
            phaseSince = now
            host.onCutStatus("按住模型上一点，拖到另一点后松手")
        }

        // ---- 按住期间：落起点并随拖动实时更新终点/切割线 ----
        if (pressed && armed) {
            val s = sample
            if (s != null) {
                val reject = gate(s)
                if (reject != null) {
                    host.onCutStatus(reject)
                    if (!dragging) {
                        aimHit = null
                        host.onCutMark(null)
                    }
                } else {
                    val hit = intersect(s.origin, s.dir)
                    if (hit != null) {
                        aimHit = hit
                        aimAt = now
                        if (!dragging) {
                            // 按下即落起点 P0，之后按住不放继续拖
                            p0 = hit
                            dragging = true
                            phaseSince = now
                            setPhase(CutPhase.WAITING_P1)
                            host.onCutMark(hit)
                            host.onCutMark2(null)
                            host.onCutPlane(null)
                            host.onCutStatus("按住拖动到终点，松手生成切割线")
                            Log.i(TAG, "cut drag start P0=$hit")
                        } else {
                            val a = p0
                            if (a != null) {
                                host.onCutMark2(hit)
                                if (distance(a, hit) >= MIN_SPAN_METERS) {
                                    makePlane(a, hit)?.let { host.onCutPlane(it) }
                                }
                            }
                        }
                    }
                    // 打空时不清 aimHit/起点：松手瞬间手型变化可能让射线抖空，保留最后有效点
                }
            }
        }

        // ---- 松手：完成拖动，生成切割线 ----
        if (falling) {
            val hit = if (now - aimAt <= RELEASE_GRACE_MS) aimHit else null
            aimHit = null
            if (dragging) {
                dragging = false
                val a = p0
                if (a != null && hit != null && distance(a, hit) >= MIN_SPAN_METERS) {
                    buildPlane(a, hit)
                } else {
                    p0 = null
                    phaseSince = now
                    setPhase(CutPhase.IDLE)
                    host.onCutMark(null)
                    host.onCutMark2(null)
                    host.onCutPlane(null)
                    host.onCutStatus("拖动距离太短，重新按住拖动")
                }
            }
        }
    }

    // ------------------------------------------------------------------ 内部

    private fun makePlane(a: Vector3, b: Vector3): CutPlane? {
        val dir = (b - a).normalize()
        val gaze = host.gazeStage
        val raw = Vector3.cross(dir, gaze)
        var n = raw
        if (dir.length() < 0.2f || n.length() < DEGENERATE) {
            n = gaze
        }
        if (n.length() < 1e-5f) return null
        return CutPlane(point = a, normal = n.normalize(), dir = dir, start = a, end = b)
    }

    private fun buildPlane(a: Vector3, b: Vector3) {
        val p = makePlane(a, b)
        if (p == null) {
            p0 = null
            phaseSince = System.currentTimeMillis()
            setPhase(CutPhase.IDLE)
            host.onCutMark(null)
            host.onCutMark2(null)
            host.onCutPlane(null)
            host.onCutStatus("这一刀方向不确定，换个位置再拖一次")
            return
        }
        plane = p
        phaseSince = System.currentTimeMillis()
        setPhase(CutPhase.PREVIEW)
        host.onCutPlane(p)
        host.onCutStatus("直线已生成 · 选择保留哪一侧")
        Log.i(
            TAG,
            "cut plane P0=$a P1=$b dir=${p.dir} normal=${p.normal}",
        )
    }

    /**
     * 手部射线与模型 AABB 求交（slab 法），返回射线进入盒子的那个点。
     * 这是最初验证过落点正确的那版实现，不要再加近面选择/投影/夹紧。
     */
    private fun intersect(origin: Vector3, dir: Vector3): Vector3? {
        val c = host.modelBoundsCenter
        val h = host.modelBoundsHalfExtent
        if (h.x <= 1e-4f || h.y <= 1e-4f || h.z <= 1e-4f) return null

        // 手已经伸进盒子里了（用户伸手去够模型）：把手的位置夹到盒子表面，
        // 不要直接判失败——否则"对着盒子捏"会一直提示没打到。
        if (abs(origin.x - c.x) <= h.x &&
            abs(origin.y - c.y) <= h.y &&
            abs(origin.z - c.z) <= h.z
        ) {
            return Vector3(
                (origin.x - c.x).coerceIn(-h.x, h.x) + c.x,
                (origin.y - c.y).coerceIn(-h.y, h.y) + c.y,
                (origin.z - c.z).coerceIn(-h.z, h.z) + c.z,
            )
        }

        var tMin = 0.02f
        // 射线不设短上限：模型摆得再远，只要手的方向对着包围盒就能打到进入点
        var tMax = Float.MAX_VALUE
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
    private fun sampleHand(data: HandTrackingData, root: Entity, threshold: Float): Sample? {
        var found: Sample? = null
        listOf(data.right to data.rightAim, data.left to data.leftAim).forEach { (hand, aim) ->
            if (found != null || hand == null || !hand.isTracked()) return@forEach
            val thumb = hand.get(HandJoint.Index.THUMB_TIP).position
            val index = hand.get(HandJoint.Index.INDEX_TIP).position
            if (distance(thumb, index) >= threshold) return@forEach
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
        /** 捏合按下：拇指食指必须真的碰到（1.2cm）。 */
        const val PINCH_ON_METERS = 0.012f

        /** 捏合松开：拉开到 2.4cm 才算松（回差，避免在阈值上抖）。 */
        const val PINCH_OFF_METERS = 0.018f

        /** 蓄力：连续松开这么多帧（60fps ≈ 100ms）才允许落点。 */
        const val ARM_FRAMES = 3

        /** 两点最小间距，低于它不生成切面。 */
        const val MIN_SPAN_METERS = 0.10f

        /** cross 长度小于这个值说明两点连线和视线几乎平行，切面方向不可信。 */
        const val DEGENERATE = 0.15f

        /** 面板附近的排除半径（米）。 */
        const val PANEL_EXCLUDE_METERS = 0.45f

        /** 射线短暂打空时，候选点保留多久（毫秒）。 */
        const val MISS_GRACE_MS = 300L

        /** 松手后多久内仍认可最后一个有效候选点（毫秒）。 */
        const val RELEASE_GRACE_MS = 1500L

        const val TIMEOUT_MS = 30_000L
    }
}
