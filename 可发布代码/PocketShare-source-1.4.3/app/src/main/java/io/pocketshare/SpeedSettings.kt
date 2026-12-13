package io.pocketshare

import android.content.Context

/**
 * 实时网速采样间隔配置管理类
 * 负责读取、校验并格式化展示主界面与前台服务通知栏的网速刷新周期
 */
object SpeedSettings {

    private const val PREFS_NAME = "settings"            // [修复] 提取 SharedPreferences 文件名为常量
    const val KEY = "speed_interval_ms"                  // 网速采样间隔的配置键名（单位：毫秒）
    const val DEFAULT_INTERVAL_MS = 1000L                // [修复] 默认采样间隔（1 秒）

    /** 支持用户选择的采样间隔档位列表（1秒、2秒、3秒、5秒、10秒） */
    val intervals = longArrayOf(1000L, 2000L, 3000L, 5000L, 10000L)

    /**
     * 获取当前生效的网速采样间隔（毫秒）
     * 若未设置、配置值不在允许档位内或存储类型异常，则安全回退至默认值 1000ms
     */
    fun interval(context: Context): Long {
        // [修复] 使用 applicationContext 避免持有 Activity 引用，并使用 Context.MODE_PRIVATE 替代魔法数字 0
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // [修复] 捕获潜在的 ClassCastException（如历史配置误存为 Int/String），防止主线程定时器崩溃
        val saved = runCatching { prefs.getLong(KEY, DEFAULT_INTERVAL_MS) }
            .getOrDefault(DEFAULT_INTERVAL_MS)
        return saved.takeIf { it in intervals } ?: DEFAULT_INTERVAL_MS
    }

    /**
     * [修复] 校验并保存用户选择的采样间隔（仅允许写入预设档位内的值）
     */
    fun setInterval(context: Context, intervalMs: Long) {
        require(intervalMs in intervals) { "Unsupported speed interval: $intervalMs ms" }
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY, intervalMs)
            .apply()
    }

    /**
     * 生成设置页展示的采样间隔说明文案（将毫秒转换为秒数填入字符串模板）
     */
    fun caption(context: Context): String =
        context.getString(R.string.speed_interval_caption, interval(context) / 1000L)
}