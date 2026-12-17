package com.jiarui.photosplat.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** 切割完成后点「去 AI 改图」：把切割结果图交给「生成」窗口替换为原图。 */
object CutPublish {
    var pendingFile: String? by mutableStateOf(null)
        private set

    fun publish(path: String) {
        pendingFile = path
    }

    fun consume(): String? {
        val path = pendingFile
        pendingFile = null
        return path
    }
}
