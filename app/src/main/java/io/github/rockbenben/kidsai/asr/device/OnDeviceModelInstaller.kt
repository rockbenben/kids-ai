package io.github.rockbenben.kidsai.asr.device

import android.content.Context
import io.github.rockbenben.kidsai.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipInputStream

/**
 * 端侧识别模型的安装。
 *
 * ## 为什么要有这一步
 *
 * Vosk 需要一个**真实目录**（它要按路径打开 am/final.mdl、graph/Gr.fst 等文件），
 * 而模型是作为**一个 zip 放在 assets 里**的。所以首次使用时必须把它解压到
 * 应用私有目录。
 *
 * 放 zip 而不是解压后的文件，是因为体积差得多：
 * ```text
 * 解压后  66MB（14 个文件）
 * zip     44MB
 * ```
 * 直接放解压后的文件会让 APK 白白大 22MB，而 Android 对 assets 里的 zip
 * 不会再压缩一次（它本来就是压缩的）。
 *
 * ## 三个必须做对的地方
 *
 * 1. **先解压到临时目录再改名**。解压到一半被杀（用户退出、系统回收），
 *    下次启动会看到一个「存在但不完整」的模型目录 —— 而那种目录加载时会失败，
 *    表现和「模型没装」一模一样，极难排查。
 * 2. **防 zip slip**。条目名里带 `..` 时会写到目标目录之外。虽然这个 zip
 *    是我们自己打的，但校验只有三行 —— 一个会被解压到任意路径的代码路径
 *    不该因为「我们的输入是可信的」而留着。
 * 3. **解压完要去找模型在哪，不能假定它就在目标目录里**。模型 zip 带一个
 *    顶层目录，所以实际深一层。这一条真机踩过，见 [locateModelDir]。
 */
