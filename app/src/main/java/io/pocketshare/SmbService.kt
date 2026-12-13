package io.pocketshare

import android.app.*
import android.content.Intent
import android.os.Build
import android.os.IBinder
import java.io.File
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 原生 Samba 服务端（smbd，支持 SMB2/SMB3，兼容 iOS“文件” App）前台服务
 * 负责解压内置 Samba 二进制环境、生成 smb.conf 配置、管理共享账户及监控运行状态
 */
class SmbService : Service() {

    companion object {
        // Intent 传入的配置参数键名
        const val EXTRA_PORT = "port"
        const val EXTRA_SHARE_PATH = "share_path"
        const val EXTRA_ALLOW_GUEST = "allow_guest"
        const val EXTRA_ALLOW_WRITE = "allow_write"
        const val EXTRA_REQUIRE_ENCRYPTION = "require_encryption"

        // 服务状态广播 Action 及 Extra 键名
        const val ACTION_STATUS = "io.pocketshare.SAMBA_STATUS"
        const val EXTRA_STATUS = "status"

        private const val CHANNEL = "samba_server"   // 通知渠道 ID
        private const val BUNDLE_VERSION = "11"      // 内置 Samba 资源包版本号（升级时触发重新解压）
        private const val MAX_LOG_FILES = 5          // [修复] 最多保留的历史诊断日志数量

        // [修复] 全局进程操作互斥锁：串行化旧实例 onDestroy 的清理线程与新实例的启动流程，防止快速重启时误杀新 smbd 进程
        private val processLock = Any()
    }

    private lateinit var stateDir: File              // Samba 运行时状态根目录（filesDir/samba）
    private lateinit var startupLog: File            // 当前启动实例对应的 smbd 诊断日志文件

    // 防止 onStartCommand 被重复触发导致并行启动多个实例
    private val startRequested = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile private var notificationStatus = ""    // 当前通知栏展示的服务状态文案
    @Volatile private var stopped = false            // 服务是否已收到销毁/停止指令
    @Volatile private var readyForMonitoring = false // smbd 是否已就绪并允许监控线程检查存活状态
    @Volatile private var activePort = 4450          // [修复] 添加 @Volatile 保证后台启动线程写入后监控线程立即可见

    // ==================== 定时网速与进程存活监控 ====================
    private val monitor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
    private var tx = -1L                             // 上次采样的累计发送字节数
    private var rx = -1L                             // 上次采样的累计接收字节数
    private var sampledAt = 0L                       // 上次网速采样时间戳（毫秒）
    private var processCheckedAt = 0L                // 上次检查 smbd 进程存活的时间戳（毫秒）
    private var processRunning = false               // 最近一次检测到的 smbd 进程存活状态

