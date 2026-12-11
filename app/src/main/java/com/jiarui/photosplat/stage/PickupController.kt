package com.jiarui.photosplat.stage

import android.util.Log
import com.jiarui.photosplat.data.DebugFlags
import com.jiarui.photosplat.data.SfxPlayer
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.MeshInstancesResource
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Transform
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.tracking.hand.HandJoint
import com.pico.spatial.tracking.hand.HandTrackingProvider
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import kotlin.math.abs
import kotlin.math.sqrt

private const val TAG = "PhotoSplat"

/** 拾取提示的默认文案（初始状态与取消拾取时复位用）。 */
internal const val PICKUP_HINT_DEFAULT = "捏住照片，拖出来，张开手把模型放到房间里"

/** 照片 → 粒子 → 张开手展开模型的阶段（仿 PinchDrop）。 */
internal enum class PickupPhase { CARD, TRANSFER, GATHER, REVEAL, DONE }

/** 拾取状态机的全部可变状态。 */
internal class PickupState {
    var phase = PickupPhase.CARD
    var card: Entity? = null
    var cardBack: Entity? = null
    var cardCenter = Vector3.ZERO
    var cardHalfW = 0.15f
    var cardHalfH = 0.10f
    var cardRight = Vector3(1f, 0f, 0f)
    var cardUp = Vector3(0f, 1f, 0f)
    var cardNormal = Vector3(0f, 0f, 1f)
    var root: Entity? = null
    var particleEntities: List<Entity> = emptyList()
    var resources: List<MeshInstancesResource> = emptyList()
    var dots: List<PhotoDot> = emptyList()
    var tick = 0
    var pinchStart = 0L
    var lastHand = 0L
    var revealStart = 0L
    var revealFrom = Vector3.ZERO
    var revealPos = Vector3.ZERO
    var revealQuat: Quat = Quat.identity()
    var revealScale = Vector3(1f, 1f, 1f)
    var revealPivot = Vector3.ZERO
    var revealCenter = Vector3.ZERO
    var lastDiag = 0L
}

/**
 * 页面提供给拾取状态机的宿主接口。
 *
 * 控制器不直接持有 Compose state，所有跨边界读写都经过这里，
 * 页面保持自己原有的 state 声明写法不变。
 */
internal interface PickupHost {
    /** 当前视角锚点位置（自动拾取时合成掌心用）。 */
    val anchorEye: Vector3

    /** 当前模型摆放策略（场景判定、枢轴计算用）。 */
    val modelPlacement: Placement

    /** 当前高斯模型实体，未加载完成时为 null。 */
    val modelEntity: Entity?

    /** 用最新头位重新锚定视角。 */
    fun reanchor(eye: Vector3, yaw: Float)

    /** 清掉用户手势叠加（缩放/位移/旋转）。 */
    fun resetUserTransform()

    /** 把当前摆放应用到模型实体上。 */
    fun applyModelTransform()

    /** 更新面板提示文案。 */
    fun setHint(text: String)

    /** 模型已展开。 */
    fun onRevealed()
}

/**
 * 拾取状态机：卡片 → 粒子飞向手心 → 张开手展开模型。
 *
 * 状态流转、startReveal、cancelPickup 都在这里，
 * 页面只负责提供状态读写与 ECS 装配。
 */
