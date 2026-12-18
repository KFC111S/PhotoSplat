package com.jiarui.photosplat.content

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import com.pico.spatial.ui.platform.LocalPhysicalLengthConverter
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.Text
import com.jiarui.photosplat.stage.pxToMeters

/** 模型 Stage 的控制面板（只负责 UI，动作通过回调交给 ModelStagePage）。 */
@Composable
internal fun StagePanel(
    title: String,
    subtitle: String,
    gaussianCount: String,
    revealed: Boolean,
    handHint: String,
    status: String,
    canCut: Boolean,
    canAiEdit: Boolean = false,
    onAiEdit: () -> Unit = {},
    canSave: Boolean = false,
    onSave: () -> Unit = {},
    onZoomIn: () -> Unit,
    onZoomOut: () -> Unit,
    onCut: () -> Unit,
    onExit: () -> Unit,
    onShowDirectly: () -> Unit,
    onPanelDrag: (dxMeters: Float, dyMeters: Float) -> Unit,
    hidden: Boolean = false,
) {
    // 切割模式下不渲染内容：主面板和切割面板叠在同一位置，
    // 否则点「退出切割」会打到下面这个面板的「退出」，把浏览器窗口一起恢复出来。
    if (hidden) return
    val density = LocalDensity.current
    val converter = LocalPhysicalLengthConverter.current

    Column(
        modifier = Modifier
            .background(Color(0xCC17171B), RoundedCornerShape(24.dp))
            .padding(horizontal = 28.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0x22FFFFFF))
                .pointerInput(revealed) {
                    if (!revealed) return@pointerInput
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        // 单帧位移限幅，手部追踪跳点时面板不会乱飞
                        val dx = dragAmount.x.pxToMeters(density, converter)
                            .coerceIn(-0.03f, 0.03f)
                        val dy = dragAmount.y.pxToMeters(density, converter)
                            .coerceIn(-0.03f, 0.03f)
                        onPanelDrag(dx, -dy)
                    }
                }
                .padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.Center,
        ) {
            Text("≡ 拖动面板", fontSize = 16.sp, color = Color(0x99FFFFFF))
        }

        Text(title, fontSize = 40.sp, color = Color.White)
        Text(
            "$subtitle · $gaussianCount 高斯点",
            fontSize = 22.sp,
            color = Color(0xB3FFFFFF),
        )
        Text(status, fontSize = 20.sp, color = Color(0xCCFFFFFF))

        if (revealed) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = onZoomOut) { Text("缩小", fontSize = 20.sp) }
                    Button(onClick = onZoomIn) { Text("放大", fontSize = 20.sp) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (canCut) {
                        Button(onClick = onCut) { Text("切割", fontSize = 20.sp) }
                    }
                    Button(onClick = onExit) { Text("退出", fontSize = 20.sp) }
                }
                if (canAiEdit || canSave) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (canAiEdit) {
                            Button(onClick = onAiEdit) { Text("AI 改图", fontSize = 20.sp) }
                        }
                        if (canSave) {
                            Button(onClick = onSave) { Text("保存", fontSize = 20.sp) }
                        }
                    }
                }
            }
            Text(
                "模型自动面向你 · 可拖动/双手缩放 · 拖动手柄移动面板",
                fontSize = 18.sp,
                color = Color(0x99FFFFFF),
            )
        } else {
            Text(handHint, fontSize = 22.sp, color = Color(0xFFFFE0A3))
            Text(
                "捏住照片后手不要松开；粒子到手心后张开手",
                fontSize = 18.sp,
                color = Color(0x99FFFFFF),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = onShowDirectly) { Text("直接显示", fontSize = 20.sp) }
                Button(onClick = onExit) { Text("退出", fontSize = 20.sp) }
            }
        }
    }
}