    override fun onCreate() {
        super.onCreate()
        // [修复] 通知渠道仅在服务创建时注册一次，避免每秒刷新通知时重复触发系统 Binder 调用
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Samba server", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    /**
     * 按应用内设置的独立语言环境（Per-App Language）获取本地化字符串资源
     */
    private fun ui(id: Int, vararg args: Any): String {
        val locales = if (Build.VERSION.SDK_INT >= 33) {
            androidx.core.os.LocaleListCompat.wrap(getSystemService(LocaleManager::class.java).applicationLocales)
        } else {
            androidx.appcompat.app.AppCompatDelegate.getApplicationLocales()
        }
        val config = android.content.res.Configuration(resources.configuration)
        config.setLocales(
            if (locales.isEmpty) android.content.res.Resources.getSystem().configuration.locales
            else android.os.LocaleList.forLanguageTags(locales.toLanguageTags())
        )
        return createConfigurationContext(config).getString(id, *args)
    }

    /**
     * 启动定时监控任务：按用户设定的采样间隔刷新实时网速与进程状态，并更新常驻通知栏
     */
    private fun beginMonitoring() {
        monitor.scheduleWithFixedDelay({
            if (!stopped) runCatching {
                val now = android.os.SystemClock.elapsedRealtime()
                // 未达到用户配置的刷新间隔时跳过本次采样
                if (sampledAt != 0L && now - sampledAt < SpeedSettings.interval(this)) return@runCatching

                val nextTx = android.net.TrafficStats.getTotalTxBytes()
                val nextRx = android.net.TrafficStats.getTotalRxBytes()

                fun rate(current: Long, previous: Long): String {
                    if (current < 0 || previous < 0 || current < previous || now <= sampledAt) return "—"
                    val bytes = (current - previous) * 1000.0 / (now - sampledAt)
                    return if (bytes >= 1048576) "%.1f MB/s".format(bytes / 1048576)
                    else "%.1f KB/s".format(bytes / 1024)
                }

                val speed = ui(R.string.notify_speed, rate(nextTx, tx), rate(nextRx, rx))
                tx = nextTx
                rx = nextRx
                sampledAt = now

                // 服务启动就绪后，每 5 秒轮询一次 smbd 进程是否仍在运行
                if (readyForMonitoring) {
                    if (processCheckedAt == 0L || now - processCheckedAt >= 5000L) {
                        processRunning = !SambaProcesses.snapshot(this)["bin/smbd"].isNullOrEmpty()
                        processCheckedAt = now
                    }
                    // [修复] 若检测到 smbd 进程意外崩溃退出，同步通知主界面并结束前台服务，避免僵尸通知常驻
                    if (!processRunning) {
                        stopped = true
                        stopWith(ui(R.string.notify_stopped))
                        return@runCatching
                    }
                    notificationStatus = ui(R.string.notify_running, activePort)
                } else {
                    notificationStatus = ui(R.string.notify_starting)
                }

                if (!stopped) {
                    getSystemService(NotificationManager::class.java)
                        .notify(7, notification("$notificationStatus\n$speed"))
                }
            }
        }, 0, 1000, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 确保同一个 Service 生命周期内只执行一次启动流程
        if (!startRequested.compareAndSet(false, true)) return START_NOT_STICKY

        // 立即进入前台服务状态，避免 Android 8.0+ 触发 ForegroundServiceDidNotStartInTimeException
        startForeground(7, notification(ui(R.string.notify_starting_samba)))
        beginMonitoring()
        Thread({ startSamba(intent ?: Intent()) }, "pocketshare-samba").start()
        return START_NOT_STICKY
    }

    /**
     * 核心启动流程（运行在后台线程）：
     * 校验 Root 与参数 -> 生成配置与账户数据库 -> 解压内置 Samba -> 启动 smbd 并探测端口就绪
     */
    private fun startSamba(intent: Intent) {
        try {
            if (stopped) return
            if (!RootAccess.isAvailable()) return stopWith(ui(R.string.service_root))

            val smbd = findSmbd() ?: return stopWith(ui(R.string.service_bundle))
            stateDir = File(filesDir, "samba")
            if (!stateDir.exists() && !stateDir.mkdirs()) return stopWith(ui(R.string.service_directory))

            val port = intent.getIntExtra(EXTRA_PORT, 4450)
            activePort = port
            val path = intent.getStringExtra(EXTRA_SHARE_PATH) ?: File(getExternalFilesDir(null), "share").absolutePath

            // 通过 Root 校验目标共享目录是否存在（避免普通应用权限无法访问外部存储路径）
            if (!DirectoryPath.isValid(path) || !RootAccess.runChecked("test -d ${DirectoryPath.shellQuote(path)}")) {
                return stopWith(ui(R.string.directory_unavailable))
            }

            val guest = intent.getBooleanExtra(EXTRA_ALLOW_GUEST, true)
            val write = intent.getBooleanExtra(EXTRA_ALLOW_WRITE, true)
            val encrypted = intent.getBooleanExtra(EXTRA_REQUIRE_ENCRYPTION, false)

            // 加载共享账户列表并校验访问策略合法性
            val accountStore = ShareAccounts(this)
            val accounts = accountStore.load()
            if (!guest && accounts.none { it.enabled }) return stopWith(ui(R.string.accounts_required))
            if (encrypted && guest) return stopWith(ui(R.string.encryption_invalid))

            // 写入 smb.conf 与 accounts.passwd，并清理过期诊断日志
            writeConfig(path, port, guest, write, encrypted, accounts)

            // 每次启动重建专用 passdb（accounts.tdb），确保已删除/禁用的旧账户彻底失效
            val passdb = DirectoryPath.shellQuote(File(stateDir, "private/accounts.tdb").absolutePath)
            check(RootAccess.runChecked("umask 077; : > $passdb && chmod 600 $passdb")) { ui(R.string.accounts_error) }
            accounts.filter { it.enabled }.forEach { user ->
                createUser(smbd, user.name, accountStore.password(user))
            }

            report(ui(if (encrypted) R.string.encryption_required_status else R.string.encryption_optional_status))
            report(ui(R.string.server_copy_status))

            // [修复] 统一使用 shell() 转义路径，防止自定义路径含单引号导致命令注入或执行异常
            val runtime = bundledRoot()
            val env = runtimeEnvironment(runtime)
            val escapedSmbd = shell(smbd)
            val escapedConfig = shell(configFile().absolutePath)

            // 校验内置 Samba 运行库与动态链接是否完整（执行 smbd -V）
            val check = RootAccess.execute("${env}'$escapedSmbd' -V")
            if (!check.succeeded) return stopWith(ui(R.string.service_library, diagnostic(check.output)))

            // [修复] 在互斥锁内先清理可能残留的旧 smbd 进程，再拉起新进程，消除快速重启时的进程误杀竞态
            val result = synchronized(processLock) {
                if (stopped) return
                SambaProcesses.kill(this)
                RootAccess.execute("${env}'$escapedSmbd' -D -s '$escapedConfig'")
            }

            if (stopped) {
                synchronized(processLock) { SambaProcesses.kill(this) }
                return
            }
            if (!result.succeeded) return stopWith(ui(R.string.service_start, diagnostic(result.output)))

            // 轮询探测（最多 10 次，每次间隔 500ms）：确认 PID 存活且本地 TCP 端口已开始监听
            val pidFile = File(stateDir, "run/smbd.pid").absolutePath
            var ready = false
            var processAlive = false
            for (attempt in 1..10) {
                if (stopped) break
                Thread.sleep(500)
                // [修复] 轮询期间若收到停止请求则立即中断并清理进程，防止启动中途取消后仍误报就绪
                if (stopped) break
                processAlive = RootAccess.runChecked("test -s '${shell(pidFile)}' && kill -0 \$(cat '${shell(pidFile)}')")
                if (processAlive && runCatching {
                        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) }
                    }.isSuccess
                ) {
                    ready = true
                    break
                }
            }

            if (stopped) {
                synchronized(processLock) { SambaProcesses.kill(this) }
                return
            }

            if (ready) {
                readyForMonitoring = true
                notificationStatus = ui(R.string.notify_running, port)
                report(ui(R.string.service_ready, port))
            } else {
                // 启动超时未就绪时，读取末尾 80 行诊断日志并停止服务
                val log = RootAccess.runForOutput(
                    "test -f '${shell(startupLog.absolutePath)}' && tail -n 80 '${shell(startupLog.absolutePath)}'"
                )
                stopWith(ui(R.string.service_check, processAlive.toString(), port, diagnostic(log)))
            }
        } catch (error: Exception) {
            if (!stopped) {
                stopWith(ui(R.string.service_config, diagnostic(error.message ?: error.javaClass.simpleName)))
            }
        }
    }

