package io.pocketshare

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import java.io.File

/**
 * 自动归档功能子页面控制器
 * 负责管理监控源目录、归档输出目录、压缩格式/等级配置，以及启停后台自动归档监控服务
 */
class AutoArchivePage(private val activity: AppCompatActivity) {

    companion object {
        const val PICK_SOURCE = 51                      // 选择源目录的 Activity 请求码
        const val PICK_OUTPUT = 52                      // 选择输出目录的 Activity 请求码
        private const val REQUEST_STORAGE_PERM = 74     // Android 9 及以下动态申请存储权限的请求码
    }

    // [修复] 使用 Context.MODE_PRIVATE 替代魔法数字 0，提高可读性
    private val prefs = activity.getSharedPreferences(AutoArchiveService.PREFS, Context.MODE_PRIVATE)

    // 服务运行时需要统一禁用的配置控件集合
    private val controls = mutableListOf<View>()

    // ==================== 界面控件引用 ====================
    private lateinit var source: EditText
    private lateinit var output: EditText
    private lateinit var existing: CheckBox
    private lateinit var monitoring: MaterialSwitch
    private lateinit var status: TextView
    private lateinit var log: TextView

    // ==================== 状态与缓存字段 ====================
    private var formatIndex = 0                 // 当前选中的压缩格式索引
    private var levelIndex = 1                  // 当前选中的压缩等级索引（对应 [1, 3, 6]）
    private var updatingSwitch = false          // 代码同步开关状态时屏蔽用户点击监听的标志位
    private var startingUntil = 0L              // 服务启动过渡期截止时间戳（避免刚点击启动时开关回弹）
    private var logExpanded = false             // 归档日志折叠面板当前的展开状态

    // [修复] 缓存上次渲染的 UI 内容，避免每秒定时刷新时重复重绘导致日志文本无法选中/滚动跳动
    private var lastControlsEnabled: Boolean? = null
    private var lastSwitchChecked: Boolean? = null
    private var lastStatusText: String? = null
    private var lastLogText: String? = null

    // [修复] 复用延迟刷新任务引用，便于在下次操作前取消未执行的旧延时任务
    private val delayedRefresh = Runnable { refresh() }

    /** 快捷获取字符串资源 */
    private fun text(id: Int) = activity.getString(id)

    /** 判断宿主 Activity 是否仍处于有效生命周期内 */
    private fun isActivityAlive(): Boolean = !activity.isFinishing && !activity.isDestroyed

