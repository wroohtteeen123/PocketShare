package io.pocketshare

import android.content.*
import android.graphics.Bitmap
import android.os.*
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.navigation.NavigationBarView
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.textfield.TextInputLayout
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import java.util.Locale

/**
 * SMB 前台服务的原生 Android 主配置界面
 * 负责共享参数配置、服务启停控制、连接二维码展示、实时网速监控及运行日志查看
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val PICK_DIRECTORY = 42          // 目录选择器的请求码
        private const val SMB_STANDARD_PORT = 445      // 标准 SMB 协议端口（需 Root 权限）
        private const val DEFAULT_NON_ROOT_PORT = 4450 // 非 Root 模式下的默认监听端口
        private const val LEGACY_REDIRECT_PORT = 4450  // 旧版端口转发规则对应的目标端口
    }

    // ==================== 界面控件引用 ====================
    private lateinit var port: EditText
    private lateinit var rootMode: CheckBox
    private lateinit var guestAccess: CheckBox
    private lateinit var allowWrite: CheckBox
    private lateinit var requireEncryption: CheckBox
    private lateinit var directoryCache: com.google.android.material.materialswitch.MaterialSwitch
    private lateinit var ipAddress: TextView
    private lateinit var directory: EditText
    private lateinit var connection: TextView
    private lateinit var status: TextView
    private lateinit var qrCode: ImageView
    private lateinit var logs: TextView
    private lateinit var uploadSpeed: TextView
    private lateinit var downloadSpeed: TextView

    // ==================== 状态缓存与子页面控制器 ====================
    private var lastQrEndpoint: String? = null        // 上次生成二维码对应的 SMB 地址（避免重复生成）
    private var lastQrInk: Int? = null                // 上次生成二维码使用的主题前景色
    private var currentEndpoint: String? = null       // 当前有效的 SMB 连接端点地址
    private var refreshingLogs = false                // 防止重复并发刷新运行日志的标志位
    private var refreshingComponents = false          // 防止重复并发刷新进程状态的标志位
    private var suppressChangeEvents = false          // [修复] 批量重置控件时屏蔽重复的变更回调
    private var presentationKey = ""                  // 当前主题/外观配置指纹，用于判断是否需要重建页面

    private lateinit var appearanceSettings: AppearanceSettings // 外观与权限设置模块
    private lateinit var archivePage: AutoArchivePage           // 自动归档功能子页面
    private lateinit var accountPanel: AccountPanel             // 共享账户管理面板

    private lateinit var preferences: SharedPreferences
    private lateinit var sharePath: String

    // ==================== 实时网速监控相关 ====================
    private val speedHandler = Handler(Looper.getMainLooper())
    private var lastTx = -1L     // 上一次采样时的累计发送字节数
    private var lastRx = -1L     // 上一次采样时的累计接收字节数
    private var lastTime = 0L    // 上一次采样的时间戳（毫秒）

    /** 统一判断当前 Activity 是否已处于退出或销毁状态，避免后台回调更新无效 UI */
    private fun isAlive(): Boolean = !isFinishing && !isDestroyed

    /**
     * 刷新 Samba 各后台组件（如 smbd、nmbd 等）的进程运行状态，并动态生成控制按钮
     */
    private fun refreshComponents() {
        if (refreshingComponents) return
        refreshingComponents = true
        Thread({
            val result = runCatching { SambaProcesses.snapshot(this) }
            runOnUiThread {
                refreshingComponents = false
                // [修复] 同时检查 isFinishing 与 isDestroyed，防止页面关闭瞬间操作视图
                if (!isAlive()) return@runOnUiThread

                val panel = findViewById<LinearLayout>(R.id.component_status)
                panel.removeAllViews()

                // 获取进程快照失败时显示错误提示
                if (result.isFailure) {
                    panel.addView(TextView(this).apply { text = getString(R.string.component_error) })
                    return@runOnUiThread
                }

                // 遍历所有核心组件，展示 PID 列表及“强制停止”按钮
                SambaProcesses.components.forEach { (key, defaultLabel) ->
                    val label = if (resources.configuration.locales[0].language == "zh") {
                        defaultLabel
                    } else {
                        key.substringAfterLast('/')
                    }
                    val pids = result.getOrThrow()[key].orEmpty()

                    // 添加组件名称与运行状态文本
                    panel.addView(TextView(this).apply {
                        text = "$label\n" + if (pids.isEmpty()) {
                            getString(R.string.not_running)
                        } else {
                            getString(R.string.component_running, pids.joinToString())
                        }
                        setPadding(0, 16, 0, 0)
                    })

                    // 添加强制结束该组件的按钮
                    panel.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                        text = getString(R.string.force_component, label)
                        isEnabled = pids.isNotEmpty()
                        SmoothCorners.apply(this)
                        setOnClickListener {
                            SmoothAlertDialogBuilder(this@MainActivity)
                                .setTitle(getString(R.string.force_stop_title))
                                .setMessage(getString(R.string.force_message, label))
                                .setNegativeButton(getString(R.string.cancel), null)
                                .setPositiveButton(getString(R.string.force_stop)) { _, _ ->
                                    isEnabled = false
                                    // 若停止的是主服务进程 smbd，同步停止前台 Service
                                    if (key == "bin/smbd") {
                                        stopService(Intent(this@MainActivity, SmbService::class.java))
                                    }
                                    Thread({
                                        val killed = SambaProcesses.kill(this@MainActivity, key)
                                        EventLog.append(
                                            this@MainActivity,
                                            if (killed.succeeded) getString(R.string.kill_requested, label)
                                            else getString(R.string.kill_failed, label, killed.output)
                                        )
                                        runOnUiThread {
                                            if (isAlive()) {
                                                refreshComponents()
                                                logs.text = EventLog.read(this@MainActivity)
                                            }
                                        }
                                    }, "pocketshare-kill").start()
                                }.show()
                        }
                    })
                }
            }
        }, "pocketshare-components").start()
    }

    /**
     * 刷新事件日志与 Samba 底层诊断日志（通过 Root 读取最新的 smbd-*.log 末尾 160 行）
     */
    private fun refreshRuntimeLog() {
        refreshComponents()
        if (refreshingLogs) return
        refreshingLogs = true

        findViewById<View>(R.id.refresh_logs).isEnabled = false
        findViewById<TextView>(R.id.log_refresh_status).text = getString(R.string.reading_logs)
        logs.text = EventLog.read(this)

        Thread({
            val result = runCatching {
                // 查找修改/名称最新的 smbd-*.log 文件
                val latest = File(filesDir, "samba/log").listFiles()
                    ?.filter { it.name.startsWith("smbd-") && it.extension == "log" }
                    ?.maxByOrNull { it.name }

                if (latest == null) {
                    getString(R.string.no_diagnostics)
                } else {
                    val escapedPath = latest.absolutePath.replace("'", "'\\\"'\\\"'")
                    val output = RootAccess.execute("tail -n 160 '$escapedPath'")
                    if (!output.succeeded) error(getString(R.string.root_retry))
                    output.output.ifBlank { getString(R.string.empty_diagnostics) }
                }
            }
            runOnUiThread {
                refreshingLogs = false
                if (isAlive()) {
                    findViewById<View>(R.id.refresh_logs).isEnabled = true
                    findViewById<TextView>(R.id.runtime_logs).text =
                        result.getOrElse { getString(R.string.read_log_error) }
                    val time = java.text.SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(java.util.Date())
                    findViewById<TextView>(R.id.log_refresh_status).text =
                        if (result.isSuccess) getString(R.string.updated_at, time)
                        else getString(R.string.log_refresh_error)
                }
            }
        }, "pocketshare-log-reader").start()
    }

    /**
     * 初始化可折叠卡片区域，并将展开/收起状态持久化到 SharedPreferences
     */
    private fun setupCollapsibleSection(
        buttonId: Int,
        contentId: Int,
        title: String,
        key: String,
        defaultExpanded: Boolean,
        preferencePrefix: String = "logs"
    ) {
        val button = findViewById<MaterialButton>(buttonId)
        val content = findViewById<View>(contentId)
        var expanded = preferences.getBoolean("${preferencePrefix}_expanded_$key", defaultExpanded)

        fun render() {
            content.visibility = if (expanded) View.VISIBLE else View.GONE
            button.text = title
            button.setIconResource(if (expanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more)
            // 更新无障碍朗读描述与状态
            button.contentDescription = "$title，${if (expanded) getString(R.string.collapse) else getString(R.string.expand)}"
            ViewCompat.setStateDescription(button, if (expanded) getString(R.string.expanded) else getString(R.string.collapsed))
        }

        render()
        button.setOnClickListener {
            expanded = !expanded
            preferences.edit().putBoolean("${preferencePrefix}_expanded_$key", expanded).apply()
            render()
        }
    }

    /**
     * 复制文本到系统剪贴板（Android 13 及以上系统自带复制气泡提示，低版本弹出 Toast）
     */
    private fun copyText(label: String, value: String) {
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(label, value))
        if (Build.VERSION.SDK_INT < 33) {
            Toast.makeText(this, getString(R.string.copied, label), Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 定时网速采样任务：同时触发自动归档页面刷新，并计算上传/下载速率
     */
    private val speedTick = object : Runnable {
        override fun run() {
            if (::archivePage.isInitialized) archivePage.refresh()
            val tx = android.net.TrafficStats.getTotalTxBytes()
            val rx = android.net.TrafficStats.getTotalRxBytes()
            val now = SystemClock.elapsedRealtime()

            uploadSpeed.text = formatSpeed(tx, lastTx, now - lastTime)
            downloadSpeed.text = formatSpeed(rx, lastRx, now - lastTime)

            lastTx = tx
            lastRx = rx
            lastTime = now
            speedHandler.postDelayed(this, SpeedSettings.interval(this@MainActivity))
        }
    }

    /**
     * 接收来自 SmbService 前台服务的运行状态广播
     */
    private val sambaStatus = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val message = intent.getStringExtra(SmbService.EXTRA_STATUS) ?: ""
            status.text = message
            // [修复] 同步将最新广播状态持久化，避免主题切换/页面重建后状态回退
            preferences.edit().putString("samba_status", message).apply()
            logs.text = EventLog.read(context)
        }
    }

    override fun onCreate(state: Bundle?) {
        preferences = getSharedPreferences("settings", MODE_PRIVATE)
        super.onCreate(state)

        // 应用自定义主题并记录主题指纹
        PocketTheme.apply(this)
        presentationKey = PocketTheme.key(this)
        setContentView(R.layout.activity_main)
        PocketTheme.systemBars(this, findViewById(R.id.open_help))

        // 初始化日志页与设置页的各个可折叠面板
        setupCollapsibleSection(R.id.toggle_components, R.id.components_content, getString(R.string.components_title), "components", false)
        setupCollapsibleSection(R.id.toggle_records, R.id.records_content, getString(R.string.records_title), "records", false)
        setupCollapsibleSection(R.id.toggle_events, R.id.events_content, getString(R.string.events_title), "events", true)
        setupCollapsibleSection(R.id.toggle_diagnostics, R.id.diagnostics_content, getString(R.string.diagnostics_title), "diagnostics", false)
        setupCollapsibleSection(R.id.toggle_settings_directory, R.id.settings_directory_content, getString(R.string.directory_title), "directory", false, "settings")
        setupCollapsibleSection(R.id.toggle_settings_network, R.id.settings_network_content, getString(R.string.network_title), "network", false, "settings")
        setupCollapsibleSection(R.id.toggle_settings_access, R.id.settings_access_content, getString(R.string.access_title), "access", false, "settings")
        setupCollapsibleSection(R.id.toggle_settings_permissions, R.id.settings_permissions_content, getString(R.string.permissions_title), "permissions", false, "settings")

        findViewById<View>(R.id.refresh_components).setOnClickListener { refreshComponents() }

        // Android 13+ 动态申请通知权限（用于前台服务常驻通知）
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 73)
        }

        // 绑定页面控件
        port = findViewById(R.id.port)
        rootMode = findViewById(R.id.root_mode)
        guestAccess = findViewById(R.id.guest_access)
        allowWrite = findViewById(R.id.allow_write)
        ipAddress = findViewById(R.id.ip_address)
        directory = findViewById(R.id.share_directory)
        connection = findViewById(R.id.connection)
        status = findViewById(R.id.status)
        qrCode = findViewById(R.id.qr_code)
        logs = findViewById(R.id.logs)
        uploadSpeed = findViewById(R.id.upload_speed)
        downloadSpeed = findViewById(R.id.download_speed)
        requireEncryption = findViewById(R.id.require_encryption)
        directoryCache = findViewById(R.id.directory_cache)

        // 目录缓存开关监听（即时保存）
        directoryCache.isChecked = preferences.getBoolean("directory_cache", false)
        directoryCache.setOnCheckedChangeListener { _, checked ->
            preferences.edit().putBoolean("directory_cache", checked).apply()
            if (!suppressChangeEvents) {
                feedback(getString(R.string.directory_cache_hint))
            }
        }

        // 从 SharedPreferences 恢复上次保存的配置
        sharePath = preferences.getString("share_path", defaultSharePath()) ?: defaultSharePath()
        port.setText(preferences.getInt("port", DEFAULT_NON_ROOT_PORT).toString())
        rootMode.isChecked = preferences.getBoolean("root_mode", false)
        guestAccess.isChecked = preferences.getBoolean("guest_access", true)
        allowWrite.isChecked = preferences.getBoolean("allow_write", true)
        status.text = preferences.getString("samba_status", getString(R.string.root_required))
        // 加密传输与访客模式互斥
        requireEncryption.isChecked = preferences.getBoolean("require_encryption", false) && !guestAccess.isChecked

        directory.setText(sharePath)
        directory.doAfterTextChanged {
            sharePath = it.toString()
            findViewById<TextInputLayout>(R.id.directory_input).error = null
            if (!suppressChangeEvents) {
                feedback(getString(R.string.settings_changed))
            }
        }

        // 底部导航栏切换逻辑
        findViewById<NavigationBarView>(R.id.navigation).setOnItemSelectedListener { item ->
            // 切换到主页或日志页前，先校验并保存设置；若设置不合法则阻止切换
            if (item.itemId != R.id.nav_settings && item.itemId != R.id.nav_archive && !saveSettings()) {
                return@setOnItemSelectedListener false
            }
            if (::archivePage.isInitialized) archivePage.save()
            refreshConnection()

            val selected = item.itemId
            findViewById<View>(R.id.home_page).visibility = if (selected == R.id.nav_home) View.VISIBLE else View.GONE
            findViewById<View>(R.id.settings_page).visibility = if (selected == R.id.nav_settings) View.VISIBLE else View.GONE
            findViewById<View>(R.id.logs_page).visibility = if (selected == R.id.nav_logs) View.VISIBLE else View.GONE
            findViewById<View>(R.id.archive_page).visibility = if (selected == R.id.nav_archive) View.VISIBLE else View.GONE

            logs.text = EventLog.read(this)
            if (selected == R.id.nav_logs) refreshRuntimeLog()
            true
        }

        // 绑定主界面及设置页按钮事件
        findViewById<View>(R.id.clear_logs).setOnClickListener {
            EventLog.clear(this)
            logs.text = EventLog.read(this)
            Toast.makeText(this, getString(R.string.events_cleared), Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.select_directory).setOnClickListener { selectDirectory() }
        findViewById<View>(R.id.start).setOnClickListener { startSharing() }
        findViewById<View>(R.id.stop).setOnClickListener { stopSharing() }
        findViewById<View>(R.id.copy_connection).setOnClickListener {
            refreshConnection()
            currentEndpoint?.let { copyText(getString(R.string.endpoint_label), it) }
        }
        findViewById<View>(R.id.refresh_logs).setOnClickListener { refreshRuntimeLog() }
        findViewById<View>(R.id.copy_logs).setOnClickListener {
            copyText(
                getString(R.string.nav_logs),
                "${getString(R.string.events_title)}\n${logs.text}\n\n${getString(R.string.diagnostics_title)}\n${findViewById<TextView>(R.id.runtime_logs).text}"
            )
        }
        findViewById<View>(R.id.save_settings).setOnClickListener {
            if (saveSettings()) {
                refreshConnection()
                feedback(getString(R.string.settings_saved))
            }
        }
        findViewById<View>(R.id.default_directory).setOnClickListener {
            sharePath = defaultSharePath()
            directory.setText(sharePath)
            preferences.edit().putString("share_path", sharePath).apply()
            refreshConnection()
            feedback(getString(R.string.default_selected))
        }
        findViewById<View>(R.id.reset_settings).setOnClickListener {
            SmoothAlertDialogBuilder(this)
                .setTitle(getString(R.string.reset_title))
                .setMessage(getString(R.string.reset_message))
                .setNegativeButton(getString(R.string.cancel), null)
                .setPositiveButton(getString(R.string.reset_confirm)) { _, _ ->
                    // [修复] 重置期间屏蔽中间监听器回调，避免连续触发 6 次二维码重绘与状态刷新
                    suppressChangeEvents = true
                    try {
                        port.setText(DEFAULT_NON_ROOT_PORT.toString())
                        rootMode.isChecked = false
                        requireEncryption.isChecked = false
                        directoryCache.isChecked = false
                        guestAccess.isChecked = true
                        allowWrite.isChecked = true
                        sharePath = defaultSharePath()
                        directory.setText(sharePath)
                    } finally {
                        suppressChangeEvents = false
                    }
                    saveSettings()
                    updateSettingControls()
                    refreshConnection()
                    feedback(getString(R.string.reset_done))
                }.show()
        }

        // 注册配置变更监听器
        rootMode.setOnCheckedChangeListener { _, _ -> settingsChanged() }
        guestAccess.setOnCheckedChangeListener { _, _ -> settingsChanged() }
        allowWrite.setOnCheckedChangeListener { _, _ -> settingsChanged() }
        port.doAfterTextChanged { settingsChanged() }

        updateSettingControls()
        refreshConnection()

        // 初始化子模块（账户面板、外观设置、网速间隔、自动归档页）
        accountPanel = AccountPanel(this) { updateSettingControls() }.also { it.bind() }
        appearanceSettings = AppearanceSettings(this, ::saveSettings).also { it.bind() }
        setupSpeedControl()
        archivePage = AutoArchivePage(this).also { it.bind() }

        // 若通过外部 Intent 指定跳转到归档页，则切换底部导航栏
        if (intent.getBooleanExtra("archive_page", false)) {
            findViewById<NavigationBarView>(R.id.navigation).selectedItemId = R.id.nav_archive
        }

        requireEncryption.setOnCheckedChangeListener { _, _ -> settingsChanged() }

        // 恢复异常销毁/重建前选中的页面 Tab
        if (state != null) {
            findViewById<NavigationBarView>(R.id.navigation).selectedItemId = state.getInt("selected_page", R.id.nav_home)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("selected_page", findViewById<NavigationBarView>(R.id.navigation).selectedItemId)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        // 若主题或语言发生变化则重建 Activity 以应用新样式
        if (presentationKey != PocketTheme.key(this)) {
            recreate()
            return
        }
        if (::appearanceSettings.isInitialized) appearanceSettings.refreshPermissions()
        if (::accountPanel.isInitialized) {
            accountPanel.refresh()
            updateSettingControls()
        }
    }

    /**
     * 配置实时网速刷新间隔的选择弹窗
     */
    private fun setupSpeedControl() {
        val button = findViewById<MaterialButton>(R.id.choose_speed_interval)
        fun refresh() {
            button.text = getString(R.string.speed_interval_value, SpeedSettings.interval(this) / 1000)
            findViewById<TextView>(R.id.speed_caption).text = SpeedSettings.caption(this)
        }
        refresh()
        button.setOnClickListener {
            val choices = SpeedSettings.intervals.map { getString(R.string.speed_interval_value, it / 1000) }.toTypedArray()
            SmoothAlertDialogBuilder(this)
                .setTitle(R.string.speed_settings_title)
                .setSingleChoiceItems(choices, SpeedSettings.intervals.indexOf(SpeedSettings.interval(this))) { dialog, selected ->
                    preferences.edit().putLong(SpeedSettings.KEY, SpeedSettings.intervals[selected]).apply()
                    refresh()
                    speedHandler.removeCallbacks(speedTick)
                    speedHandler.post(speedTick)
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    override fun onStart() {
        super.onStart()
        refreshConnection()
        logs.text = EventLog.read(this)
        lastTx = -1
        lastRx = -1
        speedHandler.post(speedTick)
        ContextCompat.registerReceiver(
            this,
            sambaStatus,
            IntentFilter(SmbService.ACTION_STATUS),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStop() {
        speedHandler.removeCallbacks(speedTick)
        saveSettings()
        if (::archivePage.isInitialized) archivePage.save()
        unregisterReceiver(sambaStatus)
        super.onStop()
    }

    /**
     * 更新设置页底部的状态提示文案
     */
    private fun feedback(message: String) {
        findViewById<TextView>(R.id.settings_feedback).text = message
    }

    /**
     * 配置项发生修改时的统一回调：更新控件联动禁用状态、提示未保存、刷新连接预览
     */
    private fun settingsChanged() {
        if (suppressChangeEvents) return
        updateSettingControls()
        feedback(getString(R.string.settings_changed))
        refreshConnection()
    }

    /**
     * 处理各设置项之间的互斥与依赖关系（如访客模式与强制加密互斥、Root 模式禁用端口输入等）
     */
    private fun updateSettingControls() {
        requireEncryption.isEnabled = !guestAccess.isChecked
        guestAccess.isEnabled = !requireEncryption.isChecked
        findViewById<TextInputLayout>(R.id.port_input).isEnabled = !rootMode.isChecked
        allowWrite.isEnabled = guestAccess.isChecked
        if (rootMode.isChecked) findViewById<TextInputLayout>(R.id.port_input).error = null
        findViewById<TextView>(R.id.access_summary).text = getString(R.string.accounts_access_hint)
    }

    /**
     * 校验当前表单中的所有配置项是否合法
     * @param requirePassword 启动服务时为 true，非访客模式下必须至少存在一个已启用的账户
     */
    private fun validateSettings(requirePassword: Boolean = false): Boolean {
        // 1. 校验共享目录路径
        val validDirectory = DirectoryPath.isValid(directory.text.toString())
        findViewById<TextInputLayout>(R.id.directory_input).error =
            if (validDirectory) null else getString(R.string.directory_path_invalid)
        if (!validDirectory) {
            feedback(getString(R.string.invalid_settings))
            return false
        }
        sharePath = directory.text.toString()

        // 2. 校验加密与访客冲突
        if (requireEncryption.isChecked && guestAccess.isChecked) {
            feedback(getString(R.string.encryption_invalid))
            return false
        }

        // 3. 校验端口范围（非 Root 模式需在 1024..65535 之间）以及账户可用性
        val validPort = rootMode.isChecked || port.text.toString().toIntOrNull() in 1024..65535
        val validUser = !requirePassword || guestAccess.isChecked ||
            runCatching { ShareAccounts(this).load().any { it.enabled } }.getOrDefault(false)

        findViewById<TextInputLayout>(R.id.port_input).error = if (validPort) null else getString(R.string.invalid_port)
        if (!validUser) {
            feedback(getString(R.string.accounts_required))
        } else if (!validPort) {
            feedback(getString(R.string.invalid_settings))
        }
        return validPort && validUser
    }

    /**
     * 校验并将配置持久化到 SharedPreferences
     */
    private fun saveSettings(): Boolean {
        if (!validateSettings()) return false
        val value = port.text.toString().toIntOrNull()?.takeIf { it in 1024..65535 }
            ?: preferences.getInt("port", DEFAULT_NON_ROOT_PORT)
        preferences.edit()
            .putInt("port", value)
            .putBoolean("root_mode", rootMode.isChecked)
            .putBoolean("guest_access", guestAccess.isChecked)
            .putBoolean("allow_write", allowWrite.isChecked)
            .putBoolean("require_encryption", requireEncryption.isChecked)
            .putString("share_path", sharePath)
            .apply()
        return true
    }

    /**
     * 更新服务状态显示、持久化状态并追加到事件日志
     */
    private fun showStatus(message: String) {
        status.text = message
        preferences.edit().putString("samba_status", message).apply()
        EventLog.append(this, message)
        logs.text = EventLog.read(this)
    }

    /**
     * 打开自定义目录选择页面
     */
    private fun selectDirectory() {
        startActivityForResult(Intent(this, DirectoryPickerActivity::class.java), PICK_DIRECTORY)
    }

    @Deprecated("Deprecated in Android API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        // 处理自动归档页面的源目录/输出目录选择结果
        if (requestCode in listOf(AutoArchivePage.PICK_SOURCE, AutoArchivePage.PICK_OUTPUT)) {
            if (resultCode == RESULT_OK) {
                data?.getStringExtra(DirectoryPickerActivity.EXTRA_PATH)?.let { archivePage.result(requestCode, it) }
            }
            return
        }
        // 处理主共享目录选择结果
        if (requestCode != PICK_DIRECTORY || resultCode != RESULT_OK) return
        val selected = data?.getStringExtra(DirectoryPickerActivity.EXTRA_PATH)?.takeIf(StorageDirectories::accepts) ?: return
        sharePath = selected
        directory.setText(selected)
        preferences.edit().putString("share_path", sharePath).apply()
        refreshConnection()
        feedback(getString(R.string.directory_path_saved))
    }

    /**
     * 校验配置、异步检查 Root 权限并启动 SmbService 前台服务
     */
    private fun startSharing() {
        if (!validateSettings(requirePassword = true)) {
            findViewById<NavigationBarView>(R.id.navigation).selectedItemId = R.id.nav_settings
            showStatus(getString(R.string.fix_settings))
            return
        }
        // [修复] 复用 saveSettings() 完整保存所有配置（修复此前漏存 require_encryption 和 share_path 的问题）
        saveSettings()

        val selectedPort = readPort()
        val guest = guestAccess.isChecked
        val useRoot = rootMode.isChecked
        val encrypted = requireEncryption.isChecked
        val writable = allowWrite.isChecked
        val targetPath = sharePath

        val startButton = findViewById<View>(R.id.start)
        startButton.isEnabled = false

        // [修复] 将 Root 授权检测与端口规则清理移至后台线程，避免等待授权弹窗时阻塞主线程触发 ANR
        Thread({
            val hasRoot = RootAccess.isAvailable()
            if (!hasRoot) {
                runOnUiThread {
                    if (isAlive()) {
                        startButton.isEnabled = true
                        showStatus(getString(R.string.root_authorize))
                    }
                }
                return@Thread
            }

            // Root 模式下监听标准 445 端口并清理旧端口转发；非 Root 模式使用自定义端口
            val listenerPort = if (useRoot) {
                RootAccess.disableStandardPort(LEGACY_REDIRECT_PORT)
                SMB_STANDARD_PORT
            } else {
                selectedPort
            }

            runOnUiThread {
                if (!isAlive()) return@runOnUiThread
                startButton.isEnabled = true
                val intent = Intent(this, SmbService::class.java)
                    .putExtra(SmbService.EXTRA_REQUIRE_ENCRYPTION, encrypted)
                    .putExtra(SmbService.EXTRA_PORT, listenerPort)
                    .putExtra(SmbService.EXTRA_SHARE_PATH, targetPath)
                    .putExtra(SmbService.EXTRA_ALLOW_GUEST, guest)
                    .putExtra(SmbService.EXTRA_ALLOW_WRITE, writable)

                startForegroundService(intent)
                refreshConnection()
                showStatus(getString(R.string.starting))
            }
        }, "pocketshare-start").start()
    }

    /**
     * 停止 SMB 前台服务并在后台线程清理遗留端口重定向规则
     */
    private fun stopSharing() {
        stopService(Intent(this, SmbService::class.java))
        // [修复] 端口转发规则清理涉及 Root shell 执行，移入后台线程防止主线程卡顿
        Thread({ RootAccess.disableStandardPort(LEGACY_REDIRECT_PORT) }, "pocketshare-stop-port").start()
        showStatus(getString(R.string.stopped))
    }

    /**
     * 刷新本机局域网 IP、SMB 连接地址文本及二维码图像
     */
    private fun refreshConnection() {
        val ip = localIp()
        val validPort = rootMode.isChecked || port.text.toString().toIntOrNull() in 1024..65535
        val endpoint = "smb://$ip" + (if (rootMode.isChecked) "" else ":${readPort()}") + "/Share"
        val available = ip != getString(R.string.no_wifi) && validPort

        val label = when {
            available -> getString(R.string.endpoint_value, endpoint)
            !validPort -> getString(R.string.endpoint_invalid)
            else -> getString(R.string.endpoint_offline)
        }

        ipAddress.text = getString(R.string.local_ip, ip)
        currentEndpoint = if (available) endpoint else null
        findViewById<View>(R.id.copy_connection).isEnabled = available
        connection.text = if (available) endpoint else label
        findViewById<TextView>(R.id.settings_endpoint).text = label

        // 仅当连接可用且地址或主题颜色发生变化时重新生成二维码；离线时释放位图内存
        qrCode.visibility = if (available) View.VISIBLE else View.GONE
        if (!available) {
            qrCode.setImageBitmap(null)
            lastQrEndpoint = null
            lastQrInk = null
        } else {
            val qrInk = MaterialColors.getColor(qrCode, com.google.android.material.R.attr.colorPrimary)
            if (endpoint != lastQrEndpoint || qrInk != lastQrInk) {
                val bitmap = createQr(endpoint, qrInk)
                qrCode.setImageBitmap(bitmap)
                if (bitmap != null) {
                    lastQrEndpoint = endpoint
                    lastQrInk = qrInk
                }
            }
        }
    }

    /** 读取用户输入的端口号，解析失败时回退到默认端口 */
    private fun readPort() = port.text.toString().toIntOrNull() ?: DEFAULT_NON_ROOT_PORT

    /** 获取应用外部私有目录下的默认 share 文件夹路径 */
    private fun defaultSharePath() = File(getExternalFilesDir(null), "share").absolutePath

    /**
     * [修复] 仅匹配 Wi-Fi (wlan)、个人热点 (ap/swlan/softap)、有线网卡 (eth) 及 USB 共享 (rndis/usb/ncm)，
     * 避免断开 Wi-Fi 时回退匹配到蜂窝移动网络 (rmnet) 或 VPN 虚拟网卡
     */
    private fun localIp(): String = try {
        val allowedPrefixes = listOf("wlan", "ap", "swlan", "softap", "eth", "rndis", "usb", "ncm")
        val selected = Collections.list(NetworkInterface.getNetworkInterfaces())
            .asSequence()
            .filter { it.isUp && !it.isLoopback }
            .filter { iface ->
                val name = iface.name.lowercase(Locale.ROOT)
                allowedPrefixes.any { prefix -> name.startsWith(prefix) }
            }
            .flatMap { Collections.list(it.inetAddresses).asSequence() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress }
            ?.hostAddress

        selected ?: getString(R.string.no_wifi)
    } catch (_: Exception) {
        getString(R.string.no_wifi)
    }

    /**
     * 生成指定前景色与透明背景的 SMB 连接二维码位图
     */
    private fun createQr(value: String, ink: Int): Bitmap? = try {
        // 在调用处解析主题颜色，保持二维码静默区（quiet zone）透明
        Bitmap.createBitmap(QrPixels.encode(value, ink), QrPixels.SIZE, QrPixels.SIZE, Bitmap.Config.ARGB_8888)
    } catch (_: Exception) {
        null
    }

    /**
     * 根据前后两次采样字节差与时间差，格式化输出实时传输速率（B/s、KB/s、MB/s、GB/s）
     */
    private fun formatSpeed(current: Long, previous: Long, elapsed: Long): String {
        if (current < 0 || previous < 0 || current < previous || elapsed <= 0) return "—"
        var value = (current - previous) * 1000.0 / elapsed
        var unit = "B/s"
        if (value >= 1024) {
            value /= 1024
            unit = "KB/s"
        }
        if (value >= 1024) {
            value /= 1024
            unit = "MB/s"
        }
        // [修复] 增加 GB/s 单位进位，适配高速局域网传输场景
        if (value >= 1024) {
            value /= 1024
            unit = "GB/s"
        }
        return String.format(Locale.getDefault(), "%.1f %s", value, unit)
    }
}