    /** 广播错误/终止原因并停止当前 Service */
    private fun stopWith(message: String) {
        report(message)
        stopSelf()
    }

    /** 查找可用的 smbd 可执行文件路径（优先使用内置解压版本，其次使用用户配置路径） */
    private fun findSmbd(): String? {
        val configured = getSharedPreferences("settings", MODE_PRIVATE).getString("smbd_path", "")
        val bundled = runCatching { File(bundledRoot(), "bin/smbd").absolutePath }.getOrNull()
        return listOf(bundled, configured).firstOrNull { !it.isNullOrEmpty() && RootAccess.fileExists(it) }
    }

    /**
     * 确保内置 Samba 运行环境已解压至私有目录，并修复可执行权限与符号链接
     */
    private fun bundledRoot(): File {
        val destination = File(filesDir, "native-samba")
        val marker = File(destination, ".ready")
        // 若版本标记不匹配或首次运行，则清空旧目录并重新释放资源
        if (!marker.exists() || marker.readText() != BUNDLE_VERSION) {
            destination.deleteRecursively()
            copyAssetTree("samba-arm64", destination)
            val escaped = shell(destination.absolutePath)
            if (!RootAccess.runChecked("chmod -R 700 '$escaped/bin' '$escaped/lib' '$escaped/libexec'")) {
                throw IllegalStateException("Cannot mark bundled Samba executable")
            }
            restoreAssetLinks(destination)
            marker.writeText(BUNDLE_VERSION)
        }
        return destination
    }

