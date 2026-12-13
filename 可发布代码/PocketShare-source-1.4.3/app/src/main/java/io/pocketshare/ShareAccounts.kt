package io.pocketshare

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * SMB 共享账户数据模型
 * @property name 账户用户名（小写字母开头，仅含小写字母、数字、下划线或连字符）
 * @property uid 映射的虚拟 Linux UID（范围 200000000..200999999，避免与 Android 系统 UID 冲突）
 * @property enabled 是否启用该账户
 * @property writable 是否允许该账户写入文件
 * @property secret 经 AndroidKeyStore AES-GCM 加密后的 Base64 密码密文（含 12 字节 IV）
 */
data class ShareAccount(
    val name: String,
    val uid: Int,
    val enabled: Boolean,
    val writable: Boolean,
    val secret: String
) {
    // [修复] 重写 toString 隐藏加密凭据密文，防止日志或异常信息意外打印 secret
    override fun toString(): String =
        "ShareAccount(name='$name', uid=$uid, enabled=$enabled, writable=$writable, secret=***)"
}

/**
 * 共享账户校验与 smb.conf 访问控制白名单生成策略
 * 核心安全原则：纯白名单显式授权，绝不依赖底层文件系统身份（force user = root）作为鉴权依据
 */
object AccountPolicy {

    private const val MIN_UID = 200_000_000          // 自定义共享账户虚拟 UID 起始值
    private const val MAX_UID = 200_999_999          // 自定义共享账户虚拟 UID 结束值
    private const val MAX_ACCOUNTS = 32              // 最大允许创建的共享账户数量

    // [修复] 禁止使用的系统保留用户名（补充 system / shell 防止与 Android 系统内置账户冲突）
    private val RESERVED_NAMES = setOf("root", "nobody", "guest", "system", "shell")
    private val NAME_REGEX = Regex("[a-z][a-z0-9_-]{0,31}")

    /**
     * 生成访客映射策略：
     * 开启访客时仅将未知用户名映射为 guest，绝不将已存在账户的错误密码降级为访客权限
     */
    fun guestMapping(guest: Boolean): String =
        "map to guest = ${if (guest) "Bad User" else "Never"}"

    /** 校验用户名格式合法性且不在系统保留名单中 */
    fun validName(name: String): Boolean =
        name.matches(NAME_REGEX) && name !in RESERVED_NAMES

    /** 校验明文密码长度（1~256 字符）且不含破坏 smbpasswd 管道输入的换行符或空字符 */
    fun validPassword(password: String): Boolean =
        password.length in 1..256 && password.none { it == '\n' || it == '\r' || it == '\u0000' }

    /**
     * 校验整份账户列表的完整性与唯一性（数量上限、用户名唯一、UID 唯一、字段合法）
     */
    fun validate(users: List<ShareAccount>) {
        require(users.size <= MAX_ACCOUNTS) { "Too many share accounts: ${users.size}" }
        require(users.map { it.name }.distinct().size == users.size) { "Duplicate account name detected" }
        require(users.map { it.uid }.distinct().size == users.size) { "Duplicate account UID detected" }
        require(users.all { validName(it.name) && it.uid in MIN_UID..MAX_UID && it.secret.isNotEmpty() }) {
            "Invalid account entry in share accounts"
        }
    }

    /**
     * 生成 smb.conf [Share] 段的访问控制配置（valid users 与 write list）
     * 默认全局设置 read only = yes，仅显式列入 write list 的主体允许写入
     */
    fun config(users: List<ShareAccount>, guest: Boolean, guestWrite: Boolean): String {
        validate(users)
        val active = users.filter { it.enabled }
        require(guest || active.isNotEmpty()) { "At least one enabled user is required when guest is disabled" }

        // 允许访问共享的用户列表（开启访客时包含映射目标 root）
        val allowed = active.map { it.name } + if (guest) listOf("root") else emptyList()
        // 允许写入共享的用户列表
        val writers = active.filter { it.writable }.map { it.name } +
            if (guest && guestWrite) listOf("root") else emptyList()

        // [修复] 当没有任何可写用户时省略 write list，避免输出空值的 "write list = " 指令
        return buildString {
            appendLine("read only = yes")
            append("valid users = ${allowed.joinToString(" ")}")
            if (writers.isNotEmpty()) {
                appendLine()
                append("write list = ${writers.joinToString(" ")}")
            }
        }
    }
}

/**
 * 共享账户持久化与凭据加解密管理器
 * 使用 AndroidKeyStore 硬件/系统级密钥（AES-256-GCM）加密存储密码，并将账户名作为 AAD 防篡改绑定
 */
class ShareAccounts(context: Context) {

