package io.legado.app.model

import android.content.Context
import io.legado.app.constant.IntentAction
import io.legado.app.service.DownloadService
import io.legado.app.utils.startService

object Download {


    /**
     * 启动下载服务
     * @param context 上下文
     * @param url 下载URL
     * @param fileName 文件名
     * @param mirrorIndex 下载源：-1 直连，0..n 镜像序号；缺省表示由服务按直连处理
     */
    fun start(
        context: Context,
        url: String,
        fileName: String,
        sourceUrl: String? = null,
        mirrorIndex: Int = Int.MIN_VALUE
    ) {
        context.startService<DownloadService> {
            action = IntentAction.start
            putExtra("url", url)
            putExtra("fileName", fileName)
            putExtra("sourceUrl", sourceUrl)
            if (mirrorIndex != Int.MIN_VALUE) putExtra("mirrorIndex", mirrorIndex)
        }
    }

}