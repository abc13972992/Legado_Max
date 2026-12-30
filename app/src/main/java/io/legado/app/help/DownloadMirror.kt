package io.legado.app.help

import java.net.URI

/**
 * GitHub 下载加速镜像解析。
 *
 * 应用内检查更新的 APK 走系统 DownloadManager 直连 GitHub release 资产，
 * 在国内网络（广电/移动等）下基本连不动。这里把 GitHub 域名的下载 URL
 * 改写成加速镜像前缀形式（`https://<mirror>/<原始URL>`），多个镜像依次回退。
 *
 * 只对 GitHub 资产域名生效；其他下载用途（书源文件、WebView 任意下载等）不受影响。
 */
object DownloadMirror {

    /** 视为 GitHub 资产的下载域名。 */
    private val githubHosts = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "github-releases.githubusercontent.com",
        "codeload.github.com",
        "raw.githubusercontent.com",
        "gist.githubusercontent.com"
    )

    /** 依次回退的加速镜像，顺序即优先级。 */
    private val mirrors = listOf(
        "https://gh-proxy.com/",
        "https://ghproxy.net/"
    )

    /** 可用镜像数量，供调用方判断还能不能继续回退。 */
    val mirrorCount: Int get() = mirrors.size

    /** 镜像展示名，与 [mirrors] 一一对应，供下载源选择界面显示。 */
    private val mirrorNames = listOf("gh-proxy.com", "ghproxy.net")

    /** 指定序号镜像的展示名，越界返回 null。 */
    fun mirrorName(index: Int): String? = mirrorNames.getOrNull(index)

    fun isGithubUrl(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        return host in githubHosts
    }

    /**
     * 把 GitHub 下载 URL 改写为指定序号的镜像地址。
     * 非 GitHub URL 或序号越界时返回 null，调用方应回退为原始 URL 直连。
     */
    fun resolve(url: String, mirrorIndex: Int): String? {
        if (mirrorIndex !in mirrors.indices) return null
        if (!isGithubUrl(url)) return null
        return mirrors[mirrorIndex] + url
    }
}