internal class PickupController(
    private val hands: HandTrackingProvider,
    private val hmd: HMDTrackingProvider,
    private val host: PickupHost,
) {
    val state = PickupState()

    /** Stage 根实体：页面创建后写进来，控制器用它换算手部关节坐标。 */
    var root: Entity?
        get() = state.root
        set(value) {
            state.root = value
        }

    /** 照片卡片是否已经装配好。 */
    val hasCard: Boolean
        get() = state.card != null

    /** 装配照片卡片与粒子资源。 */
    fun attachCard(assets: PickupAssets) {
        state.card = assets.card
        state.cardBack = assets.cardBack
        state.particleEntities = assets.particles
        state.resources = assets.resources
        state.dots = assets.dots
        state.cardCenter = assets.cardCenter
        state.cardHalfW = assets.cardHalfW
        state.cardHalfH = assets.cardHalfH
        state.cardRight = assets.cardRight
        state.cardUp = assets.cardUp
        state.cardNormal = assets.cardNormal
    }

    /** 跳过手势，直接显示模型（手部追踪不可用或赶时间时用）。 */
    fun showDirectly() {
        state.phase = PickupPhase.DONE
        state.card?.enabled = false
        state.cardBack?.enabled = false
        state.particleEntities.forEach { it.enabled = false }
        host.modelEntity?.enabled = true
        host.onRevealed()
        host.applyModelTransform()
    }

    /** 没有缩略图时直接显示模型。 */
    fun revealWithoutAssets() {
        state.phase = PickupPhase.DONE
        host.modelEntity?.enabled = true
        host.onRevealed()
        host.applyModelTransform()
    }

    /** 取消拾取，回到卡片状态。 */
    fun cancelPickup() {
        state.phase = PickupPhase.CARD
        state.card?.enabled = true
        state.cardBack?.enabled = true
        state.particleEntities.forEach { it.enabled = false }
        host.setHint(PICKUP_HINT_DEFAULT)
    }

    /** 张开手：以当前头位重新锚定，模型从掌心长到视线前方。 */
    fun startReveal(palm: Vector3, now: Long) {
        val node = host.modelEntity ?: return
        state.phase = PickupPhase.REVEAL
        state.revealStart = now
        state.revealFrom = palm
        // 松手放大出现：进入 REVEAL 的那一帧播一次；REVEAL 分支运行后不会再调用 startReveal
        SfxPlayer.play("model_reveal")
        val pose = hmd.latestData.hmdPose
        if (pose.position != Vector3.ZERO) {
            host.reanchor(
                Vector3(pose.position.x, pose.position.y - 0.3f, pose.position.z),
                pose.rotation.toEulerAngles().yaw,
            )
        }
        host.resetUserTransform()
        host.applyModelTransform()
        node.components[TransformComponent::class.java]?.let {
            state.revealPos = it.position
            state.revealQuat = it.quaternion
            state.revealScale = it.scaleVector
        }
        state.particleEntities.forEach { it.enabled = false }
        val placement = host.modelPlacement
        // 场景的拍摄原点在用户身后，若从原点缩放会扫过相机；
        // 改成以"可视中心"为枢轴原地放大，点云不会穿过相机。
        if (placement.isScene) {
            // 以"离用户最近的那个角"为枢轴：近面固定在 1.6m，
            // 模型向远处长大，既是从小变大又不会扫过相机
            val forward = state.revealQuat.rotateVector(Vector3(0f, 0f, -1f))
            val fLocal = state.revealQuat.conjugate().rotateVector(forward)
            // 缩放带 y/z 翻转，判断近面时要把翻转算进去
            val ex = fLocal.x * state.revealScale.x
            val ey = fLocal.y * state.revealScale.y
            val ez = fLocal.z * state.revealScale.z
            val half = Vector3(
                placement.size.x * 0.5f,
                placement.size.y * 0.5f,
                placement.size.z * 0.5f,
            )
            val pivot = Vector3(
                (placement.center.x - if (ex >= 0f) half.x else -half.x) *
                    state.revealScale.x,
                (placement.center.y - if (ey >= 0f) half.y else -half.y) *
                    state.revealScale.y,
                (placement.center.z - if (ez >= 0f) half.z else -half.z) *
                    state.revealScale.z,
            )
            val rotated = state.revealQuat.rotateVector(pivot)
            state.revealPivot = pivot
            state.revealCenter = Vector3(
                state.revealPos.x + rotated.x,
                state.revealPos.y + rotated.y,
                state.revealPos.z + rotated.z,
            )
            val s0 = 0.08f
            // 第一帧把近面放在掌心，之后一边长大一边推到 1.6m 的最终位置
            val p0 = Vector3(
                palm.x - rotated.x * s0,
                palm.y - rotated.y * s0,
                palm.z - rotated.z * s0,
            )
            node.components[TransformComponent::class.java]?.apply {
                setQuaternion(state.revealQuat)
                setScaleVector(
                    Vector3(
                        state.revealScale.x * s0,
                        state.revealScale.y * s0,
                        state.revealScale.z * s0,
                    )
                )
                setPosition(p0)
            }
            node.enabled = true
            Log.i(TAG, "scene reveal center=${state.revealCenter}")
            return
        }
        // 先缩到掌心大小再启用，避免第一帧以最终尺寸闪一下
        node.components[TransformComponent::class.java]?.apply {
            setQuaternion(state.revealQuat)
            setScaleVector(
                Vector3(
                    state.revealScale.x * 0.027f,
                    state.revealScale.y * 0.027f,
                    state.revealScale.z * 0.027f,
                )
            )
            setPosition(palm)
        }
        node.enabled = true
        Log.i(TAG, "reveal start palm=$palm target=${state.revealPos}")
    }

    /**
     * 推进一帧状态机。纯同步：没有挂起、没有延时。
     *
     * 页面每帧调用一次，节奏由页面的 delay(16) 控制。
     */
    fun tick() {
        val st = state
        if (st.phase == PickupPhase.DONE) return
        val now = System.currentTimeMillis()
        val data = runCatching { hands.latestData }.getOrNull()
        val hand = data?.right ?: data?.left
        val root = st.root
        fun local(v: Vector3?): Vector3? =
            if (v != null && root != null) root.convertPositionFrom(v, null) else v
        val palm = local(hand?.get(HandJoint.Index.PALM)?.position)
        val thumb = hand?.get(HandJoint.Index.THUMB_TIP)?.position
        val index = hand?.get(HandJoint.Index.INDEX_TIP)?.position
        val gap = if (thumb != null && index != null) distance(thumb, index) else -1f

        if (now - st.lastDiag > 700) {
            st.lastDiag = now
            val d = if (palm != null) distance(palm, st.cardCenter) else -1f
            Log.i(
                TAG,
                "pickup phase=${st.phase} hand=${hand != null} gap=$gap " +
                    "palm=$palm raw=${hand?.get(HandJoint.Index.PALM)?.position} " +
                    "card=${st.cardCenter} dist=$d",
            )
        }

        when (st.phase) {
            PickupPhase.CARD -> {
                // 调试模式：自动走一遍"捏合 → 粒子 → 展开"，方便测帧率
                if (DebugFlags.autoPickup && st.particleEntities.isNotEmpty()) {
                    st.phase = PickupPhase.TRANSFER
                    st.pinchStart = now
                    st.card?.enabled = false
                    st.cardBack?.enabled = false
                    st.particleEntities.forEach { it.enabled = true }
                    host.setHint("粒子飞向手心…")
                    // 只在进入 TRANSFER 的这一帧播一次（CARD 分支不会再执行）
                    SfxPlayer.play("particle_scatter")
                    Log.i(TAG, "auto pickup start dots=${st.dots.size}")
                } else if (palm != null && gap >= 0f) {
                    st.lastHand = now
                    // 必须伸手碰到照片再捏合：把手掌位置换到卡片坐标系，
                    // 落在卡片外扩 12cm 的范围内、离卡片平面 22cm 以内才算
                    val dx = palm.x - st.cardCenter.x
                    val dy = palm.y - st.cardCenter.y
                    val dz = palm.z - st.cardCenter.z
                    val lx = dx * st.cardRight.x + dy * st.cardRight.y + dz * st.cardRight.z
                    val ly = dx * st.cardUp.x + dy * st.cardUp.y + dz * st.cardUp.z
                    val lz = dx * st.cardNormal.x + dy * st.cardNormal.y +
                        dz * st.cardNormal.z
                    val onCard = abs(lx) < st.cardHalfW + 0.05f &&
                        abs(ly) < st.cardHalfH + 0.05f &&
                        lz > -0.08f && lz < 0.15f
                    // 手碰到照片再捏合就触发
                    if (gap < 0.035f && onCard) {
                        st.phase = PickupPhase.TRANSFER
                        st.pinchStart = now
                        st.card?.enabled = false
                        st.cardBack?.enabled = false
                        st.particleEntities.forEach { it.enabled = true }
                        host.setHint("粒子飞向手心…")
                        // 捏合粒子化：状态切换的那一帧播一次，tick 每帧不会再进来
                        SfxPlayer.play("particle_scatter")
                        Log.i(
                            TAG,
                            "pickup pinch gap=$gap palm=$palm dots=${st.dots.size}",
                        )
                    }
                }
            }

            PickupPhase.TRANSFER, PickupPhase.GATHER -> {
                // 调试模式没有真手，用眼前一个合成点当掌心
                val autoPalm = if (DebugFlags.autoPickup) {
                    val eye = host.anchorEye
                    Vector3(eye.x, eye.y - 0.15f, eye.z - 0.45f)
                } else {
                    null
                }
                val usePalm = palm ?: autoPalm
                if (usePalm == null) {
                    if (now - st.lastHand > 250) cancelPickup()
                } else {
                    st.lastHand = now
                    val elapsed = (now - st.pinchStart) / 1000f
                    // 实例化粒子：隔几帧更新一次，避免每帧 200+ 次 JNI 调用掉帧
                    st.tick++
                    val stride = if (st.phase == PickupPhase.GATHER) 6 else 4
                    if (st.tick % stride == 0) {
                        // 朝头方向偏移，粒子停在手掌朝向用户的一侧，不会钻到手后面
                        val head = hmd.latestData.hmdPose.position
                        val hx = head.x - usePalm.x
                        val hy = head.y - usePalm.y
                        val hz = head.z - usePalm.z
                        val hl = sqrt(hx * hx + hy * hy + hz * hz).coerceAtLeast(1e-3f)
                        val nx = hx / hl * 0.045f
                        val ny = hy / hl * 0.045f
                        val nz = hz / hl * 0.045f
                        st.dots.forEach { d ->
                            val res = st.resources.getOrNull(d.resIndex)
                                ?: return@forEach
                            val local = ((elapsed - d.delay) / 0.95f).coerceIn(0f, 1f)
                            val e = 1f - (1f - local) * (1f - local)
                            val target = Vector3(
                                usePalm.x + nx + d.scatter.x * 0.6f,
                                usePalm.y + ny + d.scatter.y * 0.6f,
                                usePalm.z + nz + d.scatter.z * 0.6f,
                            )
                            res.update(
                                d.id,
                                Transform(
                                    lerp(d.start, target, e),
                                    EulerAngles(0f, 0f, 0f),
                                    Vector3(1f, 1f, 1f),
                                ),
                            )
                        }
                    }
                    if (st.phase == PickupPhase.TRANSFER && elapsed > 1.35f) {
                        st.phase = PickupPhase.GATHER
                        st.card?.enabled = false
                        st.cardBack?.enabled = false
                        host.setHint("张开手，模型会出现在你面前")
                        Log.i(TAG, "pickup gathered")
                    }
                    if (DebugFlags.autoPickup && st.phase == PickupPhase.GATHER) {
                        startReveal(usePalm, now)
                    } else if (gap > 0.05f && elapsed > 0.45f) {
                        startReveal(usePalm, now)
                    }
                }
            }

            PickupPhase.REVEAL -> {
                val t = ((now - st.revealStart) / 1000f / 1.7f).coerceIn(0f, 1f)
                val grown = revealProgress(t)
                val isScene = host.modelPlacement.isScene
                val s0 = if (isScene) 0.08f else 0.027f
                val s = s0 + (1f - s0) * grown
                host.modelEntity?.components[TransformComponent::class.java]?.apply {
                    setQuaternion(st.revealQuat)
                    setScaleVector(
                        Vector3(
                            st.revealScale.x * s,
                            st.revealScale.y * s,
                            st.revealScale.z * s,
                        )
                    )
                    if (isScene) {
                        // 近面从掌心移动到最终位置，模型向远处长大，
                        // 全程不会扫过相机
                        val anchor = lerp(st.revealFrom, st.revealCenter, grown)
                        val p = Vector3(
                            st.revealPivot.x * s,
                            st.revealPivot.y * s,
                            st.revealPivot.z * s,
                        )
                        val r = st.revealQuat.rotateVector(p)
                        setPosition(
                            Vector3(
                                anchor.x - r.x,
                                anchor.y - r.y,
                                anchor.z - r.z,
                            )
                        )
                    } else {
                        setPosition(lerp(st.revealFrom, st.revealPos, grown))
                    }
                }
                if (t >= 1f) {
                    st.phase = PickupPhase.DONE
                    host.onRevealed()
                    host.setHint("")
                    host.applyModelTransform()
                    Log.i(TAG, "reveal done")
                }
            }

            else -> {}
        }
    }

    /** 释放卡片、背板与粒子实体。 */
    fun dispose() {
        state.card?.destroy()
        state.card = null
        state.cardBack?.destroy()
        state.cardBack = null
        state.particleEntities.forEach { it.destroy() }
        state.particleEntities = emptyList()
    }
}
