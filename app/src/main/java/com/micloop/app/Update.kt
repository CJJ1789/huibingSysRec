package com.micloop.app

import java.net.HttpURLConnection
import java.net.URL

/**
 * 检查更新。
 *
 * 版本来源是仓库根目录的 version.txt（公开可读的 raw 地址）：
 *   第一行：最新版本号，例如 27.1.2
 *   第二行（可选）：下载页地址，缺省用仓库 Releases 页
 *
 * 只有「远端版本号比本机版本号高」才提醒，不会因为网络失败打扰用户。
 */
object Update {

    private const val VERSION_URL =
        "https://raw.githubusercontent.com/CJJ1789/huibingSysRec/main/version.txt"

    const val DEFAULT_PAGE = "https://github.com/CJJ1789/huibingSysRec/releases"

    data class Result(
        /** 远端最新版本号，取不到时为 null */
        val latest: String?,
        /** 下载页地址 */
        val url: String,
        /** 失败原因，成功时为 null */
        val error: String?,
    )

    fun currentVersion(): String = BuildConfig.VERSION_NAME

    /** 远端版本号是否比当前版本高（按点分段比较，非数字段按 0 处理）。 */
    fun isNewer(latest: String, current: String = currentVersion()): Boolean {
        val a = split(latest)
        val b = split(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrNull(i) ?: 0
            val y = b.getOrNull(i) ?: 0
            if (x != y) return x > y
        }
        return false
    }

    private fun split(v: String): List<Int> =
        v.trim().removePrefix("v").removePrefix("V")
            .split('.', '-', '+', '_')
            .map { it.toIntOrNull() ?: 0 }

    fun check(): Result {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(VERSION_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                requestMethod = "GET"
                setRequestProperty("Cache-Control", "no-cache")
                instanceFollowRedirects = true
            }
            val code = conn.responseCode
            if (code != 200) {
                return Result(null, DEFAULT_PAGE, "HTTP " + code)
            }
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            var latest: String? = null
            var page = DEFAULT_PAGE
            for (raw in text.split('\n', '\r')) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                if (line.startsWith("http://") || line.startsWith("https://")) {
                    page = line
                } else if (latest == null) {
                    latest = line
                }
            }
            if (latest == null || latest.none { it.isDigit() }) {
                return Result(null, page, "version.txt 内容无效")
            }
            return Result(latest, page, null)
        } catch (t: Throwable) {
            return Result(null, DEFAULT_PAGE, t.javaClass.simpleName + ": " + (t.message ?: ""))
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }
}
