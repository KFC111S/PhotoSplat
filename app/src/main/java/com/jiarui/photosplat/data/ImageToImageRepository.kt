package com.jiarui.photosplat.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.util.Base64
import android.util.Log
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val TAG = "PhotoSplat"

/** 服务上的 img2img 代理（Key 只在服务端，App 不持有）。地址来自统一配置，和 SHARP 同一服务。 */
private val img2imgUrl: String get() = ApiConfig.fullUrl("/v1/img2img")

/**
 * 图文生图（AI 改图）数据源。
 *
 * 走服务端代理：App 只发 {@code prompt + image_b64}，由 api_server.py 带 Key 调 OUO，
 * 轮询到结果后回传 Base64。网络失败时退回本地滤镜，保证「生成 3D」链路不中断。
 */
object ImageToImageRepository {

    /**
     * 生成风格化图片；云端失败时自动降级到本地滤镜。
     * [onRemoteFailure] 在降级前回调，便于 UI 提示“云端失败、已兜底”。
     */
    suspend fun generateStyle(
        image: Bitmap,
        prompt: String,
        removeBg: Boolean = false,
        onRemoteFailure: ((Throwable) -> Unit)? = null,
    ): Bitmap = withContext(Dispatchers.IO) {
        runCatching { requestRemote(image, prompt, removeBg) }
            .onFailure {
                Log.w(TAG, "img2img failed: ${it.message}; fallback to local filter")
                onRemoteFailure?.invoke(it)
            }
            .getOrElse { localFilter(image) }
    }

    /** 调服务端 /v1/img2img：JPEG90（抠图时用 PNG）→ Base64 → 等待结果 → 解码 Bitmap。 */
    private fun requestRemote(image: Bitmap, prompt: String, removeBg: Boolean): Bitmap {
        val encoded = ByteArrayOutputStream().use { out ->
            if (removeBg) {
                image.compress(Bitmap.CompressFormat.PNG, 100, out)
            } else {
                image.compress(Bitmap.CompressFormat.JPEG, 90, out)
            }
            out.toByteArray()
        }
        val body = JSONObject().apply {
            put("prompt", prompt)
            put("image_b64", Base64.encodeToString(encoded, Base64.NO_WRAP))
            if (removeBg) put("remove_bg", true)
        }.toString().toByteArray()

        val conn = (URL(img2imgUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            // 服务端最长轮询 180s，读超时要比它长
            readTimeout = 200_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        try {
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                error("img2img HTTP $code: ${text.take(200)}")
            }
            val b64 = JSONObject(text).optString("image_b64")
            if (b64.isBlank()) error("img2img 返回缺少 image_b64")
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: error("img2img 结果解码失败")
        } finally {
            conn.disconnect()
        }
    }

    /** 兜底：提饱和 + 冷暖渐变，保证离线时仍能出一张风格化图。 */
    private fun localFilter(image: Bitmap): Bitmap {
        val w = image.width.coerceAtLeast(1)
        val h = image.height.coerceAtLeast(1)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)

        val matrix = ColorMatrix().apply { setSaturation(1.6f) }
        matrix.postConcat(
            ColorMatrix(
                floatArrayOf(
                    1.08f, 0f, 0f, 0f, 12f,
                    0f, 1.04f, 0f, 0f, 8f,
                    0f, 0f, 1.18f, 0f, 20f,
                    0f, 0f, 0f, 1f, 0f,
                ),
            ),
        )
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(matrix)
        }
        canvas.drawBitmap(image, 0f, 0f, paint)

        val overlay = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, w.toFloat(), h.toFloat(),
                intArrayOf(0x33FF9A5A, 0x225A9AFF),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP,
            )
            xfermode = PorterDuffXfermode(PorterDuff.Mode.OVERLAY)
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), overlay)
        return out
    }
}