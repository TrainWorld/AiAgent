package com.example.aiagent.ui.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.sp

/**
 * AI 回复消息气泡，支持基础 Markdown 渲染。
 *
 * 支持的 Markdown 语法：
 * - ```代码块```（等宽字体 + 背景色，语言标记不显示）
 * - `行内代码`
 * - **粗体**
 * - *斜体*
 * - # 标题（加大字号）
 *
 * 与早期实现不同，这里会**移除标记符号本身**（`**`、`` ` ``、`#`），
 * 而不是只在原文上叠样式，因此用户看到的是渲染后的文本而不是源码。
 * 列表、表格、链接等语法按原样保留。
 */
@Composable
fun AiMarkdownText(
    text: String,
    modifier: Modifier = Modifier,
) {
    // 缓存解析结果，仅在 text 变化（流式 token）时重新解析
    val annotated = remember(text) { buildMarkdownAnnotatedString(text) }
    Text(
        text = annotated,
        modifier = modifier,
        color = MaterialTheme.colorScheme.onSecondaryContainer,
    )
}

// ──────────────────── Markdown 解析 ────────────────────

private val CODE_BLOCK_BG = Color(0x22888888)
private val INLINE_CODE_BG = Color(0x16888888)
private val HEADER_REGEX = Regex("^(#{1,6})\\s+(.+?)\\s*#*\\s*$")

private fun buildMarkdownAnnotatedString(text: String): AnnotatedString {
    if (text.isEmpty()) return AnnotatedString(text)
    return buildAnnotatedString {
        // 用 ``` 把正文切成「普通文本 / 代码块」交替的片段；未闭合的围栏按代码块处理
        text.split("```").forEachIndexed { index, segment ->
            if (index % 2 == 1) {
                // 代码块首行是语言标记（如 ```kotlin），不展示
                val firstNewline = segment.indexOf('\n')
                val code = if (firstNewline >= 0) segment.substring(firstNewline + 1) else segment
                withStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                        background = CODE_BLOCK_BG,
                    )
                ) {
                    append(code.trimEnd('\n'))
                }
            } else {
                appendInlineSegments(segment)
            }
        }
    }
}

/** 逐行处理普通文本片段（标题按行识别，行内样式逐行解析） */
private fun AnnotatedString.Builder.appendInlineSegments(text: String) {
    var start = 0
    while (start <= text.length) {
        val newline = text.indexOf('\n', start)
        val end = if (newline >= 0) newline else text.length
        appendInlineLine(text.substring(start, end))
        if (newline < 0) break
        append('\n')
        start = newline + 1
    }
}

private fun AnnotatedString.Builder.appendInlineLine(line: String) {
    val header = HEADER_REGEX.matchEntire(line.trim())
    if (header != null) {
        val level = header.groupValues[1].length
        val content = header.groupValues[2]
        val fontSize = when (level) {
            1 -> 22.sp
            2 -> 20.sp
            3 -> 18.sp
            else -> 16.sp
        }
        withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = fontSize)) {
            append(content)
        }
        return
    }
    appendInlineText(line)
}

/** 解析一行里的行内代码、粗体、斜体，并按顺序拼接去掉标记后的文本 */
private fun AnnotatedString.Builder.appendInlineText(line: String) {
    var i = 0
    while (i < line.length) {
        val codePos = line.indexOf('`', i)
        val boldPos = line.indexOf("**", i)
        val italicPos = indexOfItalicMarker(line, i)

        val next = listOf(codePos, boldPos, italicPos)
            .filter { it >= 0 }
            .minOrNull() ?: -1
        if (next < 0) {
            append(line.substring(i))
            return
        }
        if (next > i) append(line.substring(i, next))

        when (next) {
            codePos -> {
                val close = line.indexOf('`', next + 1)
                if (close > next) {
                    withStyle(
                        SpanStyle(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp,
                            background = INLINE_CODE_BG,
                        )
                    ) {
                        append(line.substring(next + 1, close))
                    }
                    i = close + 1
                } else {
                    append(line.substring(next))
                    return
                }
            }

            boldPos -> {
                val close = line.indexOf("**", next + 2)
                if (close >= next + 2) {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                        append(line.substring(next + 2, close))
                    }
                    i = close + 2
                } else {
                    append(line.substring(next))
                    return
                }
            }

            else -> {
                val close = indexOfItalicMarker(line, next + 1)
                if (close > next + 1) {
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                        append(line.substring(next + 1, close))
                    }
                    i = close + 1
                } else {
                    append(line.substring(next))
                    return
                }
            }
        }
    }
}

/** 找一个不与 ** 相邻的单个 *（用于斜体标记） */
private fun indexOfItalicMarker(text: String, from: Int): Int {
    var i = from
    while (i < text.length) {
        val pos = text.indexOf('*', i)
        if (pos < 0) return -1
        val prevStar = pos > 0 && text[pos - 1] == '*'
        val nextStar = pos + 1 < text.length && text[pos + 1] == '*'
        if (!prevStar && !nextStar) return pos
        i = pos + 1
    }
    return -1
}
