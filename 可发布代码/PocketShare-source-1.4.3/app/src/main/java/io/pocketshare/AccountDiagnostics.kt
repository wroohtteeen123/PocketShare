package io.pocketshare

/**
 * 账号诊断信息清理工具类。
 * 必须在截断日志之前先执行脱敏处理，防止因截断导致部分凭据片段残留而绕过脱敏保护。
 */
object AccountDiagnostics {
    /**
     * 对子进程输出的诊断信息进行脱敏和清洗。
     *
     * @param output 子进程的原始输出文本
     * @param password 需要屏蔽的敏感明文密码
     * @return 脱敏、过滤控制字符并限制长度后的安全诊断文本
     */
    fun sanitize(output: String, password: String): String {
        // 1. 若密码非空，将输出中出现的所有明文密码替换为占位符
        var text = if (password.isEmpty()) output else output.replace(password, "[REDACTED]")
        // 2. 匹配 32 位及以上的十六进制字符串（如 NTLM/MD5/SHA 等密码哈希或密钥），替换为哈希脱敏占位符
        text = text.replace(Regex("(?i)\\b[0-9a-f]{32,}\\b"), "[REDACTED HASH]")
        // 3. 过滤除换行符和制表符以外的所有 ISO 控制字符（防止终端控制符注入或乱码）
        return text.filter { it == '\n' || it == '\t' || !it.isISOControl() }
            // 4. 去除首尾空白并仅保留末尾 6000 个字符（保留最新的报错上下文），若无内容则返回默认提示
            .trim().takeLast(6000).ifBlank { "No subprocess diagnostic output" }
    }
}