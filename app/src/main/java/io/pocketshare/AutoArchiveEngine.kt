package io.pocketshare

import java.io.*
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.*
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream

/**
 * 流式自动归档压缩引擎。
 * 采用流式写入方式打包文件或目录，整个过程中绝不修改或删除原始源文件。
 */
object AutoArchiveEngine {
    /**
     * 支持的归档压缩格式枚举
     *
     * @property extension 对应的归档文件扩展名
     */
    enum class Format(val extension: String) { ZIP("zip"), XZ("tar.xz"), GZIP("tar.gz") }

    /**
     * 单个待归档文件或目录的快照条目元数据
     *
     * @property file 源文件或目录对象
     * @property name 归档内的相对路径名称
     * @property size 文件字节大小（目录固定为 0）
     * @property modified 最后修改时间（毫秒时间戳）
     * @property directory 是否为目录
     */
    data class Entry(val file: File, val name: String, val size: Long, val modified: Long, val directory: Boolean)

    /**
     * 源目录树的完整性快照
     *
     * @property entries 按确定性顺序排列的所有条目列表
     * @property signature 基于所有条目元数据计算出的 SHA-256 签名，用于检测归档前后源文件是否发生变动
     */
    data class Snapshot(val entries: List<Entry>, val signature: String)

    /**
     * 检查输入源路径与输出目录路径是否相互独立（互不包含），
     * 防止将输出目录自身打包进归档导致无限递归或文件损坏。
     *
     * @param input 待归档的源文件或目录
     * @param output 归档文件输出目录
     * @return 若两者不存在父子包含关系则返回 `true`
     */
    fun separate(input: File, output: File): Boolean {
        val a = input.canonicalFile.toPath(); val b = output.canonicalFile.toPath()
        return !a.startsWith(b) && !b.startsWith(a)
    }

