package io.pocketshare

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity

/**
 * 独立共享账号管理页面。
 * 作为单独的管理入口，从此页面返回不会直接触发共享服务的启动或停止。
 */
class AccountsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 应用全局自定义主题样式
        PocketTheme.apply(this)
        setContentView(R.layout.activity_accounts)
        // 适配全面屏系统状态栏与导航栏边距，以返回按钮作为顶部安全区域锚点
        PocketTheme.systemBars(this, findViewById(R.id.back_accounts))
        // 绑定顶部返回按钮点击事件，关闭当前页面
        findViewById<View>(R.id.back_accounts).setOnClickListener { finish() }
        // 初始化账号管理面板并绑定独立页面交互（传入空回调，避免直接干预主页面的服务启停状态）
        AccountPanel(this) {}.bindPage()
    }
}