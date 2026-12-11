package com.jiarui.photosplat.content

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Log
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import com.jiarui.photosplat.data.AppAnchor
import com.jiarui.photosplat.data.CutRequest
import com.jiarui.photosplat.data.ModelSelection
import com.jiarui.photosplat.data.SpaceMode
import com.jiarui.photosplat.data.SplatCatalog
import com.jiarui.photosplat.data.SplatFilter
import com.jiarui.photosplat.data.SplatModel
import com.jiarui.photosplat.platform.exitToSharedSpace
import com.jiarui.photosplat.stage.HeadPose
import com.jiarui.photosplat.stage.PICKUP_HINT_DEFAULT
import com.jiarui.photosplat.stage.PickupController
import com.jiarui.photosplat.stage.PickupHost
import com.jiarui.photosplat.stage.Placement
import com.jiarui.photosplat.stage.SCENE_MIN_DISTANCE
import com.jiarui.photosplat.stage.StageLayout
import com.jiarui.photosplat.stage.TARGET_DISTANCE
import com.jiarui.photosplat.stage.awaitHeadPose
import com.jiarui.photosplat.stage.createPickupAssets
import com.jiarui.photosplat.stage.isScene
import com.jiarui.photosplat.stage.offsetFor
import com.jiarui.photosplat.stage.pxToMeters
import com.jiarui.photosplat.stage.scaleFor
import com.pico.spatial.core.ecs.CollisionComponent
import com.pico.spatial.core.ecs.DrawOrderGroup
import com.pico.spatial.core.ecs.DrawOrderGroupComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.GaussianSplattingComponent
import com.pico.spatial.core.ecs.InteractableComponent
import com.pico.spatial.core.ecs.LoadType
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.GaussianSplattingResource
import com.pico.spatial.core.ecs.resource.PhysicsMaterialResource
import com.pico.spatial.core.ecs.resource.ShapeResource
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.tracking.hand.HandTrackingProvider
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.gesture.TargetEntity
import com.pico.spatial.ui.foundation.gesture.detectSpatialTransformGesture
import com.pico.spatial.ui.platform.LocalPhysicalLengthConverter
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "PhotoSplat"
private const val PANEL_ID = "model_panel"

/**
 * 默认窗口容器（拾境工作台画廊）的 id，
 * 与 AndroidManifest.xml 里 `pico.spatial.windowcontainer.id` 的值一致。
 *
 * 打开模型时画廊被最小化了，退出时要用它把工作台恢复出来。
 */
private const val GALLERY_CONTAINER_ID = "YourPlanarWindowContainer"

@Composable
fun ModelStagePage(bundle: Bundle?) {
    DisposableEffect(Unit) {
        ModelSelection.stageOpen = true
        onDispose { ModelSelection.stageOpen = false }
    }

    // 已打开 Stage 时，画廊/上传窗口只更新 ModelSelection.bundle；
    // 这里原地重建模型，Stage 的空间原点保持不变。
    val activeBundle = ModelSelection.bundle ?: bundle
    val generatedPath = activeBundle?.getString("modelPath")
    val generatedThumb = generatedPath?.let { path ->
        val file = File(path)
        File(
            file.parentFile,
            file.nameWithoutExtension.removeSuffix("_cut") + ".jpg",
        ).takeIf { it.isFile }?.absolutePath
    }
    val model = if (!generatedPath.isNullOrBlank()) {
        SplatModel(
            id = "generated",
            title = activeBundle?.getString("modelTitle") ?: "我的重建",
            subtitle = "刚生成的高斯模型",
            assetPath = generatedPath,
            thumbAsset = "",
            gaussianCount = "—",
            fromStorage = true,
            thumbFile = generatedThumb,
        )
    } else {
        SplatCatalog.byId(activeBundle?.getString(SplatCatalog.KEY_MODEL_ID))
            ?: SplatCatalog.models.first()
    }

    key(ModelSelection.sessionId) {
        ModelStage(model)
    }
}