    /** 检查当前工作线程是否已被中断，若已取消则抛出 [InterruptedIOException] 终止归档任务 */
    private fun checkCanceled() { if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Canceled") }

    /**
     * 遍历指定文件或目录并生成不可变元数据快照及 SHA-256 状态签名。
     *
     * @param item 要扫描的源文件或根目录
     * @return 包含完整条目清单与状态签名的 [Snapshot]
     */
    fun snapshot(item: File): Snapshot {
        val entries = ArrayList<Entry>()
        // 获取父级规范路径作为安全边界，用于后续校验是否发生路径逃逸
        val root = requireNotNull(item.absoluteFile.parentFile).canonicalFile.toPath()

        /**
         * 递归遍历目录树并收集文件属性
         *
         * @param file 当前访问的文件或目录
         * @param name 归档内的相对路径
         * @param depth 当前递归深度
         */
        fun visit(file: File, name: String, depth: Int) {
            checkCanceled()
            // 限制最大嵌套深度（128 层）与最大条目总数（100,000 项），防止恶意目录结构耗尽资源
            check(depth < 128 && entries.size < 100000) { "Too many entries or directory nesting too deep" }
            // 读取文件基础属性时不跟随符号链接（NOFOLLOW_LINKS）
            val attr = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            // 拒绝符号链接及管道、设备节点等特殊文件，仅允许普通文件与目录
            check(!attr.isSymbolicLink && (attr.isDirectory || attr.isRegularFile)) { "Symbolic links and special files are not supported: $name" }
            // 确保规范化后的真实路径仍在源父目录范围内，防止路径穿越
            check(file.canonicalFile.toPath().startsWith(root)) { "Path escaped source directory" }
            entries.add(Entry(file, name, if (attr.isDirectory) 0 else attr.size(), attr.lastModifiedTime().toMillis(), attr.isDirectory))
            if (attr.isDirectory) {
                val children = file.listFiles() ?: error("Cannot read directory: $name")
                // 按文件名排序遍历子项，确保多次扫描生成的条目顺序与签名完全一致
                children.sortedBy { it.name }.forEach { visit(it, "$name/${it.name}", depth + 1) }
            }
        }

        visit(item, item.name, 0)
        // 使用空字符（\u0000）分隔字段计算 SHA-256 摘要，避免字段边界拼接歧义
        val digest = MessageDigest.getInstance("SHA-256")
        entries.forEach { digest.update("${it.name}\u0000${it.size}\u0000${it.modified}\u0000${it.directory}\u0000".toByteArray(Charsets.UTF_8)) }
        return Snapshot(entries, digest.digest().joinToString("") { "%02x".format(it) })
    }

    /**
     * 将指定文件或目录流式压缩输出为归档文件。
     * 压缩前、压缩中及发布前均会校验源文件状态是否与预期签名一致，确保归档内容的一致性与原子性。
     *
     * @param item 待归档的源文件或目录
     * @param output 归档文件的输出目录
     * @param format 归档格式（ZIP / TAR.XZ / TAR.GZ）
     * @param level 压缩级别（限制为 1..6，兼顾压缩率与移动端内存/CPU 开销）
     * @param expected 调用方预先采集的源目录快照 SHA-256 签名
     * @return 成功发布后的最终归档文件对象
     */
    fun archive(item: File, output: File, format: Format, level: Int, expected: String): File {
        require(level in 1..6)
        check(separate(item, output)) { "Overlapping directories" }
        // 压缩前校验源目录签名，若文件仍在写入或已发生变化则中止本次归档
        val before = snapshot(item)
        check(before.signature == expected) { "Source changed; retry after it settles" }

        // 构造带时间戳和短 UUID 的唯一目标文件名，截取原名前 80 字符防止文件名过长
        val target = File(output, "${item.name.take(80)}-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}.${format.extension}")
        // 先写入同目录下的隐藏临时文件，完成后再原子重命名为正式目标文件
        val partial = File.createTempFile(".pocketshare-", ".partial", output)
        try {
            FileOutputStream(partial).buffered(128 * 1024).use { raw ->
                if (format == Format.ZIP) {
                    // ZIP 格式直接流式写入
                    ZipOutputStream(raw).use { zip ->
                        zip.setLevel(level)
                        before.entries.forEach { entry ->
                            checkCanceled()
                            // ZIP 规范要求目录条目名称以 '/' 结尾
                            zip.putNextEntry(ZipEntry(entry.name + if (entry.directory) "/" else "").apply { time = entry.modified })
                            if (!entry.directory) copy(entry, zip)
                            zip.closeEntry()
                        }
                    }
                } else {
                    // TAR.XZ 或 TAR.GZ 格式：先构建外层压缩流，再包装 TarArchiveOutputStream
                    val compressed = if (format == Format.XZ) {
                        val options = LZMA2Options(level)
                        val runtime = Runtime.getRuntime()
                        // XZ 较高压缩级别需要较大字典内存，预先检查估算内存 + 24MB 安全余量是否超出当前 JVM 可用堆内存
                        check(options.encoderMemoryUsage * 1024L + 24 * 1024 * 1024 < runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory()) {
                            "Not enough memory; select a lower compression level"
                        }
                        XZOutputStream(raw, options)
                    } else {
                        // 自定义 GZIPOutputStream 子类以设置指定的压缩级别
                        object : GZIPOutputStream(raw, 128 * 1024) { init { def.setLevel(level) } }
                    }

                    // 启用 POSIX 长文件名、大文件支持及非 ASCII 字符 PAX 扩展头，避免中文路径或超大文件截断
                    TarArchiveOutputStream(compressed, "UTF-8").use { tar ->
                        tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                        tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
                        tar.setAddPaxHeadersForNonAsciiNames(true)
                        before.entries.forEach { entry ->
                            checkCanceled()
                            tar.putArchiveEntry(TarArchiveEntry(entry.name + if (entry.directory) "/" else "").apply {
                                size = entry.size; setModTime(entry.modified)
                            })
                            if (!entry.directory) copy(entry, tar)
                            tar.closeArchiveEntry()
                        }
                    }
                }
            }
            checkCanceled()
            // 压缩完成后再次重新扫描源文件签名，防止压缩期间源文件被修改导致数据不一致
            check(snapshot(item).signature == expected) { "Source changed while compressing; retry later" }
            // 确保目标文件不存在并执行原子重命名发布
            check(!target.exists() && partial.renameTo(target)) { "Cannot publish archive" }
            return target
        } finally {
            // 无论成功、失败还是被取消，只要临时文件仍残留即清理删除
            if (partial.exists()) partial.delete()
        }
    }

    /**
     * 将单个源文件的内容流式复制到归档输出流中，并在读取期间实时校验文件大小是否发生变动。
     *
     * @param entry 当前正在写入的文件条目元数据
     * @param output 目标压缩/归档输出流
     */
    private fun copy(entry: Entry, output: OutputStream) {
        // 打开文件前二次检查，防范扫描后文件被替换为符号链接（TOCTOU 竞态防护）
        check(!Files.isSymbolicLink(entry.file.toPath())) { "Source became a symbolic link" }
        Files.newInputStream(entry.file.toPath(), NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(128 * 1024)
            var count = 0L
            while (true) {
                checkCanceled()
                val n = input.read(buffer)
                if (n < 0) break
                count += n
                // 若实际读取字节数超过快照记录的大小，说明文件在压缩期间仍在写入增长
                check(count <= entry.size) { "Source grew during compression" }
                output.write(buffer, 0, n)
            }
            // 读取结束后校验总字节数与快照一致，防止文件被截断缩小
            check(count == entry.size) { "Source shrank during compression" }
        }
    }
}