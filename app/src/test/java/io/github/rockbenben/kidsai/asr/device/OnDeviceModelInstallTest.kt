package io.github.rockbenben.kidsai.asr.device

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 模型安装的**端到端**验证（解压 → 找到模型在哪 → 返回给 Vosk 的那个路径）。
 *
 * ## 为什么要专门起一组端到端测试
 *
 * 真机上踩过一次：**选了「本机识别」，孩子说什么都一个字都不出来**，
 * 而设置页显示「本机模型已就绪」。
 *
 * 根因是模型 zip 里有一个顶层目录 `vosk-model-small-cn-0.22/`，
 * 而安装器解压完直接把**目标目录**交给了 Vosk：
 *
 * ```text
 * 实际落盘   filesDir/vosk-model-small-cn-0.22/vosk-model-small-cn-0.22/am/final.mdl
 * 交给 Vosk  filesDir/vosk-model-small-cn-0.22          ← 高了一层
 *            → Model() 找不到 am/final.mdl，抛异常
 *            → modelLoader 返回 null → AsrState.NotConfigured
 *            → 一个字都不出来
 * ```
 *
 * 而它**同时**让 `isInstalled()` 永远为 false（标记文件也不在那一层），
 * 于是每次开始对话都重新解压 44MB —— 状态栏却还说「已就绪」。
 *
 * ## 为什么用内存里的小 zip 而不是真实的 44MB 模型
 *
 * 真实包跑一遍要几秒，放进每次都会跑的单元测试里太重。
 * 而这个 bug 的关键性质（**压缩包里有顶层目录**）用一个几字节的假包
 * 就能完整复现 —— 结构对了，逻辑就对了。
 *
 * 真实 assets 的结构另有 `OnDeviceModelAssetTest` 单独钉住。
 */
@RunWith(AndroidJUnit4::class)
class OnDeviceModelInstallTest {

    private val context: android.content.Context
        get() = ApplicationProvider.getApplicationContext()

    /** 造一个和真实模型同构的小 zip：所有条目都带同一个顶层目录。 */
    private fun zipWithRoot(root: String): ByteArray = zipOf(
        "$root/",
        "$root/am/",
        "$root/am/final.mdl",
        "$root/graph/",
        "$root/graph/HCLr.fst",
        "$root/conf/mfcc.conf",
    )

