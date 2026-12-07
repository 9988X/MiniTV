package com.minitv.live

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.regex.Pattern

/**
 * 正则「ICU 兼容性」自检。
 *
 * 上一版真机验收崩在 `SourceDoctor` 的 `Regex("""\$\{[^}]*}""")` 上：
 * JVM 的 Pattern 允许结尾出现裸 `}`，Android 走的是 ICU 正则，直接在
 * object 静态初始化里抛 PatternSyntaxException → ExceptionInInitializerError → 应用闪退。
 *
 * 25 个单测全绿也发现不了，因为它们在 JVM 上跑。所以这里换个思路：
 * 不跑行为，而是**把源码里的正则字面量扫出来，检查语法在 ICU 下是否合法**。
 */
class RegexIcuTest {

    /** 扫 `Regex("""...""")` 这种字面量 */
    private val literal = Regex("Regex\\(\\s*\"\"\"([\\s\\S]*?)\"\"\"")

    @Test
    fun `源码里的正则字面量都要能被 Android 的 ICU 引擎接受`() {
        val root = File("src/main/java")
        assertTrue("找不到源码目录：${root.absolutePath}", root.isDirectory)

        val files = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("没有扫到源码文件", files.isNotEmpty())

        val problems = ArrayList<String>()
        var count = 0

        for (f in files) {
            val text = f.readText()
            for (m in literal.findAll(text)) {
                count++
                val pattern = m.groupValues[1]
                val line = text.substring(0, m.range.first).count { it == '\n' } + 1
                try {
                    Pattern.compile(pattern)
                } catch (e: Exception) {
                    problems.add("${f.name}:$line 连 JVM 都编译不过：${e.message}")
                    continue
                }
                icuUnsafe(pattern)?.let { problems.add("${f.name}:$line $it") }
            }
        }

        println("正则字面量自检：共 $count 条")
        assertTrue("源码里有 ICU 不合法的正则：\n" + problems.joinToString("\n"), problems.isEmpty())
        assertTrue("一条正则都没扫到，说明本测试已经失效", count > 0)
    }

    /**
     * 找出 Android/ICU 不接受的写法。
     *
     * 已知的坑：字符类之外的**裸** `}`（JVM 放过、ICU 报错）。
     * 注意 `{2,}` 这类量词的收尾 `}` 是合法的，要先整体跳过。
     */
    private fun icuUnsafe(pattern: String): String? {
        var inClass = false
        var i = 0
        while (i < pattern.length) {
            when (pattern[i]) {
                '\\' -> i++ // 跳过被转义的下一个字符
                '[' -> if (!inClass) inClass = true
                ']' -> if (inClass) inClass = false
                '{' -> if (!inClass) {
                    val m = QUANTIFIER.matchAt(pattern, i)
                    if (m != null) i += m.value.length - 1
                }
                '}' -> if (!inClass) {
                    return "字符类外出现裸 }，Android 会抛 PatternSyntaxException（要写成 \\}）"
                }
            }
            i++
        }
        return null
    }

    private companion object {
        /** `{2}`、`{2,}`、`{2,5}` 这类量词 */
        val QUANTIFIER = Regex("\\{\\d+(,\\d*)?}")
    }
}