class OnDeviceModelInstaller(
    private val context: Context,
    private val modelDirName: String = DEFAULT_MODEL_DIR,
    /**
     * 打开模型压缩包。
     *
     * 做成参数是为了**测试能喂一个内存里的小 zip**：真实包有 44MB，
     * 用它做单元测试太慢，而「解压出来的结构比预期深一层」这类 bug
     * 只有把压缩包真跑一遍才看得出来 —— 光测纯函数是抓不到的。
     */
    private val openArchive: () -> java.io.InputStream = {
        context.assets.open(DEFAULT_ASSET_PATH)
    },
) {

    /**
     * 保证解压**同时只有一个**在跑。
     *
     * ## 这不是防御性代码，是修一个真实的竞态
     *
     * `ensureInstalled()` 有两个调用点，而且它们会重叠：
     * ```text
     * AppContainer 启动时预装        preinstallDeviceModel()
     * 第一次会话开始                 VoskAsrProvider.prepareEngine()
     * ```
     * 用户在解压完成之前点了「开始」，两条路径就会**同时**进入这个方法，
     * 而它们解压到的是**同一个临时目录**。后果不是简单的「白干一次」：
     * ```text
     * A 解压完 → renameTo(target)   ← 把 B 正在写的目录搬走了
     * B 继续写 → 写进了已经不存在的路径
     * 或者：A 把「只解压了一半」的目录 rename 成正式目录
     *        → locateModelDir 恰好能找到 am/final.mdl（它排在前面）
     *        → isInstalled() 为 true，而模型是残的 → Vosk 加载失败
     * ```
     * 最后那种最坏：它留下一个「看起来装好了但用不了」的目录，
     * 而后面每次启动都会跳过重新解压。
     */
    private val installMutex = Mutex()

    /**
     * 确保模型可用。已经装好就直接返回。
     *
     * @param onProgress 已解压的字节数。首次解压约 66MB 要几秒，
     *   没有进度用户会以为卡死 —— 但**不报百分比**：
     *   压缩包的总解压量在解压前拿不到（`assets.available()` 不可靠），
     *   编一个假的分母只会让进度条乱跳。
     * @return **真正装着模型的那个目录**（可能比 [modelDir] 深一层）；
     *   失败返回 null（此时应当回落到云端识别）
     */
    suspend fun ensureInstalled(onProgress: (Long) -> Unit = {}): File? = installMutex.withLock {
        withContext(Dispatchers.IO) {
            installLocked(onProgress)
        }
    }

    /** 真正的安装流程。**只在持有 [installMutex] 时调用。** */
    private suspend fun installLocked(onProgress: (Long) -> Unit): File? {
        val target = modelDir()
        // 已经装好就直接返回 —— 加锁之后这一句依然必要：
        // 第二个调用者进来时第一个已经装完了。
        //
        // ⚠️ 这里曾经有一个 `isInstalled(): Boolean` 把同样的判断再写一遍，
        // 而它**零生产消费者**（只有测试在调）。那种形态的坏处不是重复，
        // 而是「测试断言的那条路」和「生产走的那条路」不是同一条 ——
        // 它那条测试叫「否则每次对话都重解压 44MB」，可它验的只是
        // `isInstalled()` 这个包装的返回值。真正守住 44MB 的是
        // `OnDeviceModelInstallTest` 里断言「压缩包只被打开一次」的那条。
        locateModelDir(target)?.let { return it }

        val staging = File(context.filesDir, "$modelDirName.staging")
        staging.deleteRecursively()
        if (!staging.mkdirs()) {
            Logger.e(TAG) { "建不了临时目录：$staging" }
            return null
        }

        try {
            unzip(onProgress, staging)
        } catch (c: kotlinx.coroutines.CancellationException) {
            // **取消要原样抛出去**，不能被下面的 `catch (Throwable)` 吃掉。
            //
            // 吞掉取消会破坏结构化并发：调用方的 `scope.cancel()` 之后，
            // 这个协程还会继续往下跑（写状态、打日志），而调用方以为它已经停了。
            // 这里的清理照做，异常照抛。
            Logger.i(TAG) { "解压被取消，已清理临时目录" }
            staging.deleteRecursively()
            throw c
        } catch (t: Throwable) {
            Logger.e(TAG, t) { "解压失败，已清理临时目录" }
            staging.deleteRecursively()
            return null
        }

        // 就绪标记：**改名是原子的**，所以「目录存在」就等于「解压完整」。
        // 用先解压再改名而不是「先建目录再解压 + 最后写标记文件」，
        // 是因为后者在两次操作之间被杀会留下「目录在、标记不在」的中间态。
        target.deleteRecursively()
        if (!staging.renameTo(target)) {
            Logger.e(TAG) { "临时目录改名失败：$staging → $target" }
            staging.deleteRecursively()
            return null
        }

        // ⚠️ 返回的是**找到的那个目录**，不是 `target`。
        //
        // 这里曾经直接 `return target`，而模型 zip 里有一个顶层目录，
        // 于是交给 Vosk 的路径高了一层：它在那一层找不到 `am/final.mdl`，
        // 构造 `Model` 抛异常，识别一个字都没有 —— 而状态栏还显示「已就绪」。
        val located = locateModelDir(target)
        if (located == null) {
            Logger.e(TAG) { "解压完成，但找不到模型文件（缺 $MARKER_RELATIVE_PATH）：$target" }
            return null
        }

        Logger.i(TAG) { "端侧模型已安装：${located.absolutePath}" }
        return located
    }

    private suspend fun unzip(onProgress: (Long) -> Unit, dest: File) {
        openArchive().use { input ->
            unzipStream(input, dest, onProgress)
        }
    }

    /**
     * 解压一个 zip 流。
     *
     * 与 [unzip] 分开是为了测试能直接驱动它（见 [openArchive] 的说明）。
     */
    internal suspend fun unzipStream(
        input: java.io.InputStream,
        dest: File,
        onProgress: (Long) -> Unit = {},
    ) {
        var written = 0L

        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                // 这是一个**纯阻塞**的循环（64KB 一读、一写），中间没有挂起点，
                // 所以协程被取消时它不会自己停下来。没有这一行的话，
                // 用户退出 App 之后解压还会继续把 44MB 跑完 ——
                // 而它占的是 IO 线程，正好是下次启动要用到的那个。
                currentCoroutineContext().ensureActive()

                val entry = zip.nextEntry ?: break

                val outFile = resolveSafely(dest, entry.name)
                if (outFile == null) {
                    // 可疑条目：跳过而不是抛异常 ——
                    // 一个坏条目不该让整个模型装不上（那样用户会连云端回退都失去）。
                    Logger.w(TAG) { "跳过可疑的压缩条目：${entry.name}" }
                    zip.closeEntry()
                    continue
                }

                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    outFile.outputStream().buffered().use { out ->
                        val buffer = ByteArray(BUFFER_BYTES)
                        while (true) {
                            val n = zip.read(buffer)
                            if (n <= 0) break
                            out.write(buffer, 0, n)
                            written += n
                            onProgress(written)
                        }
                    }
                }
                zip.closeEntry()
            }
        }
    }

    private fun modelDir() = File(context.filesDir, modelDirName)

    companion object {
        private const val TAG = "DeviceModel"

        const val DEFAULT_MODEL_DIR = "vosk-model-small-cn-0.22"
        const val DEFAULT_ASSET_PATH = "vosk/$DEFAULT_MODEL_DIR.zip"

        /** 模型里必须有这个文件才算完整 —— 少了它 Vosk 加载会失败。 */
        private const val MARKER_RELATIVE_PATH = "am/final.mdl"

        private const val BUFFER_BYTES = 64 * 1024

        /**
         * 找到**真正装着模型**的那个目录；找不到返回 null。
         *
         * ## 为什么不能假定它就是 `modelDir()`
         *
         * 模型 zip 里有一个顶层目录（`vosk-model-small-cn-0.22/`），
         * 所以解压出来是 `modelDir()/vosk-model-small-cn-0.22/am/final.mdl`。
         *
         * 直接把 `modelDir()` 交给 Vosk 的后果（真机实测）：
         * ```text
         * Model(dir) 在那一层找不到 am/final.mdl → 抛异常
         *   → modelLoader 返回 null → AsrState.Failed
         *   → 孩子说什么都一个字都不出来
         * ```
         * ⚠️ 状态名是 `Failed` 而**不是** `NotConfigured` —— 这一行原来写的是后者。
         * 只有 `Failed` 会触发对话页的横幅（见 [VoskAsrProvider] 里那段说明），
         * 而当时正是**两个都错**：状态报错了一档，横幅也就不会出现。
         * 而且它**同时**让 `isInstalled()` 永远为 false（标记文件不在那一层），
         * 于是每次开始对话都重新解压 44MB —— 而状态栏还显示「已就绪」。
         *
         * 这是这个项目最怕的那种失败：**界面说没问题，功能一声不响**。
         *
         * ## 为什么是「去找」而不是「解压时剥掉顶层目录」
         *
         * 剥掉要靠压缩条目的顺序或命名约定去猜（流式解压时拿不到全部条目名）。
         * 而「模型在哪」本来就是一个可以查的事实，不需要猜。
         *
         * 只往**下找一层**，不递归：递归会让「assets 里放错了东西」
         * 变成「悄悄用了别的模型」，那种错更难查。
         *
         * 纯函数（只碰文件系统），因此可以直接单测。
         */
        fun locateModelDir(root: File): File? {
            if (File(root, MARKER_RELATIVE_PATH).isFile) return root
            return root.listFiles()
                ?.filter { it.isDirectory }
                ?.firstOrNull { File(it, MARKER_RELATIVE_PATH).isFile }
        }

        /**
         * 把压缩条目名解析成目标目录内的文件；越界返回 null。
         *
         * 纯函数，因此可以直接单测 —— zip slip 这种问题不该靠「读代码时注意」。
         *
         * ## 判定为什么是「严格位于其下」
         *
         * 前置的三条拒绝对付的是**显式**越界（绝对路径、盘符）。剩下唯一
         * 能越界的方式是 `..`，而它只能靠 canonical 之后比较前缀来发现。
         *
         * 比较用 `destCanonical.path + File.separator` 而不是光比 `destCanonical.path`：
         * 后者会把 `/data/model-evil` 这种**同前缀的兄弟目录**当成子路径放进来。
         *
         * 加分隔符之后，`candidate == destCanonical`（即条目名是 `.` 或 `foo/..`）
         * 就不再满足条件 —— 这是**故意**的：那种条目会让后续的写入作用在模型
         * 根目录上，虽然不是越界，但也不是我们要的。这条曾经写反过（把相等
         * 当成了接受条件），所以 `OnDeviceModelInstallerTest` 里专门钉了一条。
         */
        fun resolveSafely(dest: File, entryName: String): File? {
            if (entryName.isBlank()) return null
            // 绝对路径直接拒掉
            if (entryName.startsWith("/") || entryName.startsWith("\\")) return null
            // Windows 盘符形式
            if (entryName.length >= 2 && entryName[1] == ':') return null

            val destCanonical = dest.canonicalFile
            val candidate = File(destCanonical, entryName).canonicalFile
            val prefix = destCanonical.path + File.separator
            return if (candidate.path.startsWith(prefix)) candidate else null
        }
    }
}
