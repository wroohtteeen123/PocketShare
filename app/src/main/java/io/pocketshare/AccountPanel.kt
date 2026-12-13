package io.pocketshare

import android.content.Intent
import android.text.InputType
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/**
 * 共享账号管理面板控制器。
 * 负责绑定账号入口与管理页面的 UI 事件、渲染账号列表，以及处理账号的新增、编辑和删除弹窗逻辑。
 *
 * @property activity 宿主 Activity 实例，用于获取资源、加载布局及弹出对话框
 * @property changed 当账号数据发生变更（新增、修改或删除）时触发的回调
 */
class AccountPanel(private val activity: AppCompatActivity, private val changed: () -> Unit) {
    /** 共享账号本地存储管理实例 */
    private val store = ShareAccounts(activity)

    /** 获取字符串资源的便捷方法 */
    private fun text(id: Int) = activity.getString(id)

    /**
     * 绑定主界面/设置页中的账号管理入口按钮，点击后跳转至 [AccountsActivity]，并刷新账号摘要信息。
     */
    fun bind() {
        activity.findViewById<View>(R.id.manage_accounts).setOnClickListener {
            activity.startActivity(Intent(activity, AccountsActivity::class.java))
        }
        refresh()
    }

    /**
     * 绑定账号管理独立页面中的“添加账号”按钮事件，并刷新当前页面的摘要与账号列表。
     */
    fun bindPage() {
        activity.findViewById<View>(R.id.add_account).setOnClickListener { edit(null) }
        refresh()
    }

    /**
     * 刷新界面上的账号统计摘要（已启用数量 / 总数量）；
     * 若当前布局中存在账号列表容器（`account_list`），则同步重新渲染列表。
     */
    fun refresh() {
        val summary = activity.findViewById<TextView>(R.id.accounts_summary)
        summary.text = runCatching { store.load().let { activity.getString(R.string.accounts_count, it.count { u -> u.enabled }, it.size) } }
            .getOrElse { text(R.string.accounts_error) }
        activity.findViewById<LinearLayout>(R.id.account_list)?.let { showList(it) }
    }

    /**
     * 在指定容器中渲染所有共享账号条目，并控制空状态/错误提示视图的显示。
     *
     * @param container 用于承载账号条目按钮的线性布局容器
     */
    private fun showList(container: LinearLayout) {
        container.removeAllViews()
        val empty = activity.findViewById<TextView>(R.id.accounts_empty)
        // 加载账号列表，若读取失败则显示错误提示并提前返回
        val users = runCatching { store.load() }.getOrElse {
            empty.setText(R.string.accounts_error); empty.visibility = View.VISIBLE; return
        }
        empty.setText(R.string.accounts_empty)
        empty.visibility = if (users.isEmpty()) View.VISIBLE else View.GONE

        // 遍历生成每个账号对应的 MaterialButton 行视图
        users.forEach { user ->
            val row = activity.layoutInflater.inflate(R.layout.account_row, container, false) as MaterialButton
            val permission = text(if (user.writable) R.string.account_rw else R.string.account_ro)
            val state = text(if (user.enabled) R.string.account_enabled else R.string.account_disabled)
            row.text = "${user.name}\n$state · $permission"
            SmoothCorners.apply(row)
            row.setOnClickListener { edit(user) }
            container.addView(row)
        }
    }

    /**
     * 弹出新增或编辑共享账号的对话框。
     *
     * @param user 要编辑的现有账号；若为 `null` 则表示新建账号
     */
    private fun edit(user: ShareAccount?) {
        // 将 24dp 转换为像素值，用于统一表单内边距
        val padding = (24 * activity.resources.displayMetrics.density).toInt()
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(padding, padding / 3, padding, padding / 3) }

