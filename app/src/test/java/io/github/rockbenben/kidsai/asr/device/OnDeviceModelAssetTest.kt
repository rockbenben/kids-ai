package io.github.rockbenben.kidsai.asr.device

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.zip.ZipInputStream

/**
 * 真实 assets 里的模型压缩包**结构**是否和安装器的假设一致。
 *
 * ## 为什么单独钉这一条
 *
 * 真机上踩过一次：选了「本机识别」，孩子说什么都一个字都不出来，
 * 而设置页显示「本机模型已就绪」。根因就是这个压缩包里多了一层顶层目录，
 * 而安装器把**目标目录**当成了模型根目录（详见 [OnDeviceModelInstallTest]）。
 *
 * `OnDeviceModelInstallTest` 用假包验的是**逻辑**；这一条验的是
 * **我们实际打进去的那个包**。两者缺一不可 —— 只验逻辑的话，
 * 换一个模型（比如换成 `vosk-model-small-cn-0.3`）而结构变了，没人会发现。
 *
 * ## 为什么很快
 *
 * 只读条目的**名字**，一旦看到 `am/final.mdl` 就停，不去解压它的内容
 * （那个文件 16MB）。所以这条测试是毫秒级的，不会让整套测试变慢。
 */
@RunWith(AndroidJUnit4::class)
class OnDeviceModelAssetTest {

    private val context: android.content.Context
        get() = ApplicationProvider.getApplicationContext()

    /**
     * 读出压缩包里靠前的条目名，看到模型标记文件就停。
     *
     * @return 条目名列表；包不存在时返回 null
     */
    private fun readEntryNames(): List<String>? {
        val names = mutableListOf<String>()
        val input = runCatching { context.assets.open(OnDeviceModelInstaller.DEFAULT_ASSET_PATH) }
            .getOrNull() ?: return null

        input.use { stream ->
            ZipInputStream(stream.buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    names += entry.name
                    // 看到标记文件就够了 —— 再往后读就要解压 16MB 的模型了
                    if (entry.name.endsWith(MARKER)) break
                }
            }
        }
        return names
    }

    @Test
    fun `模型包在 assets 里`() {
        assumeTrue(
            "assets 里没有端侧模型 —— 先跑 ./tools/fetch-vosk-model.sh。" +
                "缺模型时构建不会失败，但这条测试没法验（跳过而不是失败）。",
            readEntryNames() != null,
        )
    }

    @Test
    fun `模型标记文件只比包根深一层 —— 深两层会让 Vosk 加载失败`() {
        val names = readEntryNames()
        assumeTrue("assets 里没有端侧模型，跳过", names != null)

        val marker = names!!.firstOrNull { it.endsWith(MARKER) }
        assertTrue(
            "压缩包里没有 $MARKER —— 这个包不是 Vosk 模型，装上去也识别不了。" +
                "实际条目：$names",
            marker != null,
        )

        // `am/final.mdl` 深 0 层；`<root>/am/final.mdl` 深 1 层。
        // 再深就不行了：`locateModelDir` 只往下找一层（刻意不递归）。
        val depth = marker!!.split('/').size - MARKER.split('/').size
        assertEquals(
            "模型标记文件比包根深了 $depth 层，而安装器只往下找一层。" +
                "要么改这个包，要么改 locateModelDir 的深度 —— 但**别改成递归**，" +
                "那会让「assets 里放错了东西」变成悄悄用了别的模型。实际路径：$marker",
            1,
            depth,
        )
    }

    @Test
    fun `顶层目录名与 DEFAULT_MODEL_DIR 一致 —— 换模型时这里会提醒你`() {
        val names = readEntryNames()
        assumeTrue("assets 里没有端侧模型，跳过", names != null)

        val marker = names!!.firstOrNull { it.endsWith(MARKER) } ?: return
        val root = marker.removeSuffix(MARKER).removeSuffix("/")

        assertEquals(
            "压缩包的顶层目录名和 OnDeviceModelInstaller.DEFAULT_MODEL_DIR 对不上。" +
                "路径本身不受影响（locateModelDir 是去找的，不靠名字），" +
                "但换了模型之后这个名字会误导人。",
            OnDeviceModelInstaller.DEFAULT_MODEL_DIR,
            root,
        )
    }

    private companion object {
        const val MARKER = "am/final.mdl"
    }
}
