package io.pocketshare

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 基于 Root 权限的存储目录浏览工具
 * 使用 NUL（\0）字符分隔路径输出，完整保留文件夹名称中的空格、引号及 Unicode 字符
 */
object StorageDirectories {

    const val ROOT = "/storage"  // 允许浏览的存储根目录边界

    /**
     * [修复] 规范化路径字符串：去除首尾空白及非根目录的末尾斜杠，避免路径比对不一致
     */
    private fun normalize(path: String): String {
        val trimmed = path.trim()
        return if (trimmed == ROOT) ROOT else trimmed.trimEnd('/')
    }

    /**
     * 校验目标路径是否合法且严格位于 /storage 根目录及其子目录下
     */
    fun accepts(path: String): Boolean {
        if (path.isBlank() || path.contains('\u0000')) return false
        val normalized = normalize(path)
        if (!DirectoryPath.isValid(normalized)) return false

        // [修复] 显式拒绝 "." 与 ".." 路径段，防止通过 "/storage/../data" 绕过根目录限制
        val segments = normalized.split('/')
        if (segments.any { it == "." || it == ".." }) return false

        return normalized == ROOT || normalized.startsWith("$ROOT/")
    }

    /**
     * 获取指定存储目录的上一级父目录（到达 /storage 根目录时返回自身）
     */
    fun parent(path: String): String {
        val normalized = normalize(path)
        if (!accepts(normalized) || normalized == ROOT) return ROOT
        return normalized.substringBeforeLast('/').takeIf(::accepts) ?: ROOT
    }

    /**
     * 生成用于枚举子目录的 Root Shell 命令：
     * 1. 校验目标目录可读且可执行（可进入）
     * 2. 输出 "OK\0" 协议头确认目录有效
     * 3. 遍历普通子目录（*）及隐藏子目录（.[!.]*、..?*），过滤出目录（含指向目录的符号链接如 /storage/self/primary）并以 \0 分隔输出
     */
    fun command(path: String): String {
        val normalized = normalize(path)
        require(accepts(normalized)) { "Invalid storage path: $path" }
        return "p=${DirectoryPath.shellQuote(normalized)}; cd \"\$p\" && [ -r . ] && [ -x . ] || exit 1; " +
            "printf 'OK\\0'; for f in \"\$p\"/* \"\$p\"/.[!.]* \"\$p\"/..?*; do " +
            "if [ -d \"\$f\" ]; then printf '%s\\0' \"\$f\"; fi; done"
    }

    /**
     * 解析 Shell 返回的 NUL 分隔输出，过滤非法路径与非直接子目录，并按名称忽略大小写排序
     */
    fun parse(path: String, output: String): List<String> {
        val normalized = normalize(path)
        require(accepts(normalized)) { "Invalid storage path: $path" }

        // [修复] 定位 "OK\0" 协议起始标记（同时兼容首行或前置警告行之后的协议头）
        val markerIndex = when {
            output.startsWith("OK\u0000") -> 0
            else -> output.indexOf("\nOK\u0000").let { if (it >= 0) it + 1 else -1 }
        }
        require(markerIndex >= 0) { "Missing OK header in directory output" }

        return output.substring(markerIndex + 3)
            .split('\u0000')
            .map(::normalize)
            .filter { accepts(it) && parent(it) == normalized }
            .distinct()
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.substringAfterLast('/') })
    }

    /**
     * 通过 su 提权执行目录枚举并返回排序后的直接子目录完整路径列表
     */
    fun list(path: String): List<String> {
        val normalized = normalize(path)
        // [修复] 不再使用 redirectErrorStream(true)，防止 su/linker 的 stderr 警告混入 stdout 破坏二进制协议
        val process = ProcessBuilder("su", "-c", command(normalized)).start()
        // [修复] 立即关闭子进程 stdin，避免部分 su 实现等待标准输入导致挂起
        runCatching { process.outputStream.close() }

        val readerPool = Executors.newFixedThreadPool(2)
        try {
            // 并发排空 stdout 与 stderr 管道缓冲区，防止缓冲区写满导致子进程死锁
            val stdoutFuture = readerPool.submit<String> {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
            val stderrFuture = readerPool.submit<String> {
                process.errorStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            }

            check(process.waitFor(30, TimeUnit.SECONDS)) { "Root request timed out" }
            val stderrText = runCatching { stderrFuture.get(1, TimeUnit.SECONDS).trim() }.getOrDefault("")
            check(process.exitValue() == 0) {
                if (stderrText.isNotEmpty()) "Directory unavailable: $stderrText" else "Directory unavailable"
            }

            val stdoutText = runCatching { stdoutFuture.get(2, TimeUnit.SECONDS) }
                .getOrElse { throw IllegalStateException("Timed out reading directory output", it) }
            return parse(normalized, stdoutText)
        } finally {
            process.destroyForcibly()
            readerPool.shutdownNow()
        }
    }
}