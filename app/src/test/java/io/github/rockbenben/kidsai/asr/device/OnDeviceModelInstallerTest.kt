package io.github.rockbenben.kidsai.asr.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 模型解压时的路径解析。
 *
 * 这一层守的是 **zip slip**：压缩条目名里带 `..` 时会写到目标目录之外。
 * 虽然这个 zip 是我们自己打的，但一个「能写到任意路径」的代码路径
 * 不该因为「我们的输入可信」而留着。
 *
 * 它是纯函数，所以可以直接测 —— 这类问题不该靠「读代码时注意」。
 */
class OnDeviceModelInstallerTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `普通条目解析到目标目录内`() {
        val dest = temp.newFolder("model")
        val file = OnDeviceModelInstaller.resolveSafely(dest, "am/final.mdl")

        assertNotNull(file)
        assertEquals(File(dest, "am/final.mdl").canonicalPath, file!!.canonicalPath)
    }

    @Test
    fun `顶层文件也解析到目标目录内`() {
        val dest = temp.newFolder("model")
        val file = OnDeviceModelInstaller.resolveSafely(dest, "README")

        assertNotNull(file)
        assertEquals(File(dest, "README").canonicalPath, file!!.canonicalPath)
    }

    @Test
    fun `带上级目录的条目被拒掉 —— 这就是 zip slip`() {
        val dest = temp.newFolder("model")

        assertNull(OnDeviceModelInstaller.resolveSafely(dest, "../evil.txt"))
        assertNull(OnDeviceModelInstaller.resolveSafely(dest, "am/../../evil.txt"))
        assertNull(OnDeviceModelInstaller.resolveSafely(dest, "a/b/../../../evil.txt"))
    }

    @Test
    fun `绝对路径被拒掉`() {
        val dest = temp.newFolder("model")

        assertNull(OnDeviceModelInstaller.resolveSafely(dest, "/etc/passwd"))
        assertNull(OnDeviceModelInstaller.resolveSafely(dest, "\\windows\\system32"))
    }

    @Test
    fun `盘符形式的路径被拒掉`() {
        // Windows 风格：`C:evil.txt` 会被当成「C 盘当前目录下的 evil.txt」，
        // 而那不在目标目录里。
        val dest = temp.newFolder("model")

        assertNull(OnDeviceModelInstaller.resolveSafely(dest, "C:evil.txt"))
        assertNull(OnDeviceModelInstaller.resolveSafely(dest, "D:/evil.txt"))
    }

    @Test
    fun `空条目名被拒掉`() {
        val dest = temp.newFolder("model")

        assertNull(OnDeviceModelInstaller.resolveSafely(dest, ""))
        assertNull(OnDeviceModelInstaller.resolveSafely(dest, "   "))
    }

    @Test
    fun `指向目标目录本身的条目被拒掉`() {
        // 解析成目录本身的话，后续的 mkdirs/write 会作用在模型根目录上 ——
        // 不是越界，但也不是我们想要的。
        val dest = temp.newFolder("model")

        assertNull(OnDeviceModelInstaller.resolveSafely(dest, "."))
        assertNull(OnDeviceModelInstaller.resolveSafely(dest, "./"))
    }

    @Test
    fun `合法的深层目录不会被误拒`() {
        // 反向验证：拦得太狠会把正常条目也拦掉，那样模型装不上。
        val dest = temp.newFolder("model")

        for (name in listOf(
            "am/final.mdl",
            "graph/phones/word_boundary.int",
            "ivector/online_cmvn.conf",
            "conf/mfcc.conf",
        )) {
            assertNotNull("合法条目被误拒：$name", OnDeviceModelInstaller.resolveSafely(dest, name))
        }
    }

    // -----------------------------------------------------------------------
    // 模型到底在哪一层
    // -----------------------------------------------------------------------

    /** 在 [dir] 里放上模型标记文件，让它看起来像一个模型目录。 */
    private fun markAsModel(dir: File): File {
        File(dir, "am").mkdirs()
        File(dir, "am/final.mdl").writeText("x")
        return dir
    }

    @Test
    fun `模型就在目标目录里时，直接用它`() {
        val root = temp.newFolder("model")
        markAsModel(root)

        assertEquals(
            root.canonicalPath,
            OnDeviceModelInstaller.locateModelDir(root)?.canonicalPath,
        )
    }

    @Test
    fun `目标目录里只有一个子目录装着模型时，用那个子目录 —— 真机踩过的坑`() {
        // 模型 zip 里有一个顶层目录 `vosk-model-small-cn-0.22/`，所以解压出来
        // 比预期深一层。直接把目标目录交给 Vosk 的后果是：它在那一层找不到
        // am/final.mdl，构造 Model 抛异常，**识别一个字都没有**，
        // 而状态栏还显示「已就绪」。
        val root = temp.newFolder("model")
        val nested = markAsModel(File(root, "vosk-model-small-cn-0.22"))

        assertEquals(
            nested.canonicalPath,
            OnDeviceModelInstaller.locateModelDir(root)?.canonicalPath,
        )
    }

    @Test
    fun `只往下找一层，不递归 —— 免得「assets 里放错了东西」变成悄悄用了别的模型`() {
        val root = temp.newFolder("model")
        markAsModel(File(root, "a/b"))

        assertNull(OnDeviceModelInstaller.locateModelDir(root))
    }

    @Test
    fun `找不到 am-final-mdl 就是没装好`() {
        val root = temp.newFolder("model")
        File(root, "vosk-model-small-cn-0.22/graph").mkdirs()

        assertNull(OnDeviceModelInstaller.locateModelDir(root))
    }

    @Test
    fun `目标目录不存在时不抛异常`() {
        assertNull(OnDeviceModelInstaller.locateModelDir(File(temp.root, "does-not-exist")))
    }
}
