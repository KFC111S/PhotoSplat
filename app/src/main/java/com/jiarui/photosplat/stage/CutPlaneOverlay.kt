package com.jiarui.photosplat.stage

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.core.container.SpatialViewContent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelEntity
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.Text
import kotlin.math.abs
import kotlin.math.acos

/**
 * 两点定线切割的空间可视化。
 *
 * - 第一次捏合：在 P0 放一个发光球；
 * - 第二次捏合：再放一个球，并在 P0–P1 之间连一条笔直的发光直线；
 * - 同时补一张极淡的薄片（透明度 0.05）暗示刀口朝向，侧看几乎不可见。
 *
 * 不画连续轨迹，也不做任何斜着的绿色大平面。
 * 实体只创建一次，之后只改变换，避免每次切割都泄漏实体。
 */
internal class CutPlaneOverlay {
    private var content: SpatialViewContent? = null
    private var markA: Entity? = null
    private var markB: Entity? = null
    private var edge: Entity? = null
    private var sheet: Entity? = null

    private val boxMesh by lazy { MeshResource.createBox(Vector3(1f, 1f, 1f)) }
    private val planeMesh by lazy { MeshResource.createPlane(1f, 1f) }

    private val markMaterial by lazy {
        UnlitMaterial.create().apply {
            setBaseColor(Color4(0.3f, 0.95f, 1f, 1f))
            setCullingMode(MaterialCullingMode.NONE)
            setBlendingMode(BlendingMode.ADD)
            setDepthWrite(false)
        }
    }

    private val edgeMaterial by lazy {
        UnlitMaterial.create().apply {
            setBaseColor(Color4(0.6f, 1f, 1f, 1f))
            setCullingMode(MaterialCullingMode.NONE)
            setBlendingMode(BlendingMode.ADD)
            setDepthWrite(false)
        }
    }

    private val sheetMaterial by lazy {
        UnlitMaterial.create().apply {
            // 极淡：只提示刀口位置，不遮挡模型
            setBaseColor(Color4(0.3f, 0.9f, 1f, 0.05f))
            setCullingMode(MaterialCullingMode.NONE)
            setBlendingMode(BlendingMode.TRANSPARENT)
            setDepthWrite(false)
        }
    }

    /** 第一次捏合后只放一个球；传 null 清掉。 */
    fun markPoint(host: SpatialViewContent, point: Vector3?) {
        ensure(host)
        markA?.let { e ->
            e.enabled = point != null
            if (point != null) e.transform().apply {
                setPosition(point)
                setScaleVector(Vector3(MARK_SIZE, MARK_SIZE, MARK_SIZE))
            }
        }
        markB?.enabled = false
        edge?.enabled = false
        sheet?.enabled = false
    }

    /** 第二次捏合后：两个球 + 一条笔直发光线 + 极淡薄片。 */
    fun showPlane(host: SpatialViewContent, plane: CutPlane, radius: Float) {
        ensure(host)

        markA?.let { e ->
            e.enabled = true
            e.transform().apply {
                setPosition(plane.start)
                setScaleVector(Vector3(MARK_SIZE, MARK_SIZE, MARK_SIZE))
            }
        }
        markB?.let { e ->
            e.enabled = true
            e.transform().apply {
                setPosition(plane.end)
                setScaleVector(Vector3(MARK_SIZE, MARK_SIZE, MARK_SIZE))
            }
        }

        val len = distance(plane.start, plane.end).coerceAtLeast(0.05f)
        edge?.let { e ->
            e.enabled = true
            e.transform().apply {
                setPosition((plane.start + plane.end) * 0.5f)
                setQuaternion(quatFromTo(RIGHT, plane.dir))
                setScaleVector(Vector3(len, LINE_THICKNESS, LINE_THICKNESS))
            }
        }

        val r = maxOf(radius * 1.1f, 0.30f)
        sheet?.let { e ->
            e.enabled = true
            e.transform().apply {
                setPosition(plane.point)
                setQuaternion(quatFromTo(FORWARD, plane.normal))
                setScaleVector(Vector3(r * 2f, r * 2f, 1f))
            }
        }
    }

    fun hide() {
        markA?.enabled = false
        markB?.enabled = false
        edge?.enabled = false
        sheet?.enabled = false
    }

    fun destroy() {
        runCatching { markA?.destroy() }
        runCatching { markB?.destroy() }
        runCatching { edge?.destroy() }
        runCatching { sheet?.destroy() }
        markA = null
        markB = null
        edge = null
        sheet = null
        content = null
    }

