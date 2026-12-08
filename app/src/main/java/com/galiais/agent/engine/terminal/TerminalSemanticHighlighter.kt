package com.galiais.agent.engine.terminal

/**
 * 终端纯文本语义着色器（渲染态零侵入覆盖）：
 * - 仅针对未携带任何显式 ANSI 前/背景色的纯文本单元格生效（`fg == COLOR_DEFAULT && bg == COLOR_DEFAULT`）；
 * - 绝不干扰备用屏 TUI（vim/htop/tmux/less）或已由远端着色的 `ls`/`git`/`starship` 输出；
 * - 绝不修改终端缓冲数据，剪贴板复制与日志导出保持 100% 原始纯文本。
 */
enum class TerminalSemanticRole {
    PROMPT_ROOT,
    PROMPT_USER,
    PROMPT_HOST,
    PROMPT_PATH,
    PROMPT_SYMBOL,
    HEADING,
    KEY_LABEL,
    URL,
    IP_ADDR,
    FILE_PATH,
    METRIC,
    STATUS_OK,
    STATUS_WARN,
    STATUS_ERROR,
    MUTED_META,
}

data class TerminalSemanticSpan(
    val startCol: Int,
    val endCol: Int,
    val role: TerminalSemanticRole,
    val bold: Boolean = false,
    val underline: Boolean = false,
)

object TerminalSemanticHighlighter {
    private val PROMPT_RE = Regex(
        """^(\s*)([A-Za-z0-9._-]+)@([A-Za-z0-9._-]+):([^#$>\s][^#$>]*)([#$])(?:\s|$)""",
    )
    private val URL_RE = Regex("""https?://[^\s"'<>()\[\]{}]+""")
    private val IPV4_RE = Regex("""(?<![\d.])(?:(?:25[0-5]|2[0-4]\d|1?\d\d?)\.){3}(?:25[0-5]|2[0-4]\d|1?\d\d?)(?::\d{1,5})?(?![\d.])""")
    private val PATH_RE = Regex("""(?<![A-Za-z0-9_:])(?:/(?:[A-Za-z0-9._+\-]+/)+[A-Za-z0-9._+\-]+|/(?:etc|var|usr|opt|home|root|tmp|proc|sys|dev|srv|mnt|run)\b)""")
    private val METRIC_RE = Regex("""(?<![A-Za-z0-9_./:-])\d+(?:\.\d+)?(?:\s?(?:%|°?[CF]\b|[KMGTPE]i?[Bb]\b|ms\b|s\b|Hz\b))""")
    private val ERROR_BANNER_RE = Regex("""\*\*\*[^*\n]{4,64}\*\*\*""")
    private val ERROR_WORD_RE = Regex("""\b(?:ERROR|FATAL|CRITICAL|FAILED|FAIL|PANIC|EXCEPTION|DENIED|REFUSED|TIMEOUT|OOM)\b""", RegexOption.IGNORE_CASE)
    private val WARN_WORD_RE = Regex("""\b(?:WARN|WARNING|DEPRECATED|CAUTION|RESTART REQUIRED|SECURITY UPDATES?)\b""", RegexOption.IGNORE_CASE)
    private val OK_WORD_RE = Regex("""\b(?:OK|PASS|PASSED|SUCCESS|ACTIVE|RUNNING|READY|ENABLED|HEALTHY|LISTENING|CONNECTED)\b""")
    private val KV_LABEL_RE = Regex("""(?:^|\s{2,})(?:\*\s+)?([A-Z][A-Za-z0-9 /._-]{2,26}:)(?=\s)""")
    private val HEADING_RE = Regex("""^\s*Welcome to .+$""")
    private val LAST_LOGIN_RE = Regex("""^\s*(?:Last login:|System information as of ).+$""")

    /** 解析单行纯文本，返回按列区间的轻量语义高亮表（同列不重叠，高优先级先占位）。 */
    fun analyzeRow(row: TerminalRow): List<TerminalSemanticSpan> {
        val (text, startCols, endCols) = row.toStringWithColMap()
        if (text.isBlank() || startCols.isEmpty()) return emptyList()
        return analyzeText(text, startCols, endCols)
    }

