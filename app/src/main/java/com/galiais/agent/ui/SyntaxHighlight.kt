package com.galiais.agent.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * 面向深色代码块与文件预览的轻量多语言语法高亮器（GitHub Dark 风格配色，零第三方依赖，内置 LRU 缓存避免列表滚动重复分词）。
 * 支持 Kotlin/Java/JS/TS/Python/Rust/Go/C/C++/Shell/JSON/YAML/SQL/HTML/CSS 及 CustomSyntaxLoader 声明式扩展/用户自定义语法。
 */
object SyntaxHighlight {
    private data class CacheEntry(val code: String, val lang: String, val paletteHash: Int, val styled: AnnotatedString)
    private const val MAX_CACHE_ENTRIES = 192
    private val userGrammarsRef = AtomicReference<List<CustomSyntaxGrammar>>(emptyList())
    private val cache = object : LinkedHashMap<Int, CacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, CacheEntry>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    /** 刷新用户自定义语法目录并清空高亮缓存，使导入或编辑的 JSON 语法立即生效。 */
    fun reloadCustomGrammars(dirs: List<File>): List<CustomSyntaxGrammar> {
        val loaded = runCatching { CustomSyntaxLoader.loadUserGrammars(dirs) }.getOrDefault(emptyList())
        userGrammarsRef.set(loaded)
        synchronized(cache) { cache.clear() }
        return loaded
    }

    fun userCustomGrammars(): List<CustomSyntaxGrammar> = userGrammarsRef.get()

    fun allCustomGrammars(): List<CustomSyntaxGrammar> {
        val user = userGrammarsRef.get()
        val userIds = user.mapTo(HashSet()) { it.id.lowercase() }
        return user + CustomSyntaxLoader.builtInGrammars.filter { it.id.lowercase() !in userIds }
    }

    private fun resolveCustomGrammarById(lang: String): CustomSyntaxGrammar? {
        if (lang.isEmpty()) return null
        val user = userGrammarsRef.get()
        user.firstOrNull { it.id.equals(lang, ignoreCase = true) || lang in it.extensions }?.let { return it }
        return CustomSyntaxLoader.builtInGrammars.firstOrNull { it.id.equals(lang, ignoreCase = true) || lang in it.extensions }
    }

    private fun normalizedLang(language: String?): String =
        language?.trim()?.lowercase()?.substringBefore(' ') ?: ""

    private fun cacheKey(code: String, lang: String, palHash: Int): Int =
        ((code.hashCode() * 31 + code.length) * 31 + lang.hashCode()) * 31 + palHash

    /** 零开销同步命中缓存，避免 LazyColumn 滑回已高亮代码块时再走异步帧造成高度跳动。 */
    fun peekCached(code: String, language: String?, palette: CodePalette = CodePalettes.githubDark): AnnotatedString? {
        if (code.length > 40_000) return AnnotatedString(code, SpanStyle(color = palette.ink))
        val lang = normalizedLang(language)
        val palHash = palette.hashCode()
        val hit = synchronized(cache) { cache[cacheKey(code, lang, palHash)] } ?: return null
        return if (hit.lang == lang && hit.paletteHash == palHash && hit.code == code) hit.styled else null
    }

    private val commonKeywords = setOf(
        "fun", "val", "var", "class", "object", "interface", "enum", "sealed", "data", "private", "public", "internal", "protected",
        "override", "suspend", "inline", "companion", "import", "package", "return", "if", "else", "when", "for", "while", "do",
        "try", "catch", "finally", "throw", "null", "true", "false", "this", "super", "is", "in", "as", "by", "init", "break", "continue",
        "function", "const", "let", "async", "await", "export", "default", "from", "new", "typeof", "instanceof", "switch", "case",
        "def", "lambda", "with", "yield", "pass", "None", "True", "False", "and", "or", "not", "elif", "except", "raise", "global", "nonlocal",
        "fn", "pub", "mut", "struct", "impl", "trait", "match", "use", "mod", "crate", "self", "Self", "where", "ref", "move",
        "func", "go", "defer", "chan", "select", "range", "type", "map", "make", "static", "void", "final", "abstract", "extends", "implements",
        "SELECT", "FROM", "WHERE", "INSERT", "INTO", "VALUES", "UPDATE", "SET", "DELETE", "CREATE", "TABLE", "INDEX", "JOIN", "LEFT", "ON", "ORDER", "GROUP", "BY", "LIMIT",
        "fi", "then", "elif", "esac", "done", "local", "export", "exec", "test", "echo", "printf", "exit",
    )

