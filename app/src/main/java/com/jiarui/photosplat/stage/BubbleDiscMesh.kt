package com.jiarui.photosplat.stage

import com.pico.spatial.core.ecs.resource.MeshModel
import com.pico.spatial.core.math.Vector2
import com.pico.spatial.core.math.Vector3
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

// 复用球壳的蠕动波形，保证图片和外壳同步变形

/**
 * 纯平圆盘网格（z 恒为 0），用来承载内芯图片。
 *
 * 为什么不用 createPlane + 圆形 alpha 遮罩：
 * 带 alpha 就需要透明混合，圆外又是 (0,0,0,0) 的预乘黑，边缘必出黑圈。
 * 直接做成圆形几何 + 不透明材质，既没有黑边，也不需要任何像素处理。
 *
 * UV 按「包围正方形」映射：u = 0.5 + x/(2r)，v = 0.5 + y/(2r)，
 * 所以方形截图裁成圆形，画面不拉伸、不扭曲。
 */
fun buildFlatDisc(
    radius: Float,
    segments: Int = 48,
    rings: Int = 8,
    time: Float = 0f,
    wobbleScale: Float = 0.9f,
    /**
     * 球面放大（水中折射感）：UV 半径 = 0.5 * s^edgeStretch。
     * 指数 > 1 时，靠近中心的一段几何只采样很小的贴图范围 → 中心被放大；
     * 到边缘采样半径迅速逼近 0.5 → 边缘内容被压缩变小（像透过玻璃球看）。
     * 1.0 = 不变形，1.3~1.5 比较自然。实测 0.7 会变成"凹透镜"，画面朝中心收缩成漏斗。
     */
    edgeStretch: Float = 1.35f,
    /**
     * 外凸量（米）：z = bulge * (1 - s²)，中心最靠前、边缘退回 0。
     * 平盘贴在球心看起来是"陷进去的圆窗"，加一点外凸才像玻璃球里的透镜。
     */
    bulge: Float = 0f,
    /**
     * 非 0 时改为球面帽：顶点落在以球心为圆心、半径 capRadius 的球面上。
     * 图片就直接贴着球内壁弯曲，边缘明显向后退，不再是"平面相框"。
     */
    capRadius: Float = 0f,
): MeshModel {
    val positions = ArrayList<Vector3>()
    val normals = ArrayList<Vector3>()
    val uvs = ArrayList<Vector2>()

    positions.add(Vector3(0f, 0f, 0f))
    normals.add(Vector3(0f, 0f, 1f))
    uvs.add(Vector2(0.5f, 0.5f))

    for (i in 1..rings) {
        val rr = radius * i / rings
        for (j in 0 until segments) {
            val a = 2f * PI.toFloat() * j / segments
            val ca = cos(a)
            val sa = sin(a)
            // 让圆盘边缘跟着球壳一起蠕动：半径按方向做同样的波形扰动，
            // 视觉上就是图片被玻璃「拉着」变形，而不是一张硬圆片
            val factor = 1f + (wobble(Vector3(ca, sa, 0f), time) - 1f) * wobbleScale
            val x = rr * ca * factor
            val y = rr * sa * factor
            val s = i.toFloat() / rings
            val z = if (capRadius > 0f) {
                // 球面帽：z = sqrt(R² - ρ²)，ρ 是顶点到轴的半径
                val rho2 = (x * x + y * y).coerceAtMost(capRadius * capRadius * 0.999f)
                sqrt(capRadius * capRadius - rho2)
            } else {
                // 平盘的外凸模式：中心(z=bulge) 最靠前，边缘(z=0)
                bulge * (1f - s * s)
            }
            positions.add(Vector3(x, y, z))
            normals.add(Vector3(0f, 0f, 1f))
            // 放大映射：几何半径 s∈[0,1] → 贴图半径 s^edgeStretch * 0.5
            val uvR = 0.5f * Math.pow(s.toDouble(), edgeStretch.toDouble()).toFloat()
            uvs.add(Vector2(0.5f + ca * uvR, 0.5f + sa * uvR))
        }
    }

    val indices = ArrayList<Int>(segments * rings * 6)
    for (j in 0 until segments) {
        val a = 1 + j
        val b = 1 + (j + 1) % segments
        indices.add(0); indices.add(a); indices.add(b)
    }
    for (i in 0 until rings - 1) {
        val ra = 1 + i * segments
        val rb = 1 + (i + 1) * segments
        for (j in 0 until segments) {
            val jn = (j + 1) % segments
            val a = ra + j
            val b = ra + jn
            val c = rb + j
            val d = rb + jn
            indices.add(a); indices.add(c); indices.add(b)
            indices.add(b); indices.add(c); indices.add(d)
        }
    }

    return MeshModel(
        positions = positions,
        triangleIndices = indices,
        normals = normals,
        uv0 = uvs,
    )
}