    /** 递归将 APK assets 中的目录树复制到目标文件系统目录 */
    private fun copyAssetTree(source: String, destination: File) {
        val children = assets.list(source) ?: emptyArray()
        if (children.isEmpty()) {
            destination.parentFile?.mkdirs()
            assets.open(source).use { input ->
                FileOutputStream(destination).use { input.copyTo(it) }
            }
        } else {
            destination.mkdirs()
            children.forEach { copyAssetTree("$source/$it", File(destination, it)) }
        }
    }

    /**
     * 根据打包清单 samba-links.txt 还原共享库与二进制文件的软链接（APK assets 不支持直接存储 symlink）
     */
    private fun restoreAssetLinks(destination: File) {
        assets.open("samba-arm64/samba-links.txt").bufferedReader().useLines { lines ->
            lines.forEach { line ->
                val parts = line.split('\t', limit = 2)
                if (parts.size != 2) return@forEach
                val link = File(destination, parts[0].removePrefix("./"))
                link.parentFile?.mkdirs()
                val target = shell(parts[1])
                val linkPath = shell(link.absolutePath)
                // [修复] 校验软链接创建结果，若失败则中断解压流程，避免写入 .ready 导致后续复用残缺环境
                if (!RootAccess.runChecked("ln -sfn '$target' '$linkPath'")) {
                    throw IllegalStateException("Cannot restore Samba symlink: ${parts[0]} -> ${parts[1]}")
                }
            }
        }
    }

    /**
     * 调用 smbpasswd 静默注册共享用户并设置密码
     */
    private fun createUser(smbd: String, user: String, password: String) {
        val smbpasswd = smbd.replace("/sbin/smbd", "/bin/smbpasswd").replace("/bin/smbd", "/bin/smbpasswd")
        check(RootAccess.fileExists(smbpasswd)) { ui(R.string.service_account_tool) }
        check(AccountPolicy.validName(user) && AccountPolicy.validPassword(password)) { ui(R.string.accounts_error) }

        val result = RootAccess.executeWithInput(
            "${runtimeEnvironment(bundledRoot())}'${shell(smbpasswd)}' -c '${shell(configFile().absolutePath)}' -D 0 -s -a '${shell(user)}'",
            "$password\n$password\n"
        )
        if (!result.succeeded) {
            // 脱敏密码信息后将错误详情写入启动日志
            val details = "smbpasswd user=$user exit=${result.exitCode ?: "unavailable"}\n" +
                AccountDiagnostics.sanitize(result.output, password)
            runCatching { startupLog.appendText("$details\n") }
            error(ui(R.string.account_provision_error, user) + "\n" + details)
        }
    }

    /**
     * 构建运行原生 Samba 所需的环境变量（指定动态库路径及路径重定向 LD_PRELOAD 钩子）
     */
    private fun runtimeEnvironment(runtime: File): String {
        val root = shell(runtime.absolutePath)
        return "export PREFIX='$root'; export LD_LIBRARY_PATH='$root/lib:$root/lib/samba'; " +
            "export POCKETSHARE_RUNTIME='$root'; export POCKETSHARE_STATE='${shell(stateDir.absolutePath)}'; " +
            "export POCKETSHARE_MODULES='$root/lib/samba'; " +
            "export LD_PRELOAD='$root/lib/libpocketshare-paths.so'; export PATH='$root/bin':\$PATH; "
    }

