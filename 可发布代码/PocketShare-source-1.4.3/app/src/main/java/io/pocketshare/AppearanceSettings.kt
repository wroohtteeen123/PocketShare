package io.pocketshare

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.NotificationManagerCompat
import androidx.core.os.LocaleListCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.DynamicColors
import com.google.android.material.materialswitch.MaterialSwitch

/**
 * 外观、语言及系统权限设置控制器。
 * 界面显示偏好独立于当前运行的 Samba 共享服务配置；
 * 在执行会触发界面重建（recreate）或页面跳转的操作前，会先回调 [saveSharing] 保存当前页面输入状态。
 *
 * @property activity 宿主 Activity 实例
 * @property saveSharing 保存当前共享配置状态的回调，返回 `true` 表示保存成功可继续执行后续操作
 */
class AppearanceSettings(private val activity: AppCompatActivity, private val saveSharing: () -> Boolean) {
    /** 本地设置 SharedPreferences 实例 */
    private val prefs = activity.getSharedPreferences("settings", 0)

    /** 支持的深色模式列表：跟随系统、浅色模式、深色模式 */
    private val modes = intArrayOf(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppCompatDelegate.MODE_NIGHT_NO, AppCompatDelegate.MODE_NIGHT_YES)

    /** 格式化获取字符串资源的便捷方法 */
    private fun text(id: Int, vararg args: Any) = activity.getString(id, *args)