    private fun ensure(host: SpatialViewContent) {
        if (content === host && markA != null) return
        content = host
        if (markA == null) {
            markA = ModelEntity(boxMesh, markMaterial).also {
                host.addEntity(it)
                it.enabled = false
            }
        }
        if (markB == null) {
            markB = ModelEntity(boxMesh, markMaterial).also {
                host.addEntity(it)
                it.enabled = false
            }
        }
        if (edge == null) {
            edge = ModelEntity(boxMesh, edgeMaterial).also {
                host.addEntity(it)
                it.enabled = false
            }
        }
        if (sheet == null) {
            sheet = ModelEntity(planeMesh, sheetMaterial).also {
                host.addEntity(it)
                it.enabled = false
            }
        }
    }

    private fun Entity.transform(): TransformComponent =
        components[TransformComponent::class.java] ?: TransformComponent().also {
            components[TransformComponent::class.java] = it
        }

    private companion object {
        const val LINE_THICKNESS = 0.009f
        const val MARK_SIZE = 0.032f
        val FORWARD = Vector3(0f, 0f, 1f)
        val RIGHT = Vector3(1f, 0f, 0f)
    }
}

/**
 * 从 [from] 转到 [to] 的最短旋转。
 *
 * SDK 没有提供 fromToRotation，这里用轴角构造：
 * 轴 = cross(from, to)，角 = acos(dot)。两个极端情况（同向/反向）单独处理。
 */
internal fun quatFromTo(from: Vector3, to: Vector3): Quat {
    val a = from.normalize()
    val b = to.normalize()
    val d = Vector3.dot(a, b).coerceIn(-1f, 1f)
    if (d > 0.9999f) return Quat.identity()
    if (d < -0.9999f) {
        val axis = if (abs(a.x) < 0.9f) Vector3.cross(a, Vector3(1f, 0f, 0f))
        else Vector3.cross(a, Vector3(0f, 1f, 0f))
        return Quat(axis.normalize(), (Math.PI).toFloat())
    }
    return Quat(Vector3.cross(a, b).normalize(), acos(d))
}

/**
 * 切面两侧在用户视角里的方位名。
 *
 * 因为切面包含视线方向，眼睛近似落在平面内，"靠近/远离我"退化了，
 * 能区分的是"线的上方/下方"或"左/右"。返回 (正方向一侧, 反方向一侧)。
 */
internal fun cutSideLabels(plane: CutPlane, gaze: Vector3): Pair<String, String> {
    val up = Vector3(0f, 1f, 0f)
    var right = Vector3.cross(gaze, up)
    if (right.length() < 0.2f) right = Vector3(1f, 0f, 0f)
    right = right.normalize()
    return if (abs(Vector3.dot(plane.normal, up)) >= abs(Vector3.dot(plane.normal, right))) {
        if (Vector3.dot(plane.normal, up) >= 0f) "保留上方" to "保留下方"
        else "保留下方" to "保留上方"
    } else {
        if (Vector3.dot(plane.normal, right) >= 0f) "保留右侧" to "保留左侧"
        else "保留左侧" to "保留右侧"
    }
}

/** 切割模式下的悬浮面板。IDLE/WAITING_P1 只显示提示，PREVIEW 才出三个按钮。 */
@androidx.compose.runtime.Composable
internal fun CutConfirmPanel(
    phase: CutPhase,
    status: String,
    busy: Boolean,
    keepLabel: String,
    otherLabel: String,
    sceneHint: Boolean,
    onKeep: () -> Unit,
    onOther: () -> Unit,
    onCancel: () -> Unit,
) {
    Column(
        modifier = Modifier
            .background(Color(0xE017171B), RoundedCornerShape(24.dp))
            .padding(horizontal = 26.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            if (phase == CutPhase.PREVIEW) "确认切割" else "两点切割",
            fontSize = 30.sp,
            color = Color(0xFF8CE0A0),
        )
        Text(status, fontSize = 20.sp, color = Color(0xCCFFFFFF))

        if (sceneHint) {
            Text(
                "提示：当前模型为场景模型，切割线基于空间包围盒绘制",
                fontSize = 16.sp,
                color = Color(0x99FFD27A),
            )
        }

        if (phase == CutPhase.PREVIEW) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = { if (!busy) onKeep() }) { Text(keepLabel, fontSize = 20.sp) }
                Button(onClick = { if (!busy) onOther() }) { Text(otherLabel, fontSize = 20.sp) }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = { if (!busy) onCancel() }) {
                Text(if (phase == CutPhase.PREVIEW) "取消" else "退出切割", fontSize = 20.sp)
            }
        }
    }
}