    companion object {
        private const val PREFS_NAME = "share_accounts"
        private const val KEY_ALIAS = "pocketshare-accounts"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LENGTH = 12             // GCM 标准 96-bit 随机向量长度
        private const val GCM_TAG_BITS = 128             // GCM 128-bit 认证标签长度
        private const val MIN_UID = 200_000_000
        private const val MAX_UID = 200_999_999

        // [修复] 跨实例全局互斥锁：防止 UI 线程与 SmbService 后台线程并发读写 SharedPreferences 或重复初始化密钥
        private val lock = Any()
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * 从本地存储加载并校验所有共享账户
     */
    fun load(): List<ShareAccount> = synchronized(lock) {
        val raw = prefs.getString("users", "[]") ?: "[]"
        val array = JSONArray(raw)
        List(array.length()) { i ->
            array.getJSONObject(i).let { obj ->
                ShareAccount(
                    name = obj.getString("name"),
                    uid = obj.getInt("uid"),
                    enabled = obj.getBoolean("enabled"),
                    writable = obj.getBoolean("writable"),
                    secret = obj.getString("secret")
                )
            }
        }.also(AccountPolicy::validate)
    }

    /**
     * 获取或首次生成存储于 AndroidKeyStore 中的 AES-GCM 主密钥
     */
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()

        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply { init(spec) }
            .generateKey()
    }

    /**
     * 加密账户密码，并将标准化后的用户名作为 GCM 附加认证数据（AAD）防止密文跨账户替换
     */
    private fun encrypt(password: String, name: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(name.toByteArray(Charsets.UTF_8))
        val payload = cipher.iv + cipher.doFinal(password.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    /**
     * 解密指定账户的明文密码（校验 AAD 与 GCM 认证标签完整性）
     */
    fun password(user: ShareAccount): String = synchronized(lock) {
        val bytes = Base64.decode(user.secret, Base64.NO_WRAP)
        // [修复] 12 字节 IV + 至少 1 字节密码 + 16 字节 GCM Tag = 至少 29 字节
        require(bytes.size >= GCM_IV_LENGTH + 1 + (GCM_TAG_BITS / 8)) { "Corrupted credential payload" }

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            key(),
            GCMParameterSpec(GCM_TAG_BITS, bytes.copyOfRange(0, GCM_IV_LENGTH))
        )
        cipher.updateAAD(user.name.toByteArray(Charsets.UTF_8))
        val plainBytes = cipher.doFinal(bytes.copyOfRange(GCM_IV_LENGTH, bytes.size))
        String(plainBytes, Charsets.UTF_8)
    }

    /**
     * 新增或编辑共享账户
     * @param original 为 null 时表示新建账户；非 null 时表示编辑现有账户（密码留空则沿用原密码）
     */
    fun save(
        original: ShareAccount?,
        name: String,
        password: String,
        enabled: Boolean,
        writable: Boolean
    ) = synchronized(lock) {
        val normalized = name.trim().lowercase(Locale.ROOT)
        require(AccountPolicy.validName(normalized)) { "Invalid account name: $normalized" }

        val users = load().toMutableList()
        require(users.none { it.name == normalized && it.name != original?.name }) {
            "Account name already exists: $normalized"
        }
        require(original != null || users.size < 32) { "Maximum account limit reached" }
        require((password.isEmpty() && original != null) || AccountPolicy.validPassword(password)) {
            "Invalid account password"
        }

        // 重命名账户时必须用新用户名重新计算 GCM AAD 并重新加密凭据，否则解密时 AAD 校验会失败
        val secret = when {
            password.isNotEmpty() -> encrypt(password, normalized)
            original!!.name != normalized -> encrypt(this.password(original), normalized)
            else -> original.secret
        }

        // [修复] 新建账户时安全分配未被占用的合法 UID，避免 next_uid 越界或冲突
        val uid = original?.uid ?: allocateUid(users)
        val nextUid = if (original == null) {
            if (uid + 1 > MAX_UID) MIN_UID else uid + 1
        } else {
            prefs.getInt("next_uid", MIN_UID)
        }

        users.removeAll { it.name == original?.name }
        users.add(ShareAccount(normalized, uid, enabled, writable, secret))
        write(users, nextUid)
    }

    /**
     * 删除指定共享账户
     */
    fun remove(user: ShareAccount) = synchronized(lock) {
        val remaining = load().filter { it.name != user.name }
        write(remaining, prefs.getInt("next_uid", MIN_UID))
    }

    /**
     * [修复] 在 200000000..200999999 范围内分配一个未被占用的 UID（支持到达上限后回绕复用已释放的 UID）
     */
    private fun allocateUid(existing: List<ShareAccount>): Int {
        val used = existing.mapTo(HashSet()) { it.uid }
        val start = prefs.getInt("next_uid", MIN_UID).coerceIn(MIN_UID, MAX_UID)
        for (offset in 0..(MAX_UID - MIN_UID)) {
            val candidate = MIN_UID + ((start - MIN_UID + offset) % (MAX_UID - MIN_UID + 1))
            if (candidate !in used) return candidate
        }
        error("No available UID in range $MIN_UID..$MAX_UID")
    }

    /**
     * 校验并将账户列表与下一个可用 UID 同步写入磁盘
     */
    private fun write(users: List<ShareAccount>, next: Int) {
        AccountPolicy.validate(users)
        val json = JSONArray()
        users.forEach { user ->
            json.put(
                JSONObject()
                    .put("name", user.name)
                    .put("uid", user.uid)
                    .put("enabled", user.enabled)
                    .put("writable", user.writable)
                    .put("secret", user.secret)
            )
        }
        check(
            prefs.edit()
                .putString("users", json.toString())
                .putInt("next_uid", next.coerceIn(MIN_UID, MAX_UID))
                .commit()
        ) { "Failed to persist share accounts" }
    }
}