    /**
     * 创建 Samba 工作子目录、清理过期诊断日志、初始化本次启动日志并生成 smb.conf
     */
    private fun writeConfig(
        path: String,
        port: Int,
        guest: Boolean,
        write: Boolean,
        encrypted: Boolean,
        accounts: List<ShareAccount>
    ) {
        listOf("private", "lock", "state", "cache", "run", "log").forEach { File(stateDir, it).mkdirs() }

        // [修复] 清理历史诊断日志文件，仅保留最近的 MAX_LOG_FILES - 1 份，防止长期启停导致磁盘空间堆积
        val logDir = File(stateDir, "log")
        logDir.listFiles()
            ?.filter { it.name.startsWith("smbd-") && it.extension == "log" }
            ?.sortedByDescending { it.name }
            ?.drop(MAX_LOG_FILES - 1)
            ?.forEach { runCatching { it.delete() } }

        // 生成虚拟账户映射表供路径钩子/NSS 解析 UID
        File(stateDir, "private/accounts.passwd").apply {
            writeText(accounts.joinToString("\n", postfix = "\n") { "${it.name}:${it.uid}" })
            setReadable(false, false); setReadable(true, true)
            setWritable(false, false); setWritable(true, true)
        }

        val root = stateDir.absolutePath
        startupLog = File(logDir, "smbd-${System.currentTimeMillis()}.log")
        // 预先创建本次日志文件，确保即便在账户配置阶段失败也能保留诊断记录
        startupLog.writeText("PocketShare: preparing Samba configuration\n")
        startupLog.setReadable(false, false); startupLog.setReadable(true, true)
        startupLog.setWritable(false, false); startupLog.setWritable(true, true)

        // [修复] 同时过滤 \r 和 \n，防止路径中含回车符导致 smb.conf 配置行注入
        val sanitizedPath = path.replace("\r", "").replace("\n", "")

        val config = """[global]
workgroup = WORKGROUP
server string = PocketShare Samba
${SmbTransportPolicy.config(guest, encrypted)}
# Android 本地应用写入不会触发 Samba 目录租约中断，因此目录缓存默认关闭，仅保留文件租约
smb3 directory leases = ${if (getSharedPreferences("settings", MODE_PRIVATE).getBoolean("directory_cache", false)) "yes" else "no"}
kernel change notify = yes
change notify = yes
smb ports = $port
disable netbios = yes
bind interfaces only = no
${AccountPolicy.guestMapping(guest)}
guest account = root
passdb backend = tdbsam:$root/private/accounts.tdb
ncalrpc dir = $root/run/ncalrpc
private dir = $root/private
lock directory = $root/lock
state directory = $root/state
cache directory = $root/cache
pid directory = $root/run
log file = ${startupLog.absolutePath}
max log size = 256
log level = 3

[Share]
path = $sanitizedPath
browseable = yes
${AccountPolicy.config(accounts, guest, write)}
guest ok = ${if (guest) "yes" else "no"}
force user = root
# [修复] 禁止跟随共享目录内的符号链接越界访问系统根目录，降低 root 权限运行时的越权风险
follow symlinks = no
wide links = no
"""
        configFile().writeText(config)
    }

    private fun configFile() = File(stateDir, "smb.conf")

    /** 对单引号进行 Shell 安全转义，防止路径或用户名中的单引号破坏命令语法 */
    private fun shell(value: String) = value.replace("'", "'\\\"'\\\"'")

    /** 截取诊断输出末尾最多 12000 个字符，避免日志或异常信息过长 */
    private fun diagnostic(value: String) = value.trim().takeLast(12000).ifBlank { ui(R.string.service_empty) }

    /**
     * 统一上报状态：追加事件日志、持久化到 SharedPreferences，并发送应用内定向广播通知界面
     */
    private fun report(message: String) {
        EventLog.append(this, message)
        getSharedPreferences("settings", MODE_PRIVATE).edit().putString("samba_status", message).apply()
        sendBroadcast(Intent(ACTION_STATUS).setPackage(packageName).putExtra(EXTRA_STATUS, message))
    }

    /**
     * 构建前台服务常驻通知（展示当前运行状态及实时上传/下载速度）
     */
    private fun notification(text: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL)
        } else {
            Notification.Builder(this)
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return builder.setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(ui(R.string.notify_title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        stopped = true
        monitor.shutdownNow()
        stopForeground(STOP_FOREGROUND_REMOVE)
        // [修复] 通过 processLock 与启动流程互斥，避免停止后立即重启时误杀刚启动的新 smbd 进程
        Thread({
            synchronized(processLock) {
                SambaProcesses.kill(this)
            }
        }, "pocketshare-stop").start()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}