    private val hashCommentLangs = setOf(
        "py", "python", "sh", "bash", "zsh", "fish", "shell", "yaml", "yml", "toml",
        "rb", "ruby", "dockerfile", "makefile", "cmake", "ini", "conf", "cfg", "properties", "env", "r", "pl", "perl", "ps1", "powershell",
    )

    private val nestedBlockCommentLangs = setOf("kt", "kotlin", "rs", "rust", "swift")
    private val markupLangs = setOf("xml", "html", "htm", "svg", "vue", "svelte", "jsx", "tsx")
    private val kvLineLangs = setOf("yaml", "yml", "toml", "ini", "conf", "cfg", "properties", "env")
    private val preprocessorLangs = setOf("c", "cpp", "cc", "cxx", "h", "hpp", "objc", "cs", "csharp")
    private val dollarTemplateLangs = setOf("kt", "kotlin", "dart", "groovy", "gradle")
    private val sqlKeywords = setOf(
        "select", "from", "where", "insert", "into", "values", "update", "set", "delete", "create",
        "table", "index", "join", "left", "right", "inner", "outer", "on", "order", "group", "by",
        "limit", "offset", "having", "distinct", "as", "and", "or", "not", "null", "is", "in",
        "primary", "key", "foreign", "references", "cascade", "restrict", "alter", "drop", "union", "all",
    )
    private val extraLangKeywords = setOf(
        "yield", "async", "await", "export", "import", "module", "namespace", "using", "virtual", "constexpr",
        "template", "typename", "nullptr", "sizeof", "typedef", "union", "extern", "volatile", "register",
        "guard", "protocol", "extension", "associatedtype", "fileprivate", "mutating", "throws", "rethrows",
        "defer", "fallthrough", "typealias", "lateinit", "crossinline", "noinline", "reified", "vararg",
        "infix", "operator", "tailrec", "expect", "actual", "value", "record", "permits", "synchronized",
    )

    fun languageFromPath(path: String): String? {
        val user = userGrammarsRef.get()
        if (user.isNotEmpty()) {
            CustomSyntaxLoader.resolveGrammarForPath(path, user)
                ?.takeIf { g -> user.any { it.id == g.id } }
                ?.let { return it.id.lowercase() }
        }
        val fileName = path.substringAfterLast('/').lowercase()
        when (fileName) {
            "dockerfile" -> return "dockerfile"
            "makefile", "gnumakefile" -> return "makefile"
            "cmakelists.txt" -> return "cmake"
            "build.prop", "hosts", "fstab", "resolv.conf" -> return "conf"
        }
        return when (path.substringAfterLast('.', "").lowercase()) {
            "kt", "kts" -> "kotlin"
            "java" -> "java"
            "js", "mjs", "cjs" -> "javascript"
            "ts", "tsx", "jsx" -> "typescript"
            "py" -> "python"
            "rs" -> "rust"
            "go" -> "go"
            "c", "h", "cpp", "cc", "cxx", "hpp" -> "c"
            "cs" -> "csharp"
            "swift" -> "swift"
            "dart" -> "dart"
            "php" -> "php"
            "rb" -> "ruby"
            "lua" -> "lua"
            "groovy", "gradle" -> "groovy"
            "sh", "bash", "zsh", "fish" -> "bash"
            "ps1" -> "powershell"
            "json", "jsonc" -> "json"
            "yml", "yaml" -> "yaml"
            "toml" -> "toml"
            "ini", "conf", "cfg", "properties", "env", "service", "rules" -> "conf"
            "xml", "html", "htm", "svg", "vue", "svelte" -> "xml"
            "css", "scss", "less" -> "css"
            "sql" -> "sql"
            "graphql", "gql" -> "graphql"
            "proto" -> "proto"
            "tex", "bib" -> "latex"
            "diff", "patch" -> "diff"
            "md", "markdown" -> "markdown"
            "log" -> "log"
            else -> CustomSyntaxLoader.resolveGrammarForPath(path, emptyList())?.id?.lowercase()
        }
    }