@Composable
private fun ModelStage(model: SplatModel) {
    val navigator = LocalSpatialNavigator.current
    val scope = rememberCoroutineScope()
    val hmd = remember { HMDTrackingProvider() }
    val hands = remember { HandTrackingProvider() }
    val context = LocalContext.current
    val density = LocalDensity.current
    val converter = LocalPhysicalLengthConverter.current

    var status by remember(model.id) { mutableStateOf("正在加载 ${model.gaussianCount} 高斯点…") }
    var zoom by remember(model.id) { mutableFloatStateOf(1f) }
    var entity by remember(model.id) { mutableStateOf<Entity?>(null) }
    var panelEntity by remember(model.id) { mutableStateOf<Entity?>(null) }
    var eye by remember(model.id) { mutableStateOf(Vector3(0f, 1.4f, 0f)) }
    var yaw by remember(model.id) { mutableFloatStateOf(0f) }
    var placement by remember(model.id) { mutableStateOf(Placement(1f, Vector3.ZERO, Vector3.ZERO)) }
    // 用户手势叠加量：世界位移（米）与相对基准朝向的旋转
    var userOffset by remember(model.id) { mutableStateOf(Vector3.ZERO) }
    var userRotation by remember(model.id) { mutableStateOf(Quat.identity()) }
    // 控制面板偏移（右/上，米）；默认关闭模型手势，避免误触选中模型
    var panelDragX by remember(model.id) { mutableFloatStateOf(0f) }
    var panelDragY by remember(model.id) { mutableFloatStateOf(0f) }
    // 拖动面板的目标位置：实际位置在循环里平滑跟随，避免面板移动导致指针坐标反馈抖动
    var panelTargetX by remember(model.id) { mutableFloatStateOf(0f) }
    var panelTargetY by remember(model.id) { mutableFloatStateOf(0f) }
    var revealed by remember(model.id) { mutableStateOf(false) }
    var handHint by remember(model.id) {
        mutableStateOf(PICKUP_HINT_DEFAULT)
    }
    fun applyTransform() {
        val node = entity ?: return
        val transform = node.components[TransformComponent::class.java] ?: return
        val s = placement.scale * zoom
        val baseQ = EulerAngles(0f, yaw, 0f).toQuat()
        val forward = baseQ.rotateVector(Vector3(0f, 0f, -1f))

        // 数据朝向不一定一致（生成的模型 z 为正、内置 spz 为负），
        // 先按中心 z 的符号决定是否翻转 z；SHARP PLY 是 OpenCV（y 向下），内置 spz 已是 y 向上
        val zSign = if (placement.center.z >= 0f) -1f else 1f
        val ySign = if (model.fromStorage || model.yDown) -1f else 1f
        val scaleVec = Vector3(s, s * ySign, s * zSign)
        val fullQ = (userRotation * baseQ).normalize()

        val offset = if (placement.nearUnit != 0f) {
            if (placement.isScene) {
                maxOf(0f, SCENE_MIN_DISTANCE - s * placement.nearUnit)
            } else {
                TARGET_DISTANCE - s * placement.nearUnit
            }
        } else {
            offsetFor(placement.center, placement.size, s)
        }
        val basePos = Vector3(
            eye.x + forward.x * offset,
            eye.y + forward.y * offset,
            eye.z + forward.z * offset,
        )

        // 用户旋转/缩放以模型可视中心为枢轴，避免绕拍摄原点甩动
        val pivot = Vector3(
            placement.center.x * scaleVec.x,
            placement.center.y * scaleVec.y,
            placement.center.z * scaleVec.z,
        )
        val pivotBase = baseQ.rotateVector(pivot)
        val pivotNow = fullQ.rotateVector(pivot)

        transform.setQuaternion(fullQ)
        transform.setScaleVector(scaleVec)
        transform.setPosition(
            Vector3(
                basePos.x + userOffset.x + pivotBase.x - pivotNow.x,
                basePos.y + userOffset.y + pivotBase.y - pivotNow.y,
                basePos.z + userOffset.z + pivotBase.z - pivotNow.z,
            )
        )

        // 面板的位置/朝向由 StageLayout 统一计算（距离/下沉量集中在那里）。
        // 注意：面板底部不能压到 PICO 系统底栏，否则点击会被当成 home 手势。
        StageLayout.applyPanelTransform(eye, yaw, panelDragX, panelDragY) { position, rotation ->
            panelEntity?.components[TransformComponent::class.java]?.apply {
                setQuaternion(rotation)
                setPosition(position)
            }
        }
        panelEntity?.enabled = true
    }

    // 照片 -> 粒子 -> 张开手展开模型（仿 PinchDrop）
    val host = remember(model.id) {
        object : PickupHost {
            override val anchorEye: Vector3 get() = eye
            override val modelPlacement: Placement get() = placement
            override val modelEntity: Entity? get() = entity
            override fun reanchor(newEye: Vector3, newYaw: Float) {
                eye = newEye
                yaw = newYaw
            }
            override fun resetUserTransform() {
                zoom = 1f
                userOffset = Vector3.ZERO
                userRotation = Quat.identity()
            }
            override fun applyModelTransform() {
                applyTransform()
            }
            override fun setHint(text: String) {
                handHint = text
            }
            override fun onRevealed() {
                revealed = true
            }
        }
    }
    val controller = remember(model.id) { PickupController(hands, hmd, host) }

    DisposableEffect(Unit) {
        hmd.start()
        val startResult = hands.start()
        Log.i(TAG, "hands start=$startResult support=${hands.supportState.value}")
        onDispose {
            hmd.stop()
            hands.stop()
            entity?.destroy()
            entity = null
            // 面板也是我们自己加的实体，不销毁会留在 Stage 里挡住下一个模型
            panelEntity?.destroy()
            panelEntity = null
            controller.dispose()
        }
    }

    fun cutJobId(): String? {
        if (!model.fromStorage) return null
        val name = File(model.assetPath).nameWithoutExtension
        return name.removeSuffix("_cut").takeIf { it.isNotBlank() }
    }

    // 照片卡片阶段：把画廊/浏览器/生成工作台都收起来，避免挡住卡片；
    // 退出模型（onExit）时再统一恢复。
    LaunchedEffect(model.id) {
        // Stage 注册有延迟，single-shot 900ms 经常还没开好；
        // 改成重试，直到画廊真的收起来为止（最多约 3 秒）。
        delay(700)
        var hidden = false
        var tries = 0
        while (!hidden && tries < 8) {
            hidden = hideOtherWindows(navigator)
            if (!hidden) {
                delay(350)
                tries++
            }
        }
        Log.i(TAG, "hide windows done hidden=$hidden tries=$tries")
    }

    LaunchedEffect(model.id) {
        while (true) {
            controller.tick()
            // 面板平滑跟随拖动目标，阻尼掉指针坐标反馈造成的左右抖动
            val pdx = panelTargetX - panelDragX
            val pdy = panelTargetY - panelDragY
            if (abs(pdx) > 0.0005f || abs(pdy) > 0.0005f) {
                panelDragX += pdx * 0.25f
                panelDragY += pdy * 0.25f
                applyTransform()
            }
            delay(16)
        }
    }

    SpatialView(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(entity, revealed) {
                if (!revealed) return@pointerInput
                val target = entity ?: return@pointerInput
                detectSpatialTransformGesture(
                    context = context,
                    targetedToEntity = TargetEntity.hit(target),
                    onTransformBegin = { Log.i(TAG, "gesture begin") },
                    onTransformEnd = {
                        Log.i(TAG, "gesture end offset=$userOffset zoom=$zoom rot=$userRotation")
                    },
                ) { value ->
                    var changed = false

                    // 视图局部坐标：x 向右、y 向下、z 为手势深度，统一换算成米后累加
                    val drag = value.dragAmount
                    if (drag.x != 0f || drag.y != 0f || drag.z != 0f) {
                        userOffset = Vector3(
                            userOffset.x + drag.x.pxToMeters(density, converter),
                            userOffset.y - drag.y.pxToMeters(density, converter),
                            userOffset.z + drag.z.pxToMeters(density, converter),
                        )
                        changed = true
                    }
                    if (value.scaleValue.isFinite() && value.scaleValue != 1f) {
                        zoom = (zoom * value.scaleValue).coerceIn(0.2f, 2.5f)
                        changed = true
                    }
                    // 按需求：模型允许拖动/缩放，但不做旋转
                    if (changed) applyTransform()
                }
            },
        attachments = {
            AttachmentPanel(id = PANEL_ID) {
                StagePanel(
                    title = model.title,
                    subtitle = model.subtitle,
                    gaussianCount = model.gaussianCount,
                    revealed = revealed,
                    handHint = handHint,
                    status = status,
                    canCut = model.fromStorage,
                    onZoomIn = {
                        zoom = (zoom * 1.25f).coerceAtMost(2.5f)
                        applyTransform()
                    },
                    onZoomOut = {
                        zoom = (zoom / 1.25f).coerceAtLeast(0.2f)
                        applyTransform()
                    },
                    onReset = {
                        zoom = 1f
                        userOffset = Vector3.ZERO
                        userRotation = Quat.identity()
                        panelDragX = 0f
                        panelDragY = 0f
                        panelTargetX = 0f
                        panelTargetY = 0f
                        applyTransform()
                    },
                    onCut = {
                        val id = cutJobId()
                        if (id == null) {
                            status = "示例模型不支持裁切"
                        } else {
                            CutRequest.request(id)
                            ModelSelection.stageOpen = false
                            scope.launch {
                                // 同样先恢复画廊窗口（restore 要求 Stage 还开着），
                                // 否则关掉 Stage 后工作台仍然是隐藏的
                                val restored = navigator.restoreWindowContainer(GALLERY_CONTAINER_ID)
                                Log.i(TAG, "restore gallery window=$restored")
                                // 先退回共享空间，再开「生成」窗口
                                navigator.exitToSharedSpace(context)
                                navigator.openWindowContainer(
                                    SplatCatalog.UPLOAD_CONTAINER_ID,
                                    "upload",
                                    null,
                                )
                            }
                        }
                    },
                    onRecenter = {
                        scope.launch {
                            val pose = awaitHeadPose {
                                val p = hmd.latestData.hmdPose
                                if (p.position != Vector3.ZERO) {
                                    HeadPose(p.position, p.rotation)
                                } else {
                                    null
                                }
                            } ?: return@launch
                            eye = Vector3(pose.position.x, pose.position.y - 0.3f, pose.position.z)
                            yaw = pose.rotation.toEulerAngles().yaw
                            zoom = 1f
                            userOffset = Vector3.ZERO
                            userRotation = Quat.identity()
                            panelDragX = 0f
                            panelDragY = 0f
                            panelTargetX = 0f
                            panelTargetY = 0f
                            applyTransform()
                            Log.i(TAG, "recenter eye=$eye yaw=$yaw")
                        }
                    },
                    onExit = {
                        ModelSelection.stageOpen = false
                        scope.launch {
                            // 先把之前隐藏的窗口恢复出来，再关闭 Stage：
                            // SDK 规定 restoreWindowContainer 只有在 Stage 还开着时才生效，
                            // 顺序反了会抛 "There is no stage open"，窗口就回不来了。
                            restoreOtherWindows(navigator)
                            val restored = navigator.restoreWindowContainer(GALLERY_CONTAINER_ID)
                            Log.i(TAG, "restore gallery window=$restored")
                            // 看完模型先回到共享空间，否则 PICO 系统 UI 一直是隐藏的
                            navigator.exitToSharedSpace(context)

                            // 但浏览器窗口还开着的话，OK 手势必须有 Full Space 才能拿到手部数据，
                            // 所以退出模型后要把 AMBIENT Stage 重新打开，别把浏览器的独占模式带走。
                            if (SpaceMode.browserOpen) {
                                navigator.openStage(
                                    SplatCatalog.AMBIENT_STAGE_ID,
                                    com.pico.spatial.ui.platform.containers.StageStyle.Mixed,
                                )
                                SpaceMode.enter()
                                Log.i(TAG, "browser still open → re-enter full space for OK gesture")
                            }
                        }
                    },
                    onShowDirectly = { controller.showDirectly() },
                    onPanelDrag = { dx, dy ->
                        panelTargetX = (panelTargetX + dx).coerceIn(-0.9f, 0.9f)
                        // 往下最多 0.3m：再低会压到 PICO 系统底栏，
                        // 点击面板会被系统当成 home/关闭手势，app 直接回桌面
                        panelTargetY = (panelTargetY + dy).coerceIn(-0.3f, 0.7f)
                    },
                )
            }

        },
        initial = { content, attachments ->
            Log.i(TAG, "${model.id} stage initial start")

            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    // 本地生成的模型先过滤掉镜头前的黑色高斯层，避免两块"黑板"挡住模型
                    val path = if (model.fromStorage) {
                        runCatching { SplatFilter.ensureClean(File(model.assetPath)).absolutePath }
                            .getOrDefault(model.assetPath)
                    } else {
                        model.assetPath
                    }
                    GaussianSplattingResource(
                        path,
                        if (model.fromStorage) LoadType.FROM_STORAGE else LoadType.FROM_ASSETS,
                    )
                }
            }

            loaded.onFailure {
                Log.e(TAG, "${model.id} resource failed: ${it.message}", it)
                status = "加载失败：${it.message}"
            }

            val thumb = withContext(Dispatchers.IO) { loadThumbBitmap(context, model) }

            loaded.onSuccess { resource ->
                val node = Entity()
                val splat = GaussianSplattingComponent()
                splat.gaussianSplattingResource = resource
                // 性能模式在相机/模型快速移动时会有画面差异（闪烁），关掉用标准渲染
                splat.enablePerformanceMode = false
                node.components[GaussianSplattingComponent::class.java] = splat
                content.addEntity(node)

                // Stage 的原点/朝向是"打开 Stage 那一刻"的头位；用户转头后再打开，
                // 照片和模型会跟着新朝向走。这里换算回应用刚启动时的头位，
                // 保证每次都在应用一开始的位置出现。
                // 默认窗口就在应用启动位置（用户前方约 1.75m）。
                // 把窗口中心从窗口坐标空间换算到 Stage 坐标空间，
                // 沿窗口法线往用户方向退 1.75m 就是应用启动时的站位。
                val windowRoot = AppAnchor.windowRoot
                val stageRoot = controller.root ?: Entity().also {
                    content.addEntity(it)
                    controller.root = it
                }
                var anchored = false
                if (windowRoot != null) {
                    runCatching {
                        val winPos = stageRoot.convertPositionFrom(Vector3.ZERO, windowRoot)
                        val winQ = stageRoot.convertRotationFrom(Quat.identity(), windowRoot)
                        // 用"从用户指向窗口"的水平方向作为应用启动朝向，
                        // 照片/模型放在这个方向上，不再做 1.75m 后退（窗口距离不一定准）
                        val len = sqrt(winPos.x * winPos.x + winPos.z * winPos.z)
                        if (len > 0.05f) {
                            val dx = winPos.x / len
                            val dz = winPos.z / len
                            eye = Vector3(0f, 1.1f, 0f)
                            // baseQ.forward = (0,0,-1)，让它转到 (dx,0,dz)
                            yaw = kotlin.math.atan2(-dx, -dz)
                            anchored = true
                            Log.i(
                                TAG,
                                "anchor from window win=$winPos dir=($dx,$dz) yaw=$yaw",
                            )
                        }
                    }.onFailure {
                        Log.w(TAG, "window anchor failed: ${it.message}")
                    }
                }
                if (!anchored) {
                    eye = Vector3(0f, 1.1f, 0f)
                    yaw = 0f
                }
                Log.i(TAG, "${model.id} anchor eye=$eye yaw=$yaw")

                val bounds = runCatching { node.getVisualBounds(null) }.getOrNull()
                val size = bounds?.size ?: Vector3.ZERO
                val center = bounds?.center ?: Vector3.ZERO
                val scale = scaleFor(size)
                val scene = isScene(size)

                // 可交互：碰撞盒挂在可视中心上，作为模型的子实体。
                // 根实体是高斯渲染体本身，手势命中后按 TargetEntity.hit(root) 归属到模型。
                val collider = Entity()
                collider.components[TransformComponent::class.java] = TransformComponent().apply {
                    setPosition(center)
                }
                collider.components[InteractableComponent::class.java] = InteractableComponent()
                collider.components[CollisionComponent::class.java] = CollisionComponent(
                    collisionShape = listOf(
                        ShapeResource.createBox(
                            Vector3(
                                maxOf(size.x, 0.02f),
                                maxOf(size.y, 0.02f),
                                maxOf(size.z, 0.02f),
                            )
                        )
                    ),
                    physicsMaterial = PhysicsMaterialResource(),
                )
                node.addChild(collider)

                // 用基准朝向测一次"近面距离/缩放"，之后缩放与手势不再逐帧求包围盒
                val baseQ = EulerAngles(0f, yaw, 0f).toQuat()
                val forward = baseQ.rotateVector(Vector3(0f, 0f, -1f))
                val zSign = if (center.z >= 0f) -1f else 1f
                val ySign = if (model.fromStorage || model.yDown) -1f else 1f
                node.components[TransformComponent::class.java]?.apply {
                    setQuaternion(baseQ)
                    setScaleVector(Vector3(scale, scale * ySign, scale * zSign))
                    setPosition(eye)
                }
                val placed = runCatching { node.getVisualBounds(null) }.getOrNull()
                val nearUnit = placed?.let { b ->
                    val along = forward.x * (b.center.x - eye.x) +
                        forward.y * (b.center.y - eye.y) +
                        forward.z * (b.center.z - eye.z)
                    val spread = kotlin.math.abs(forward.x) * b.halfExtent.x +
                        kotlin.math.abs(forward.y) * b.halfExtent.y +
                        kotlin.math.abs(forward.z) * b.halfExtent.z
                    (along - spread) / scale
                }?.takeIf { it.isFinite() } ?: 0f

                placement = Placement(scale, center, size, scene, nearUnit)
                entity = node
                applyTransform()
                // 先不显示模型：等用户捏住照片、张开手后再展开
                node.enabled = revealed
                status = ""
                Log.i(
                    TAG,
                    "${model.id} mounted scale=$scale size=$size center=$center nearUnit=$nearUnit",
                )

                // 手部关节是全局坐标，转成 SpatialView 内容坐标再用
                if (controller.root == null) {
                    val root = Entity()
                    content.addEntity(root)
                    controller.root = root
                }

                if (thumb == null) {
                    // 没有缩略图（老模型/示例缺图）时退回直接显示
                    node.enabled = true
                    controller.revealWithoutAssets()
                }

                if (thumb != null && !controller.hasCard) {
                    // 卡片位置由 StageLayout 统一计算（距离/高度常量集中在那里）
                    val cardPos = StageLayout.cardPose(eye, yaw)
                    val assets = createPickupAssets(thumb, cardPos, yaw)
                    // 让照片卡片渲染在控制面板之上（order 小的后画、显示在前）
                    val bubbleOrder = DrawOrderGroup.create()
                    assets.cardBack.components[DrawOrderGroupComponent::class.java] =
                        DrawOrderGroupComponent(bubbleOrder, 1)
                    assets.card.components[DrawOrderGroupComponent::class.java] =
                        DrawOrderGroupComponent(bubbleOrder, 1)
                    panelEntity?.components[DrawOrderGroupComponent::class.java] =
                        DrawOrderGroupComponent(bubbleOrder, 2)
                    content.addEntity(assets.cardBack)
                    content.addEntity(assets.card)
                    assets.particles.forEach { content.addEntity(it) }
                    controller.attachCard(assets)
                }
            }

            panelEntity = attachments.entity(PANEL_ID)
            panelEntity?.let { content.addEntity(it) }

            // 两个面板的位置/朝向/启用状态统一在 applyTransform 里计算
            applyTransform()
        },
        update = { _, _ -> },
    )
}