    /**
     * 绑定外观与关于面板中的控件与交互事件（通常用于设置弹窗或抽屉面板）。
     *
     * @param root 面板根视图
     */
    fun bindPanel(root: View) {
        // 1. 主题模式选择（跟随系统 / 浅色 / 深色）
        val themes = arrayOf(text(R.string.system_default), text(R.string.theme_light), text(R.string.theme_dark))
        val themeIndex = modes.indexOf(prefs.getInt("night_mode", modes[0])).coerceAtLeast(0)
        root.findViewById<MaterialButton>(R.id.choose_theme).apply {
            text = text(R.string.theme_value, themes[themeIndex])
            setOnClickListener {
                SmoothAlertDialogBuilder(activity).setTitle(R.string.theme_title)
                    .setSingleChoiceItems(themes, themeIndex) { dialog, selected ->
                        dialog.dismiss()
                        // 仅当选项发生变化且当前配置保存成功时，才写入新主题并重建 Activity 生效
                        if (selected != themeIndex && saveSharing()) {
                            prefs.edit().putInt("night_mode", modes[selected]).apply()
                            AppCompatDelegate.setDefaultNightMode(modes[selected])
                            activity.recreate()
                        }
                    }.setNegativeButton(R.string.cancel, null).show()
            }
        }

        // 2. Material You 动态取色开关（仅 Android 12+ 支持）
        root.findViewById<MaterialSwitch>(R.id.dynamic_colors).apply {
            isEnabled = DynamicColors.isDynamicColorAvailable()
            isChecked = isEnabled && prefs.getBoolean("dynamic_colors", false)
            if (!isEnabled) root.findViewById<TextView>(R.id.dynamic_caption).setText(R.string.dynamic_unavailable)
            setOnCheckedChangeListener { _, checked ->
                if (saveSharing()) {
                    prefs.edit().putBoolean("dynamic_colors", checked).apply()
                    activity.recreate()
                } else {
                    // 若当前表单校验未通过导致保存失败，将开关状态还原
                    isChecked = prefs.getBoolean("dynamic_colors", false)
                }
            }
        }

        // 3. 应用内语言切换（跟随系统 / 简体中文 / English）
        val tags = arrayOf("", "zh-CN", "en")
        val languages = arrayOf(text(R.string.system_default), "简体中文", "English")
        val language = AppCompatDelegate.getApplicationLocales()[0]?.language
        var languageIndex = when (language) { "zh" -> 1; "en" -> 2; else -> 0 }
        root.findViewById<MaterialButton>(R.id.choose_language).apply {
            text = text(R.string.language_value, languages[languageIndex])
            setOnClickListener {
                SmoothAlertDialogBuilder(activity).setTitle(R.string.language_title)
                    .setSingleChoiceItems(languages, languageIndex) { dialog, selected ->
                        dialog.dismiss()
                        if (selected != languageIndex && saveSharing()) {
                            languageIndex = selected
                            text = text(R.string.language_value, languages[selected])
                            // 设置应用级区域设置，AndroidX 会自动触发生命周期重建以应用新语言
                            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tags[selected]))
                        }
                    }.setNegativeButton(R.string.cancel, null).show()
            }
        }

        // 4. 显示应用版本号
        val version = activity.packageManager.getPackageInfo(activity.packageName, 0).versionName ?: "—"
        root.findViewById<TextView>(R.id.app_version).text = text(R.string.app_version, version)

        // 5. 连接帮助弹窗
        root.findViewById<MaterialButton>(R.id.connection_help).setOnClickListener {
            SmoothAlertDialogBuilder(activity).setTitle(R.string.help_title).setMessage(R.string.help_body)
                .setPositiveButton(R.string.done, null).show()
        }

        // 6. 开源许可协议查看器：从 assets/licenses/ 读取对应协议文本并支持长按复制
        root.findViewById<MaterialButton>(R.id.open_licenses).setOnClickListener {
            SmoothAlertDialogBuilder(activity).setTitle(R.string.licenses_title)
                .setItems(arrayOf("GNU GPL v3 · Samba", "Apache 2.0 · AndroidX / Material / ZXing / Kotlin / Commons", text(R.string.native_inventory), "XZ for Java · 0BSD", "Apache Commons · NOTICE")) { _, index ->
                    val file = arrayOf("GPL-3.0.txt", "Apache-2.0.txt", "native-components.txt", "XZ-Java.txt", "Commons-NOTICE.txt")[index]
                    val content = activity.assets.open("licenses/$file").bufferedReader().use { it.readText() }
                    val scroll = ScrollView(activity)
                    scroll.addView(TextView(activity).apply {
                        this.text = content; textSize = 13f; setTextIsSelectable(true)
                        val padding = (24 * resources.displayMetrics.density).toInt()
                        setPadding(padding, padding, padding, padding)
                    })
                    SmoothAlertDialogBuilder(activity).setTitle(R.string.licenses_title).setView(scroll)
                        .setPositiveButton(R.string.done, null).show()
                }.setNegativeButton(R.string.cancel, null).show()
        }
    }

    /**
     * 绑定主界面上的系统权限快捷跳转按钮与详细帮助页面入口，并刷新权限状态摘要。
     */
    fun bind() {
        // 跳转系统应用通知设置
        activity.findViewById<MaterialButton>(R.id.notification_settings).setOnClickListener {
            open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName))
        }
        // 跳转所有文件访问权限设置（Android 11 / API 30+ 专用页面，低版本降级至应用详情页）
        activity.findViewById<MaterialButton>(R.id.storage_settings).setOnClickListener {
            open(if (Build.VERSION.SDK_INT >= 30) Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${activity.packageName}")) else appDetails())
        }
        // 跳转电池优化设置列表，便于用户将应用设为“不优化”以维持后台服务稳定
        activity.findViewById<MaterialButton>(R.id.battery_settings).setOnClickListener {
            open(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }

        // 保存当前共享设置后跳转至独立帮助指南页面
        activity.findViewById<View>(R.id.open_help).setOnClickListener {
            if (saveSharing()) activity.startActivity(Intent(activity, HelpActivity::class.java))
        }
        refreshPermissions()
    }

    /**
     * 检查并刷新界面上的各项系统权限状态汇总（通知权限、存储权限、电池优化豁免状态）。
     */
    fun refreshPermissions() {
        val manager = activity.getSystemService(android.app.NotificationManager::class.java)
        // 需同时满足应用全局通知已开启，且前台服务通知渠道（samba_server）未被手动禁用
        val notifications = NotificationManagerCompat.from(activity).areNotificationsEnabled() &&
            manager.getNotificationChannel("samba_server")?.importance != android.app.NotificationManager.IMPORTANCE_NONE
        // Android 11 以下无需 MANAGE_EXTERNAL_STORAGE 权限
        val storage = if (Build.VERSION.SDK_INT < 30) R.string.not_required else if (Environment.isExternalStorageManager()) R.string.enabled else R.string.disabled
        // 检查是否已加入系统电池优化白名单
        val exempt = activity.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(activity.packageName)
        activity.findViewById<TextView>(R.id.permission_summary).text = text(R.string.permission_summary,
            text(if (notifications) R.string.enabled else R.string.disabled), text(storage),
            text(if (exempt) R.string.battery_exempt else R.string.battery_optimized))
    }

    /** 构造指向当前应用系统设置详情页的 Intent */
    private fun appDetails() = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}"))

    /**
     * 安全启动系统设置页面；若部分定制系统裁剪了目标设置页导致启动失败，则自动降级跳转至应用详情页。
     */
    private fun open(intent: Intent) {
        if (runCatching { activity.startActivity(intent) }.isFailure && runCatching { activity.startActivity(appDetails()) }.isFailure) {
            Toast.makeText(activity, R.string.settings_unavailable, Toast.LENGTH_LONG).show()
        }
    }
}