    /**
     * 窗口化语法高亮（突破 40KB 硬限制至 350KB）：
     * - <= 40KB：全文走缓存高亮；
     * - 40KB..350KB：仅高亮可视区附近行对齐切片（约 36KB），前后区保持纯色，严格保持字符索引 1:1 对应；
     * - > 350KB：退化为纯色以避免低端设备掉帧。
     */
    fun highlightWindowed(
        code: String,
        language: String?,
        palette: CodePalette = CodePalettes.githubDark,
        visibleStartChar: Int = 0,
        visibleEndChar: Int = 36_000,
    ): AnnotatedString {
        if (code.length <= 40_000) return highlight(code, language, palette)
        if (code.length > 350_000) return AnnotatedString(code, SpanStyle(color = palette.ink))
        val maxWindow = 36_000
        val rawStart = visibleStartChar.coerceIn(0, code.length)
        val rawEnd = visibleEndChar.coerceIn(rawStart, (rawStart + maxWindow).coerceAtMost(code.length))
        // 对齐到完整行边界，防止切在注释/字符串中间导致高亮错位
        val winStart = if (rawStart == 0) 0 else code.lastIndexOf('\n', rawStart - 1).let { if (it < 0) 0 else it + 1 }
        val winEnd = if (rawEnd >= code.length) code.length else code.indexOf('\n', rawEnd).let { if (it < 0) code.length else it }
        val clampedEnd = minOf(winEnd, winStart + maxWindow).coerceAtLeast(winStart)
        val slice = code.substring(winStart, clampedEnd)
        val styledSlice = highlight(slice, language, palette)
        return buildAnnotatedString {
            if (winStart > 0) {
                append(code.substring(0, winStart))
                addStyle(SpanStyle(color = palette.ink), 0, winStart)
            }
            append(styledSlice)
            if (clampedEnd < code.length) {
                val tailStart = length
                append(code.substring(clampedEnd))
                addStyle(SpanStyle(color = palette.ink), tailStart, length)
            }
        }
    }