/** 卡片阶段隐藏其它窗口（窗口层永远盖在 3D 之上，不收起会挡住照片卡片）。 */
private fun hideOtherWindows(navigator: com.pico.spatial.ui.platform.containers.SpatialNavigator): Boolean {
    var galleryHidden = false
    listOf(
        SplatCatalog.BROWSER_CONTAINER_ID,
        SplatCatalog.UPLOAD_CONTAINER_ID,
        GALLERY_CONTAINER_ID,
    ).forEach { id ->
        // 浏览器窗口里的视频是 SurfaceView：只 minimize 的话 surface 仍可能留在空间里，
        // 上下黑边会像两块黑板挡在模型前面。浏览器直接 close，退出时再重新打开。
        val ok = if (id == SplatCatalog.BROWSER_CONTAINER_ID) {
            runCatching { navigator.closeWindowContainer(id); true }.getOrElse { false }
        } else {
            runCatching { navigator.minimizeWindowContainer(id) }.getOrElse { false }
        }
        // 只有真正隐藏成功的才记下来，退出时恢复它
        if (ok) SpaceMode.rememberHidden(id)
        if (ok && id == GALLERY_CONTAINER_ID) galleryHidden = true
        Log.i(TAG, "hide window $id = $ok")
    }
    // 去掉了无参 minimizeWindowContainer()：Stage 没注册时它收的是"当前窗口"，
    // 也就是画廊自己，卡片会整页消失。画廊已经按 id 收过一次。
    return galleryHidden
}

