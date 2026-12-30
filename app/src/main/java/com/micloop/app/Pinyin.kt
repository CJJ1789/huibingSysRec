package com.micloop.app

import android.icu.text.Transliterator
import java.util.concurrent.ConcurrentHashMap

/**
 * 应用名拼音索引：支持「全拼」和「首字母」搜索。
 *
 * 逐字用系统 ICU 的 Han-Latin 规则转写（Android 5.0+），再转 ASCII 去声调：
 *   快手直播伴侣 → kuai shou zhi bo ban lv → 全拼 kuaishouzhibobanlv，首字母 kszbbl
 * 英文/数字按单词保留（Minecraft → minecraft / m）。
 */
object Pinyin {

    private val cache = ConcurrentHashMap<String, Pair<String, String>>()
    private val translit: Transliterator? by lazy {
        try {
            Transliterator.getInstance("Han-Latin; Latin-ASCII")
        } catch (_: Throwable) {
            null
        }
    }

    private fun isHan(ch: Char): Boolean {
        return try {
            Character.UnicodeScript.of(ch.code) == Character.UnicodeScript.HAN
        } catch (_: Throwable) {
            ch.code in 0x4E00..0x9FFF
        }
    }

    /** 返回 (全拼, 首字母)，均为小写。 */
    fun indexPath(label: String): Pair<String, String> {
        if (label.isEmpty()) return "" to ""
        cache[label]?.let { return it }
        val t = translit
        if (t == null) return label.lowercase() to label.lowercase()

        val full = StringBuilder()
        val initials = StringBuilder()
        val latin = StringBuilder()

        fun flushLatin() {
            if (latin.isEmpty()) return
            val w = latin.toString().lowercase()
            full.append(w)
            initials.append(w[0])
            latin.setLength(0)
        }

        for (ch in label) {
            when {
                isHan(ch) -> {
                    flushLatin()
                    val syl = try {
                        t.transliterate(ch.toString()).lowercase()
                            .filter { it.isLetterOrDigit() }
                    } catch (_: Throwable) {
                        ""
                    }
                    if (syl.isNotEmpty()) {
                        full.append(normalizeUmlaut(syl))
                        initials.append(syl[0])
                    }
                }
                ch.isLetterOrDigit() -> latin.append(ch)
                else -> flushLatin()
            }
        }
        flushLatin()

        val pair = full.toString() to initials.toString()
        cache[label] = pair
        return pair
    }

    /** ü 在不同输入法里会打成 v / u，统一成 u 方便匹配。 */
    fun normalizeUmlaut(s: String): String {
        return s.replace('ü', 'u').replace("u:", "u").replace('v', 'u')
    }

    /** 搜索用的规范化：小写、去空格和分隔符、统一 ü。 */
    fun canonical(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s.lowercase()) {
            if (ch.isLetterOrDigit()) sb.append(ch)
        }
        return normalizeUmlaut(sb.toString())
    }
}