    internal fun analyzeText(
        text: String,
        startCols: IntArray,
        endCols: IntArray,
    ): List<TerminalSemanticSpan> {
        if (text.isBlank() || startCols.isEmpty()) return emptyList()
        val spans = ArrayList<TerminalSemanticSpan>(8)
        val claimed = BooleanArray(text.length)

        fun claim(range: IntRange, role: TerminalSemanticRole, bold: Boolean = false, underline: Boolean = false) {
            val s = range.first.coerceIn(0, text.lastIndex)
            val e = range.last.coerceIn(s, text.lastIndex)
            for (i in s..e) if (claimed[i]) return
            for (i in s..e) claimed[i] = true
            val sc = startCols[s.coerceIn(0, startCols.lastIndex)]
            val ec = endCols[e.coerceIn(0, endCols.lastIndex)]
            spans.add(TerminalSemanticSpan(sc, ec, role, bold = bold, underline = underline))
        }
        fun sortedResult(): List<TerminalSemanticSpan> {
            if (spans.size > 1) spans.sortBy { it.startCol }
            return spans
        }

        // 1. 经典 Linux / SSH Shell 提示符（如 root@host:~# / ubuntu@box:/srv$）
        PROMPT_RE.find(text)?.let { m ->
            val userG = m.groups[2]
            val hostG = m.groups[3]
            val pathG = m.groups[4]
            val symG = m.groups[5]
            if (userG != null && hostG != null && pathG != null && symG != null) {
                val isRoot = userG.value == "root"
                claim(userG.range, if (isRoot) TerminalSemanticRole.PROMPT_ROOT else TerminalSemanticRole.PROMPT_USER, bold = true)
                val atPos = userG.range.last + 1
                if (atPos in text.indices) claim(atPos..atPos, TerminalSemanticRole.MUTED_META)
                claim(hostG.range, TerminalSemanticRole.PROMPT_HOST, bold = true)
                val colonPos = hostG.range.last + 1
                if (colonPos in text.indices) claim(colonPos..colonPos, TerminalSemanticRole.MUTED_META)
                claim(pathG.range, TerminalSemanticRole.PROMPT_PATH, bold = true)
                claim(symG.range, TerminalSemanticRole.PROMPT_SYMBOL, bold = true)
            }
            return sortedResult()
        }

        // 2. 醒目横幅告警（如 *** System restart required ***）
        for (m in ERROR_BANNER_RE.findAll(text)) {
            claim(m.range, TerminalSemanticRole.STATUS_WARN, bold = true)
        }

        // 3. 欢迎头 / 元信息行（如 Welcome to Ubuntu... / Last login:...）
        if (HEADING_RE.matches(text)) {
            claim(text.indices, TerminalSemanticRole.HEADING, bold = true)
            return sortedResult()
        }
        if (LAST_LOGIN_RE.matches(text)) {
            // 保留行内 IP 地址高亮，其余柔和弱化
            for (m in IPV4_RE.findAll(text)) {
                claim(m.range, TerminalSemanticRole.IP_ADDR)
            }
            var runStart = -1
            for (i in text.indices) {
                if (!claimed[i]) {
                    if (runStart < 0) runStart = i
                } else if (runStart >= 0) {
                    claim(runStart until i, TerminalSemanticRole.MUTED_META)
                    runStart = -1
                }
            }
            if (runStart >= 0) claim(runStart..text.lastIndex, TerminalSemanticRole.MUTED_META)
            return sortedResult()
        }

        // 4. URL（视觉提示可点按跳转）
        if (text.contains("://")) {
            for (m in URL_RE.findAll(text)) {
                claim(m.range, TerminalSemanticRole.URL, underline = true)
            }
        }

        // 5. IPv4 地址与端口
        if (text.indexOf('.') >= 0) {
            for (m in IPV4_RE.findAll(text)) {
                claim(m.range, TerminalSemanticRole.IP_ADDR)
            }
        }

        // 6. 严重状态词（错误 / 警告 / 成功）
        for (m in ERROR_WORD_RE.findAll(text)) {
            claim(m.range, TerminalSemanticRole.STATUS_ERROR, bold = true)
        }
        for (m in WARN_WORD_RE.findAll(text)) {
            claim(m.range, TerminalSemanticRole.STATUS_WARN, bold = true)
        }
        for (m in OK_WORD_RE.findAll(text)) {
            claim(m.range, TerminalSemanticRole.STATUS_OK, bold = true)
        }

        // 7. MOTD / 系统状态键值对标签（如 System load:, Memory usage:, Documentation:）
        if (text.indexOf(':') >= 0) {
            for (m in KV_LABEL_RE.findAll(text)) {
                m.groups[1]?.let { label ->
                    claim(label.range, TerminalSemanticRole.KEY_LABEL)
                }
            }
        }

        // 8. 绝对文件路径（如 /var/log/unattended-upgrades/unattended-upgrades.log）
        if (text.indexOf('/') >= 0) {
            for (m in PATH_RE.findAll(text)) {
                claim(m.range, TerminalSemanticRole.FILE_PATH)
            }
        }

        // 9. 带单位的数值与百分比（如 7.7%, 196.49GB, 19.9 C, 0%）
        for (m in METRIC_RE.findAll(text)) {
            claim(m.range, TerminalSemanticRole.METRIC)
        }

        return sortedResult()
    }

    /** 将语义角色映射到当前主题的和谐色值（深浅主题均保持自然舒适对比度）。 */
    fun resolveRoleArgb(role: TerminalSemanticRole, scheme: TerminalColorScheme): Int {
        val light = scheme.isLight
        val ansi = scheme.ansi16
        return when (role) {
            TerminalSemanticRole.PROMPT_ROOT -> if (light) ansi[1] else ansi[9]
            TerminalSemanticRole.PROMPT_USER -> if (light) ansi[2] else ansi[10]
            TerminalSemanticRole.PROMPT_HOST -> if (light) ansi[6] else ansi[14]
            TerminalSemanticRole.PROMPT_PATH -> if (light) ansi[4] else ansi[12]
            TerminalSemanticRole.PROMPT_SYMBOL -> if (light) ansi[3] else ansi[11]
            TerminalSemanticRole.HEADING -> if (light) ansi[15] else ansi[15]
            TerminalSemanticRole.KEY_LABEL -> TerminalStyle.blendArgb(
                if (light) ansi[6] else ansi[7],
                scheme.background,
                if (light) 0.85f else 0.78f,
            )
            TerminalSemanticRole.URL -> if (light) ansi[4] else ansi[14]
            TerminalSemanticRole.IP_ADDR -> if (light) ansi[6] else ansi[14]
            TerminalSemanticRole.FILE_PATH -> if (light) ansi[4] else ansi[12]
            TerminalSemanticRole.METRIC -> if (light) ansi[3] else ansi[11]
            TerminalSemanticRole.STATUS_OK -> if (light) ansi[2] else ansi[10]
            TerminalSemanticRole.STATUS_WARN -> if (light) ansi[3] else ansi[11]
            TerminalSemanticRole.STATUS_ERROR -> if (light) ansi[1] else ansi[9]
            TerminalSemanticRole.MUTED_META -> TerminalStyle.blendArgb(scheme.foreground, scheme.background, 0.64f)
        }
    }
}
