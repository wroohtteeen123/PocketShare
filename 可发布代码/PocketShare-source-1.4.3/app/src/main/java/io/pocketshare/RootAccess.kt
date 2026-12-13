package io.pocketshare

import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Root 权限工具类。
 * 仅用于本地 SMB 服务监听以及将标准 TCP 445 端口流量重定向到本地非特权端口。
 */
object RootAccess {
    /** SMB 协议默认的标准端口号（低于 1024 的特权端口，Android/Linux 下普通应用无法直接绑定） */
    private const val SMB_PORT = 445

    /** 单条 Root 命令最大等待时长（秒），防止异常挂载或 su 挂起导致线程永久阻塞 */
    private const val COMMAND_TIMEOUT_SECONDS = 30L

    private val watchdog = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "pocketshare-su-watchdog").apply { isDaemon = true }
    }

    /**
     * Root 命令执行结果封装类
     *
     * @property succeeded 命令是否执行成功（退出码为 0）
     * @property output 标准输出与标准错误合并后的文本内容
     * @property exitCode 进程退出码，若进程未正常启动则为 null
     */
    data class CommandResult(val succeeded: Boolean, val output: String, val exitCode: Int? = null)

    /**
     * 检查当前设备是否已获取可用的 Root 权限（通过 `id` 命令判断是否包含 `uid=0`）
     */
    fun isAvailable() = execute("id").output.contains("uid=0")

    /**
     * 启用标准 SMB 端口（445）转发，将外部访问 445 端口的 TCP 流量重定向到指定的本地端口。
     *
     * @param localPort 本地实际监听 SMB 服务的非特权端口号
     * @return 端口转发规则是否添加成功
     */
    fun enableStandardPort(localPort: Int): Boolean {
        val rule = "-p tcp --dport $SMB_PORT -j REDIRECT --to-ports $localPort"
        // 先尝试删除可能已存在的相同规则，保证操作幂等，避免重复添加规则
        execute("iptables -t nat -D PREROUTING $rule")
        // 向 nat 表的 PREROUTING 链追加端口重定向规则
        return execute("iptables -t nat -A PREROUTING $rule").succeeded
    }

    /**
     * 禁用标准 SMB 端口（445）转发，移除对应的 iptables 重定向规则。
     *
     * @param localPort 此前映射的本地端口号
     */
    fun disableStandardPort(localPort: Int) {
        val rule = "-p tcp --dport $SMB_PORT -j REDIRECT --to-ports $localPort"
        execute("iptables -t nat -D PREROUTING $rule")
    }

    /**
     * 以 Root 权限执行命令，仅返回是否执行成功
     */
    fun runChecked(command: String) = execute(command).succeeded

    /**
     * 以 Root 权限执行命令，仅返回输出结果文本
     */
    fun runForOutput(command: String) = execute(command).output

    /**
     * 检查指定路径的文件是否存在且具有可执行权限（`test -x`）。
     * 对路径中的单引号进行 POSIX Shell 安全转义（替换为 `'"'"'`），防止命令注入。
     */
    fun fileExists(path: String) = runChecked("test -x '${path.replace("'", "'\\\"'\\\"'")}'")

    /**
     * 通过 `su -c` 以 Root 权限执行单条 Shell 命令。
     *
     * @param command 要执行的 Shell 命令字符串
     * @return 包含执行状态、合并输出和退出码的 [CommandResult]
     */
    fun execute(command: String): CommandResult {
        var process: Process? = null
        val timedOut = AtomicBoolean(false)
        var timeoutTask: java.util.concurrent.ScheduledFuture<*>? = null
        return try {
            // 启动 su 子进程，并将标准错误流合并到标准输出流中统一读取
            process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            // 无需标准输入时立即关闭 stdin，避免部分 su 实现等待输入流关闭而挂起
            runCatching { process.outputStream.close() }
            timeoutTask = watchdog.schedule({
                timedOut.set(true)
                process.destroyForcibly()
            }, COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)

            val output = BufferedReader(InputStreamReader(process.inputStream)).use {
                it.readLines().joinToString("\n")
            }
            val code = process.waitFor()
            if (timedOut.get()) {
                CommandResult(false, "Root command timed out")
            } else {
                CommandResult(code == 0, output.trim(), code)
            }
        } catch (error: Exception) {
            if (timedOut.get()) {
                CommandResult(false, "Root command timed out")
            } else {
                CommandResult(false, error.message ?: error.javaClass.simpleName)
            }
        } finally {
            timeoutTask?.cancel(false)
            process?.destroyForcibly()
        }
    }

    /**
     * 以 Root 权限执行命令，并通过标准输入（stdin）向子进程传递敏感数据。
     * 敏感凭据（如密码）应通过 stdin 传递，严禁直接拼接在 `su` 命令行参数中，以防在进程列表（ps）中泄露。
     *
     * @param command 要执行的 Shell 命令字符串
     * @param input 写入子进程标准输入的文本内容
     * @return 包含执行状态、合并输出和退出码的 [CommandResult]
     */
    fun executeWithInput(command: String, input: String): CommandResult {
        var process: Process? = null
        val timedOut = AtomicBoolean(false)
        var timeoutTask: java.util.concurrent.ScheduledFuture<*>? = null
        return try {
            process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            timeoutTask = watchdog.schedule({
                timedOut.set(true)
                process.destroyForcibly()
            }, COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)

            // 子进程如果提前异常退出可能会关闭 stdin 导致写入抛出 Broken pipe；
            // 使用 runCatching 忽略写入异常，以便继续读取子进程输出的链接器或环境错误信息。
            runCatching { process.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(input) } }
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val code = process.waitFor()
            if (timedOut.get()) {
                CommandResult(false, "Account operation timed out")
            } else {
                CommandResult(code == 0, output.trim(), code)
            }
        } catch (_: Exception) {
            // 捕获异常时返回通用错误提示，避免异常堆栈泄露敏感凭据信息
            CommandResult(false, if (timedOut.get()) "Account operation timed out" else "Account operation failed")
        } finally {
            timeoutTask?.cancel(false)
            process?.destroyForcibly()
        }
    }
}