    /**
     * 绑定页面视图、恢复历史配置并注册交互事件监听器
     */
    fun bind() {
        // [修复] 防止重复调用 bind() 时 controls 列表累积重复视图引用
        controls.clear()

        source = activity.findViewById(R.id.archive_source_path)
        output = activity.findViewById(R.id.archive_output_path)
        source.setText(prefs.getString("source", ""))
        output.setText(prefs.getString("destination", ""))

        // 路径输入框失去焦点时自动保存当前输入
        listOf(source, output).forEach { field ->
            field.setOnFocusChangeListener { _, focused -> if (!focused) save() }
        }

        // 绑定“选择源目录”和“选择输出目录”按钮（结果回调至 MainActivity.onActivityResult）
        listOf(R.id.archive_pick_source to PICK_SOURCE, R.id.archive_pick_output to PICK_OUTPUT).forEach { (id, request) ->
            activity.findViewById<View>(id).setOnClickListener {
                save()
                activity.startActivityForResult(Intent(activity, DirectoryPickerActivity::class.java), request)
            }
        }

        val formats = arrayOf("ZIP · Deflate", "TAR.XZ · LZMA2", "TAR.GZ · Gzip")
        val levels = arrayOf(text(R.string.archive_fast), text(R.string.archive_balanced), text(R.string.archive_small))

        // [修复] 增加 coerceIn 上限保护，防止枚举项变化时下标越界
        formatIndex = AutoArchiveEngine.Format.entries
            .indexOfFirst { it.name == prefs.getString("format", "ZIP") }
            .coerceIn(0, formats.lastIndex)
        levelIndex = listOf(1, 3, 6)
            .indexOf(prefs.getInt("level", 3))
            .coerceIn(0, levels.lastIndex)

        /** 封装单选弹窗按钮逻辑（服务运行期间禁止修改配置） */
        fun choice(id: Int, title: Int, choices: Array<String>, index: () -> Int, update: (Int) -> Unit) {
            val button = activity.findViewById<MaterialButton>(id)
            button.text = choices[index()]
            button.setOnClickListener {
                SmoothAlertDialogBuilder(activity)
                    .setTitle(title)
                    .setSingleChoiceItems(choices, index()) { dialog, selected ->
                        if (!AutoArchiveService.running) {
                            update(selected)
                            button.text = choices[selected]
                            save()
                        }
                        dialog.dismiss()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
        }

        choice(R.id.archive_format_choice, R.string.archive_format, formats, { formatIndex }) { formatIndex = it }
        choice(R.id.archive_level_choice, R.string.archive_level, levels, { levelIndex }) { levelIndex = it }

        // “启动时归档现有文件”复选框
        existing = activity.findViewById(R.id.archive_existing)
        existing.isChecked = prefs.getBoolean("existing", false)
        existing.setOnCheckedChangeListener { _, _ -> save() }

        // 收集所有在服务运行期间需要锁定的输入控件与按钮
        controls.addAll(listOf(source, output, existing))
        listOf(
            R.id.archive_pick_source,
            R.id.archive_pick_output,
            R.id.archive_format_choice,
            R.id.archive_level_choice
        ).forEach { controls.add(activity.findViewById(it)) }

        status = activity.findViewById(R.id.archive_status)
        log = activity.findViewById(R.id.archive_log)

        // 初始化日志区域折叠/展开按钮
        val logToggle = activity.findViewById<MaterialButton>(R.id.archive_toggle_log)
        logExpanded = prefs.getBoolean("log_expanded", false)
        fun renderLog() {
            log.visibility = if (logExpanded) View.VISIBLE else View.GONE
            logToggle.setIconResource(if (logExpanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more)
            ViewCompat.setStateDescription(logToggle, text(if (logExpanded) R.string.expanded else R.string.collapsed))
            // [修复] 展开日志面板时立即同步最新日志内容
            if (logExpanded) {
                lastLogText = null
                refresh()
            }
        }
        renderLog()
        logToggle.setOnClickListener {
            logExpanded = !logExpanded
            prefs.edit().putBoolean("log_expanded", logExpanded).apply()
            renderLog()
        }

        // 绑定“后台自动归档监控”主开关
        monitoring = activity.findViewById<MaterialSwitch>(R.id.archive_monitor).also { toggle ->
            toggle.setOnCheckedChangeListener { _, checked ->
                if (updatingSwitch) return@setOnCheckedChangeListener
                // [修复] 每次切换状态前取消尚未执行的旧延时刷新回调，避免状态互相覆盖
                toggle.removeCallbacks(delayedRefresh)

                // 1. 用户关闭监控开关：停止后台归档服务
                if (!checked) {
                    startingUntil = 0
                    activity.stopService(Intent(activity, AutoArchiveService::class.java))
                    toggle.postDelayed(delayedRefresh, 300)
                    return@setOnCheckedChangeListener
                }

                // 2. 用户开启监控开关：先保存配置并校验路径合法性
                save()
                val validationError = validatePaths()
                if (validationError != null) {
                    refresh()
                    Toast.makeText(activity, activity.getString(R.string.archive_failed, validationError), Toast.LENGTH_LONG).show()
                    return@setOnCheckedChangeListener
                }

                // 3. 校验所有文件访问权限（Android 11+ 需要 MANAGE_EXTERNAL_STORAGE，低版本需要运行时存储权限）
                if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
                    refresh()
                    Toast.makeText(activity, R.string.archive_permission, Toast.LENGTH_LONG).show()
                    openAllFilesAccessSettings()
                } else if (Build.VERSION.SDK_INT < 30 &&
                    activity.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
                ) {
                    refresh()
                    activity.requestPermissions(
                        arrayOf(
                            android.Manifest.permission.READ_EXTERNAL_STORAGE,
                            android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                        ),
                        REQUEST_STORAGE_PERM
                    )
                } else {
                    // 4. 权限与路径均合法，启动前台监控服务并设置 2 秒启动过渡窗口
                    startingUntil = SystemClock.elapsedRealtime() + 2000
                    try {
                        activity.startForegroundService(Intent(activity, AutoArchiveService::class.java))
                    } catch (error: Exception) {
                        startingUntil = 0
                        Toast.makeText(
                            activity,
                            activity.getString(R.string.archive_failed, error.message ?: error.javaClass.simpleName),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    refresh()
                    toggle.postDelayed(delayedRefresh, 2200)
                }
            }
        }

        refresh()
    }

    /**
     * [修复] 校验源目录与输出目录的合法性，防止相对路径、敏感路径或输出目录嵌套在源目录内引发无限循环归档
     * @return 校验通过返回 null；失败返回具体错误原因描述
     */
    private fun validatePaths(): String? {
        val srcPath = source.text.toString().trim()
        val dstPath = output.text.toString().trim()
        if (!DirectoryPath.isValid(srcPath) || !DirectoryPath.isValid(dstPath)) {
            return text(R.string.directory_path_invalid)
        }

        val srcCanonical = runCatching { File(srcPath).canonicalPath }.getOrDefault(srcPath)
        val dstCanonical = runCatching { File(dstPath).canonicalPath }.getOrDefault(dstPath)

        if (srcCanonical == dstCanonical || dstCanonical.startsWith(srcCanonical + File.separator)) {
            return text(R.string.directory_path_invalid)
        }
        return null
    }

    /**
     * [修复] 安全跳转到系统“所有文件访问权限”设置页（若部分定制 ROM 不支持则回退到应用信息页）
     */
    private fun openAllFilesAccessSettings() {
        val packageUri = Uri.parse("package:${activity.packageName}")
        val manageIntent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, packageUri)
        runCatching {
            activity.startActivity(manageIntent)
        }.onFailure {
            runCatching {
                activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri))
            }
        }
    }

    /**
     * 将当前页面配置持久化到 SharedPreferences（服务运行期间跳过写入以保持配置一致性）
     */
    fun save() {
        if (!::existing.isInitialized || AutoArchiveService.running) return
        prefs.edit()
            .putString("source", source.text.toString().trim())
            .putString("destination", output.text.toString().trim())
            .putString("format", AutoArchiveEngine.Format.entries[formatIndex].name)
            .putInt("level", listOf(1, 3, 6)[levelIndex])
            .putBoolean("existing", existing.isChecked)
            .apply()
    }

    /**
     * 接收目录选择器返回的目录路径并保存
     */
    fun result(request: Int, path: String) {
        (if (request == PICK_SOURCE) source else output).setText(path)
        save()
    }

    /**
     * 同步刷新服务运行状态、开关状态及归档日志显示
     * （由 MainActivity 定时器每秒调用，内部已做脏值比对以避免无效重绘）
     */
    fun refresh() {
        // [修复] 防止延迟任务在 Activity 销毁后触发空指针或内存泄漏
        if (!isActivityAlive() || !::monitoring.isInitialized) return

        val active = AutoArchiveService.running
        if (active) startingUntil = 0
        val starting = SystemClock.elapsedRealtime() < startingUntil

        // 仅当控件可用状态变化时更新
        val controlsEnabled = !active && !starting
        if (lastControlsEnabled != controlsEnabled) {
            lastControlsEnabled = controlsEnabled
            controls.forEach { it.isEnabled = controlsEnabled }
        }

        // 仅当开关状态变化时同步更新开关（防止触发循环回调）
        val switchChecked = active || starting
        if (lastSwitchChecked != switchChecked) {
            lastSwitchChecked = switchChecked
            updatingSwitch = true
            monitoring.isChecked = switchChecked
            updatingSwitch = false
        }

        // 仅当状态文案变化时刷新状态栏
        val nextStatus = text(if (active) R.string.archive_watching else R.string.archive_idle) +
            "\n" + prefs.getString("status", "")
        if (lastStatusText != nextStatus) {
            lastStatusText = nextStatus
            status.text = nextStatus
        }

        // [修复] 仅在日志面板处于展开状态且日志内容实际变化时才更新 TextView，避免干扰用户选中/复制文本
        if (logExpanded) {
            val nextLog = prefs.getString("log", "") ?: ""
            if (lastLogText != nextLog) {
                lastLogText = nextLog
                log.text = nextLog
            }
        }
    }
}