    fun highlight(
        code: String,
        language: String?,
        palette: CodePalette = CodePalettes.githubDark,
        cacheResult: Boolean = true,
    ): AnnotatedString {
        val plainColor = palette.ink
        val commentColor = palette.comment
        val stringColor = palette.string
        val keywordColor = palette.keyword
        val numberColor = palette.number
        val typeColor = palette.type
        val functionColor = palette.function
        val keyColor = palette.key
        // 超长文本不做逐词高亮，避免主线程卡顿。
        if (code.length > 40_000) return AnnotatedString(code, SpanStyle(color = plainColor))
        val lang = normalizedLang(language)
        val palHash = palette.hashCode()
        val key = cacheKey(code, lang, palHash)
        synchronized(cache) { cache[key] }?.let { hit ->
            if (hit.lang == lang && hit.paletteHash == palHash && hit.code == code) return hit.styled
        }
        val customGrammar = resolveCustomGrammarById(lang)
        if (customGrammar != null && (
                userGrammarsRef.get().any { it.id.equals(customGrammar.id, ignoreCase = true) } ||
                    lang !in setOf("diff", "patch")
                )
        ) {
            val styled = highlightWithCustomGrammar(code, customGrammar, palette)
            if (cacheResult) {
                synchronized(cache) { cache[key] = CacheEntry(code, lang, palHash, styled) }
            }
            return styled
        }
        val isJson = lang == "json"
        val isHash = lang in hashCommentLangs
        val isDiff = lang == "diff" || lang == "patch"
        val isMarkup = lang in markupLangs
        val isKvLine = lang in kvLineLangs
        val isNestedBlock = lang in nestedBlockCommentLangs
        val isPreprocessor = lang in preprocessorLangs
        val isDollarTemplate = lang in dollarTemplateLangs
        val isKotlinRaw = lang == "kt" || lang == "kotlin"
        val result = buildAnnotatedString {
            append(code)
            addStyle(SpanStyle(color = plainColor), 0, code.length)
            val n = code.length
            if (isDiff) {
                var lineStart = 0
                while (lineStart < n) {
                    val lineEnd = code.indexOf('\n', lineStart).let { if (it < 0) n else it }
                    val style = when {
                        code.startsWith("@@", lineStart) -> SpanStyle(color = functionColor, fontWeight = FontWeight.Medium)
                        code.startsWith("+++", lineStart) || code.startsWith("---", lineStart) ||
                            code.startsWith("diff ", lineStart) || code.startsWith("index ", lineStart) ->
                            SpanStyle(color = typeColor, fontWeight = FontWeight.Medium)
                        lineStart < lineEnd && code[lineStart] == '+' -> SpanStyle(color = stringColor)
                        lineStart < lineEnd && code[lineStart] == '-' -> SpanStyle(color = keywordColor)
                        else -> null
                    }
                    if (style != null) addStyle(style, lineStart, lineEnd)
                    lineStart = if (lineEnd < n) lineEnd + 1 else n
                }
            } else {
                var i = 0
                var atLineStart = true
                while (i < n) {
                    val c = code[i]
                    if (c == '\n') {
                        atLineStart = true
                        i++
                        continue
                    }
                    if (c == ' ' || c == '\t' || c == '\r') {
                        i++
                        continue
                    }
                    // YAML / TOML / INI / Conf 行首键高亮（单次前瞻，严格 O(n)）
                    if (isKvLine && atLineStart) {
                        if ((lang == "yaml" || lang == "yml") && c == '-' && (i + 1 >= n || code[i + 1] == ' ' || code[i + 1] == '\t')) {
                            i++
                            continue
                        }
                        if (c == '[' && (lang == "toml" || lang == "ini" || lang == "conf" || lang == "cfg")) {
                            val close = code.indexOf(']', i + 1)
                            val lineEnd = code.indexOf('\n', i + 1).let { if (it < 0) n else it }
                            if (close in (i + 1) until lineEnd) {
                                addStyle(SpanStyle(color = typeColor, fontWeight = FontWeight.Medium), i, close + 1)
                                i = close + 1
                                atLineStart = false
                                continue
                            }
                        }
                        if (c != '#' && c != ';' && c != '"' && c != '\'') {
                            val limit = minOf(n, i + 96)
                            var j = i
                            while (j < limit && code[j] != '\n' && code[j] != ':' && code[j] != '=' && code[j] != '#') j++
                            val isKey = j < n && (
                                code[j] == '=' ||
                                    (code[j] == ':' && (j + 1 >= n || code[j + 1] == ' ' || code[j + 1] == '\t' || code[j + 1] == '\n' || code[j + 1] == '\r'))
                                )
                            if (isKey) {
                                var keyEnd = j
                                while (keyEnd > i && (code[keyEnd - 1] == ' ' || code[keyEnd - 1] == '\t')) keyEnd--
                                if (keyEnd > i) {
                                    addStyle(SpanStyle(color = keyColor), i, keyEnd)
                                    i = j + 1
                                    atLineStart = false
                                    continue
                                }
                            }
                        }
                    }
                    val wasLineStart = atLineStart
                    atLineStart = false

                    // XML / HTML 注释 <!-- ... --> 与标签 <tag attr="val">
                    if (isMarkup && c == '<') {
                        if (code.startsWith("<!--", i)) {
                            val close = code.indexOf("-->", i + 4)
                            val end = if (close < 0) n else close + 3
                            addStyle(SpanStyle(color = commentColor, fontStyle = FontStyle.Italic), i, end)
                            i = end
                            continue
                        }
                        if (i + 1 < n && (code[i + 1].isLetter() || code[i + 1] == '/' || code[i + 1] == '!' || code[i + 1] == '?')) {
                            i++ // '<'
                            if (i < n && (code[i] == '/' || code[i] == '!' || code[i] == '?')) i++
                            val tagStart = i
                            while (i < n && (code[i].isLetterOrDigit() || code[i] == '-' || code[i] == '_' || code[i] == ':' || code[i] == '.')) i++
                            if (i > tagStart) {
                                val tagColor = if (code[tagStart].isUpperCase()) typeColor else keywordColor
                                addStyle(SpanStyle(color = tagColor, fontWeight = FontWeight.Medium), tagStart, i)
                            }
                            // 扫描标签内属性名与属性值直到 '>'
                            while (i < n && code[i] != '>') {
                                val tc = code[i]
                                if (tc == '<' || tc == ';') break
                                if (tc == '\n') {
                                    atLineStart = true
                                    i++
                                    continue
                                }
                                if (tc == '"' || tc == '\'') {
                                    val sStart = i++
                                    while (i < n && code[i] != tc) {
                                        if (code[i] == '\\' && i + 1 < n) i += 2 else i++
                                    }
                                    if (i < n && code[i] == tc) i++
                                    addStyle(SpanStyle(color = stringColor), sStart, i)
                                    continue
                                }
                                if (tc.isLetter() || tc == '_' || tc == ':' || tc == '@') {
                                    val aStart = i++
                                    while (i < n && (code[i].isLetterOrDigit() || code[i] == '-' || code[i] == '_' || code[i] == ':' || code[i] == '.')) i++
                                    addStyle(SpanStyle(color = keyColor), aStart, i)
                                    continue
                                }
                                i++
                            }
                            if (i < n && code[i] == '>') i++
                            continue
                        }
                    }

                    // C/C++/C# 预处理器指令 #include / #define / #pragma
                    if (isPreprocessor && wasLineStart && c == '#') {
                        val start = i++
                        while (i < n && (code[i] == ' ' || code[i] == '\t')) i++
                        while (i < n && (code[i].isLetterOrDigit() || code[i] == '_')) i++
                        addStyle(SpanStyle(color = keywordColor, fontWeight = FontWeight.Medium), start, i)
                        continue
                    }

                    // 单行注释 //、#、--（SQL/Lua）或 ;（INI）
                    if ((c == '/' && i + 1 < n && code[i + 1] == '/') ||
                        (isHash && c == '#') ||
                        ((lang == "sql" || lang == "lua") && c == '-' && i + 1 < n && code[i + 1] == '-') ||
                        ((lang == "ini" || lang == "conf" || lang == "cfg") && wasLineStart && c == ';')
                    ) {
                        val end = code.indexOf('\n', i).let { if (it < 0) n else it }
                        addStyle(SpanStyle(color = commentColor, fontStyle = FontStyle.Italic), i, end)
                        i = end
                        continue
                    }

                    // 块注释 /* ... */（对 Kotlin / Rust / Swift 支持任意层嵌套）
                    if (c == '/' && i + 1 < n && code[i + 1] == '*') {
                        val start = i
                        if (isNestedBlock) {
                            var depth = 1
                            i += 2
                            while (i < n && depth > 0) {
                                if (code[i] == '/' && i + 1 < n && code[i + 1] == '*') {
                                    depth++
                                    i += 2
                                } else if (code[i] == '*' && i + 1 < n && code[i + 1] == '/') {
                                    depth--
                                    i += 2
                                } else {
                                    i++
                                }
                            }
                        } else {
                            i = code.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 }
                        }
                        addStyle(SpanStyle(color = commentColor, fontStyle = FontStyle.Italic), start, i)
                        continue
                    }

                    // 多行三引号字符串 """...""" / '''...'''（Python / Kotlin / Swift）
                    if ((c == '"' || c == '\'') && i + 2 < n && code[i + 1] == c && code[i + 2] == c) {
                        val start = i
                        var segStart = i
                        i += 3
                        val allowTemplate = c == '"' && isDollarTemplate
                        while (i < n) {
                            if (!isKotlinRaw && code[i] == '\\' && i + 1 < n) {
                                i += 2
                                continue
                            }
                            if (allowTemplate && code[i] == '$' && i + 1 < n && code[i + 1] == '{') {
                                if (i > segStart) addStyle(SpanStyle(color = stringColor), segStart, i)
                                addStyle(SpanStyle(color = keywordColor), i, i + 2)
                                i += 2
                                val exprStart = i
                                var braceDepth = 1
                                while (i < n && braceDepth > 0) {
                                    when (code[i]) {
                                        '{' -> { braceDepth++; i++ }
                                        '}' -> { braceDepth--; if (braceDepth > 0) i++ }
                                        else -> i++
                                    }
                                }
                                if (i > exprStart) addStyle(SpanStyle(color = plainColor), exprStart, i)
                                if (i < n && code[i] == '}') {
                                    addStyle(SpanStyle(color = keywordColor), i, i + 1)
                                    i++
                                }
                                segStart = i
                                continue
                            }
                            if (i + 2 < n && code[i] == c && code[i + 1] == c && code[i + 2] == c) {
                                i += 3
                                break
                            }
                            i++
                        }
                        if (i > segStart) addStyle(SpanStyle(color = stringColor), segStart, i)
                        if (start == segStart && i == start) i = minOf(n, start + 3)
                        continue
                    }

                    // 普通字符串 "..." / '...' / 模板字符串 `...`（支持 ${...} 插值分段高亮）
                    if (c == '"' || c == '\'' || c == '`') {
                        val start = i
                        var segStart = i++
                        val allowTemplate = c == '`' || (c == '"' && isDollarTemplate)
                        var hasTemplate = false
                        while (i < n) {
                            if (code[i] == '\\' && i + 1 < n) {
                                i += 2
                                continue
                            }
                            if (allowTemplate && code[i] == '$' && i + 1 < n && code[i + 1] == '{') {
                                hasTemplate = true
                                if (i > segStart) addStyle(SpanStyle(color = stringColor), segStart, i)
                                addStyle(SpanStyle(color = keywordColor), i, i + 2)
                                i += 2
                                val exprStart = i
                                var braceDepth = 1
                                while (i < n && braceDepth > 0) {
                                    when (code[i]) {
                                        '{' -> { braceDepth++; i++ }
                                        '}' -> { braceDepth--; if (braceDepth > 0) i++ }
                                        '\n' -> if (c != '`') { braceDepth = 0 } else i++
                                        else -> i++
                                    }
                                }
                                if (i > exprStart) addStyle(SpanStyle(color = plainColor), exprStart, i)
                                if (i < n && code[i] == '}') {
                                    addStyle(SpanStyle(color = keywordColor), i, i + 1)
                                    i++
                                }
                                segStart = i
                                continue
                            }
                            if (code[i] == c) {
                                i++
                                break
                            }
                            if (c != '`' && code[i] == '\n') break
                            i++
                        }
                        if (!hasTemplate) {
                            var after = i
                            while (after < n && code[after] == ' ') after++
                            val style = if (isJson && after < n && code[after] == ':') {
                                SpanStyle(color = keyColor)
                            } else {
                                SpanStyle(color = stringColor)
                            }
                            addStyle(style, start, i)
                        } else if (i > segStart) {
                            addStyle(SpanStyle(color = stringColor), segStart, i)
                        }
                        continue
                    }

                    // 注解 @Composable
                    if (c == '@' && i + 1 < n && code[i + 1].isLetter()) {
                        val start = i++
                        while (i < n && (code[i].isLetterOrDigit() || code[i] == '_')) i++
                        addStyle(SpanStyle(color = typeColor), start, i)
                        continue
                    }

                    // 数字字面量（整数/浮点/十六进制 0x/二进制 0b/科学计数 1e-5/下划线分隔）
                    if (c.isDigit() && (i == 0 || (!code[i - 1].isLetterOrDigit() && code[i - 1] != '_'))) {
                        val start = i++
                        while (i < n && (code[i].isLetterOrDigit() || code[i] == '.' || code[i] == '_')) {
                            if ((code[i] == 'e' || code[i] == 'E') && i + 1 < n && (code[i + 1] == '+' || code[i + 1] == '-')) {
                                i += 2
                            } else {
                                i++
                            }
                        }
                        addStyle(SpanStyle(color = numberColor), start, i)
                        continue
                    }

                    // 标识符 / 关键字 / SQL 忽略大小写关键字 / 类型 / 函数名
                    if (c.isLetter() || c == '_') {
                        val start = i++
                        while (i < n && (code[i].isLetterOrDigit() || code[i] == '_')) i++
                        val word = code.substring(start, i)
                        val isKeyword = word in commonKeywords ||
                            word in extraLangKeywords ||
                            (lang == "sql" && word.lowercase() in sqlKeywords)
                        val style = when {
                            isKeyword -> SpanStyle(color = keywordColor, fontWeight = FontWeight.Medium)
                            i < n && code[i] == '(' -> SpanStyle(color = functionColor)
                            word[0].isUpperCase() && word.any { it.isLowerCase() } -> SpanStyle(color = typeColor)
                            else -> null
                        }
                        if (style != null) addStyle(style, start, i)
                        continue
                    }
                    i++
                }
            }
        }
        if (cacheResult) {
            synchronized(cache) { cache[key] = CacheEntry(code, lang, palHash, result) }
        }
        return result
    }

    private fun highlightWithCustomGrammar(
        code: String,
        grammar: CustomSyntaxGrammar,
        palette: CodePalette,
    ): AnnotatedString = buildAnnotatedString {
        append(code)
        addStyle(SpanStyle(color = palette.ink), 0, code.length)
        val n = code.length
        val lineCom = grammar.lineComment
        val blockStart = grammar.blockCommentStart
        val blockEnd = grammar.blockCommentEnd

        // 1. 先应用声明式正则规则（数字与 customRegexPatterns）
        grammar.numberRegex?.let { pat ->
            runCatching { Regex(pat) }.getOrNull()?.findAll(code)?.forEach { m ->
                if (!m.range.isEmpty()) addStyle(SpanStyle(color = palette.number), m.range.first, m.range.last + 1)
            }
        }
        grammar.customRegexPatterns.forEach { (kind, pat) ->
            val style = when (kind.lowercase()) {
                "keyword" -> SpanStyle(color = palette.keyword, fontWeight = FontWeight.Medium)
                "type" -> SpanStyle(color = palette.type)
                "builtin", "function" -> SpanStyle(color = palette.function)
                "string" -> SpanStyle(color = palette.string)
                "number" -> SpanStyle(color = palette.number)
                "comment" -> SpanStyle(color = palette.comment, fontStyle = FontStyle.Italic)
                "key" -> SpanStyle(color = palette.key)
                else -> SpanStyle(color = palette.ink.copy(alpha = 0.72f))
            }
            runCatching { Regex(pat) }.getOrNull()?.findAll(code)?.forEach { m ->
                if (!m.range.isEmpty()) addStyle(style, m.range.first, m.range.last + 1)
            }
        }

        // 2. 单次词法扫描：注释、字符串、数字与关键字/类型/内置函数（后应用覆盖，避免字符串与注释内部误着色）
        var i = 0
        while (i < n) {
            if (lineCom != null && code.startsWith(lineCom, i)) {
                val end = code.indexOf('\n', i).let { if (it < 0) n else it }
                addStyle(SpanStyle(color = palette.comment, fontStyle = FontStyle.Italic), i, end)
                i = end
                continue
            }
            if (blockStart != null && blockEnd != null && code.startsWith(blockStart, i)) {
                val end = code.indexOf(blockEnd, i + blockStart.length).let { if (it < 0) n else it + blockEnd.length }
                addStyle(SpanStyle(color = palette.comment, fontStyle = FontStyle.Italic), i, end)
                i = end
                continue
            }
            val c = code[i]
            if (c == '"' || c == '\'') {
                val start = i++
                while (i < n && code[i] != c && code[i] != '\n') {
                    if (code[i] == '\\' && i + 1 < n) i += 2 else i++
                }
                if (i < n && code[i] == c) i++
                addStyle(SpanStyle(color = palette.string), start, i)
                continue
            }
            if (grammar.numberRegex == null && c.isDigit() && (i == 0 || (!code[i - 1].isLetterOrDigit() && code[i - 1] != '_'))) {
                val start = i++
                while (i < n && (code[i].isLetterOrDigit() || code[i] == '.' || code[i] == '_')) i++
                addStyle(SpanStyle(color = palette.number), start, i)
                continue
            }
            if (c.isLetter() || c == '_') {
                val start = i++
                while (i < n && (code[i].isLetterOrDigit() || code[i] == '_' || code[i] == '-')) i++
                val word = code.substring(start, i)
                when {
                    word in grammar.keywords -> addStyle(SpanStyle(color = palette.keyword, fontWeight = FontWeight.Medium), start, i)
                    word in grammar.types -> addStyle(SpanStyle(color = palette.type), start, i)
                    word in grammar.builtins -> addStyle(SpanStyle(color = palette.function), start, i)
                }
                continue
            }
            i++
        }
    }
}