        /**
         * 局部辅助函数：构建带浮动标签和底部辅助说明的 Material 输入框并添加到表单容器中。
         *
         * @param label 输入框提示标题资源 ID
         * @param helper 底部规则提示文本资源 ID
         * @param password 是否为密码输入框（启用明暗文切换图标并关闭自动联想）
         */
        fun field(label: Int, helper: Int, password: Boolean): TextInputEditText {
            val box = TextInputLayout(activity).apply {
                hint = text(label); helperText = text(helper)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = padding / 2
                }
                if (password) endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
            }
            val input = TextInputEditText(box.context).apply {
                inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                // 禁用视图状态自动保存（isSaveEnabled = false），防止敏感凭据被序列化到系统状态快照中
                isSingleLine = true; isSaveEnabled = false
            }
            box.addView(input); content.addView(box); return input
        }

        // 创建用户名、密码输入框，以及“启用账号”和“允许写入”开关
        val name = field(R.string.username, R.string.account_name_hint, false).apply { setText(user?.name.orEmpty()) }
        val password = field(R.string.password, if (user == null) R.string.account_password_new else R.string.account_password_keep, true)
        val enabled = MaterialSwitch(activity).apply { text = text(R.string.account_enabled); isChecked = user?.enabled ?: true }
        val write = MaterialSwitch(activity).apply { text = text(R.string.allow_write); isChecked = user?.writable ?: false }

        // 统一设置开关的最小触摸高度（56dp）及 Material 3 正文字体样式
        listOf(enabled, write).forEach {
            it.minimumHeight = (56 * activity.resources.displayMetrics.density).toInt()
            it.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyLarge)
        }
        content.addView(enabled); content.addView(write)
        // 添加提示文本：账号修改需重启共享服务后生效
        content.addView(TextView(activity).apply {
            text = text(R.string.accounts_restart)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            setPadding(0, padding / 2, 0, 0)
        })
        SmoothCorners.apply(content)

        // 构建平滑圆角对话框；确认按钮点击事件延迟到 setOnShowListener 中绑定，以便校验失败时阻止弹窗自动关闭
        val dialog = SmoothAlertDialogBuilder(activity).setTitle(if (user == null) R.string.account_add else R.string.account_edit)
            .setView(ScrollView(activity).apply { addView(content) }).setPositiveButton(R.string.save_settings, null)
            .setNegativeButton(R.string.cancel, null)
            .apply { if (user != null) setNeutralButton(R.string.account_delete) { _, _ ->
                // 编辑已有账号时提供“删除”按钮，点击后弹出二次确认弹窗
                SmoothAlertDialogBuilder(activity).setTitle(R.string.account_delete)
                    .setMessage(activity.getString(R.string.account_delete_confirm, user.name))
                    .setNegativeButton(R.string.cancel, null).setPositiveButton(R.string.account_delete) { _, _ ->
                        runCatching { store.remove(user) }.onSuccess { updated() }.onFailure { error() }
                    }.show()
            } }.create()

        // 接管保存按钮点击逻辑：执行账号名与密码策略校验，保存成功后清空内存中的密码输入框并关闭弹窗
        dialog.setOnShowListener { dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val n = name.text.toString().trim().lowercase(java.util.Locale.ROOT)
            val p = password.text.toString()
            if (!AccountPolicy.validName(n)) { name.error = text(R.string.account_name_hint); return@setOnClickListener }
            // 新建账号时密码必填；编辑账号时若输入了新密码也必须符合密码策略（留空则保留原密码）
            if ((user == null || p.isNotEmpty()) && !AccountPolicy.validPassword(p)) { password.error = text(R.string.account_password_new); return@setOnClickListener }
            runCatching { store.save(user, n, p, enabled.isChecked, write.isChecked) }
                .onSuccess { password.text?.clear(); dialog.dismiss(); updated() }.onFailure { error() }
        } }
        // 无论保存、取消还是返回键关闭对话框，统一清空内存中的密码输入框缓冲区
        dialog.setOnDismissListener { password.text?.clear() }
        dialog.show()
    }

    /**
     * 账号增删改成功后的统一处理：刷新界面、触发外部变更回调并提示用户重启服务生效。
     */
    private fun updated() { refresh(); changed(); Toast.makeText(activity, R.string.accounts_restart, Toast.LENGTH_LONG).show() }

    /**
     * 账号操作异常时的统一错误提示。
     */
    private fun error() { Toast.makeText(activity, R.string.accounts_error, Toast.LENGTH_LONG).show() }
}