/** 退出模型时把之前隐藏的窗口恢复回去。 */
private fun restoreOtherWindows(navigator: com.pico.spatial.ui.platform.containers.SpatialNavigator) {
    SpaceMode.takeHidden().forEach { id ->
        val restored = runCatching { navigator.restoreWindowContainer(id) }.getOrElse { false }
        if (!restored) {
            // 窗口在 Stage 里被关掉了，restore 无效，直接重新打开
            runCatching { navigator.openWindowContainer(id, null, null) }
        }
        Log.i(TAG, "restore window $id restored=$restored")
    }
}

/** 读取模型缩略图作为拾取用的照片卡片（本地生成模型用 jpg，内置模型用 assets）。 */
private fun loadThumbBitmap(context: android.content.Context, model: SplatModel): Bitmap? {
    val file = model.thumbFile
    if (file != null) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file, bounds)
        var sample = 1
        while (bounds.outWidth / sample > 512 || bounds.outHeight / sample > 512) sample *= 2
        return BitmapFactory.decodeFile(
            file,
            BitmapFactory.Options().apply { inSampleSize = sample },
        )
    }
    if (model.thumbAsset.isBlank()) return null
    return runCatching {
        context.assets.open(model.thumbAsset).use { BitmapFactory.decodeStream(it) }
    }.getOrNull()
}