    private fun zipOf(vararg names: String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            names.forEach { name ->
                zip.putNextEntry(ZipEntry(name))
                if (!name.endsWith("/")) zip.write("model-bytes".toByteArray())
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun installer(archive: ByteArray, dirName: String = "test-model") =
        OnDeviceModelInstaller(
            context = context,
            modelDirName = dirName,
            openArchive = { archive.inputStream() },
        )

    /** 每次测试都从干净的状态开始（Robolectric 的 filesDir 在同一进程里是共享的）。 */
    private fun cleanFilesDir() {
        File(context.filesDir, "test-model").deleteRecursively()
        File(context.filesDir, "test-model.staging").deleteRecursively()
    }

    // -----------------------------------------------------------------------

    @Test
    fun `压缩包里有顶层目录时，返回的是真正装着模型的那一层`() = runTest {
        cleanFilesDir()
        val model = installer(zipWithRoot("test-model"))

        val dir = model.ensureInstalled()

        assertNotNull("必须装得上", dir)
        // 关键断言：返回的目录里**直接**躺着 am/final.mdl。
        // 交给 Vosk 的就是这个路径，它只会按这个路径去找。
        assertTrue(
            "返回的目录里必须直接有 am/final.mdl，实际是 ${dir!!.absolutePath}",
            File(dir, "am/final.mdl").isFile,
        )
        assertEquals(
            File(context.filesDir, "test-model/test-model").canonicalPath,
            dir.canonicalPath,
        )
    }

    @Test
    fun `装好之后重复调用不再解压，直接返回同一个目录`() = runTest {
        // ⚠️ 这一条才是守住「每次开始对话都重解压 44MB」的那道守卫。
        //
        // 它断言的是**压缩包只被打开一次** —— 也就是用户能感知的那个后果
        // （重解压 = 几秒卡顿 + 白耗电）。
        //
        // 这里曾经还有一条测试叫「装好之后 isInstalled 必须为 true ——
        // 否则每次对话都重解压 44MB」，而它断言的是一个**生产路径不调用**
        // 的包装函数（`isInstalled()` 已删）。名字声称的后果和它实际验的东西
        // 不是一回事 —— 那种测试会让人以为这块已经守住了。
        //
        // 数的是「打开压缩包」而不是「耗时」：耗时在测试里不稳定，
        // 而「有没有真的再解压一遍」是确定的。
        cleanFilesDir()
        var opens = 0
        val model = OnDeviceModelInstaller(
            context = context,
            modelDirName = "test-model",
            openArchive = {
                opens++
                zipWithRoot("test-model").inputStream()
            },
        )

        val first = model.ensureInstalled()
        val second = model.ensureInstalled()

        assertEquals("第二次不该再打开压缩包", 1, opens)
        assertEquals(first?.canonicalPath, second?.canonicalPath)
    }

    @Test
    fun `压缩包里没有顶层目录时也能正常工作`() = runTest {
        // 反向验证：不能为了修上一个 bug 就假定「一定多一层」。
        cleanFilesDir()
        val model = installer(zipOf("am/final.mdl", "conf/mfcc.conf"))

        val dir = model.ensureInstalled()

        assertNotNull(dir)
        assertTrue(File(dir!!, "am/final.mdl").isFile)
        assertEquals(
            File(context.filesDir, "test-model").canonicalPath,
            dir.canonicalPath,
        )
    }

    @Test
    fun `压缩包里没有模型文件时返回 null，而不是返回一个用不了的目录`() = runTest {
        // 返回一个「存在但没有模型」的目录是最坏的结果：状态栏会说「已就绪」，
        // 而 Vosk 加载时才发现不对 —— 那时用户已经看到「已就绪」了。
        cleanFilesDir()
        val model = installer(zipOf("readme.txt", "graph/HCLr.fst"))

        assertNull(model.ensureInstalled())
    }

    @Test
    fun `并发调用只会解压一次 —— 启动预装与第一次会话会真的重叠`() = runBlocking {
        // 两个调用点是真实存在的，而且会重叠：
        //   AppContainer 启动时预装   preinstallDeviceModel()
        //   第一次会话开始            VoskAsrProvider.prepareEngine()
        // 用户在解压完成前点了「开始」，两条路径就同时进来。
        //
        // 没有串行化的话，它们解压到**同一个临时目录**，后果不是「白干一次」：
        // 一个把「只解压了一半」的目录 rename 成正式目录，而
        // locateModelDir 恰好能找到 am/final.mdl（它排在前面）——
        // 于是 isInstalled() 为 true，模型却是残的，而后面每次启动都会跳过重装。
        cleanFilesDir()

        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        var opens = 0
        val model = OnDeviceModelInstaller(
            context = context,
            modelDirName = "test-model",
            openArchive = {
                synchronized(this) { opens++ }
                val now = inFlight.incrementAndGet()
                maxInFlight.updateAndGet { maxOf(it, now) }
                // 模拟解压耗时，把重叠窗口撑开 —— 没有它，串行化与否都可能碰巧看不出差别。
                Thread.sleep(50)
                inFlight.decrementAndGet()
                zipWithRoot("test-model").inputStream()
            },
        )

        val results = (1..8)
            .map { async(Dispatchers.Default) { model.ensureInstalled() } }
            .awaitAll()

        assertEquals(
            "同一时刻只能有一个在解压，实际最多同时 $maxInFlight 个",
            1,
            maxInFlight.get(),
        )
        assertEquals("后到的调用者应当直接拿到已装好的结果，而不是再解压一次", 1, opens)
        assertTrue(
            "每个调用者都必须拿到能用的目录",
            results.all { it != null && File(it, "am/final.mdl").isFile },
        )
        assertEquals(
            "所有调用者应当指向同一个目录",
            1,
            results.map { it!!.canonicalPath }.toSet().size,
        )
    }

    @Test
    fun `解压失败时不会留下半个模型目录`() = runTest {
        cleanFilesDir()
        val model = OnDeviceModelInstaller(
            context = context,
            modelDirName = "test-model",
            openArchive = { throw java.io.FileNotFoundException("assets 里没有这个包") },
        )

        assertNull(model.ensureInstalled())
        assertTrue(
            "失败之后不该留下临时目录，否则下次会看到「存在但不完整」的中间态",
            !File(context.filesDir, "test-model.staging").exists(),
        )
    }
}
