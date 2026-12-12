package com.galiais.agent.ui

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

data class CustomSyntaxGrammar(
    val id: String, val name: String, val extensions: Set<String>, val fileNames: Set<String> = emptySet(),
    val lineComment: String? = null, val blockCommentStart: String? = null, val blockCommentEnd: String? = null,
    val keywords: Set<String> = emptySet(), val types: Set<String> = emptySet(), val builtins: Set<String> = emptySet(),
    val numberRegex: String? = null, val customRegexPatterns: List<Pair<String, String>> = emptyList(),
)

object CustomSyntaxLoader {
    private const val MAX_BYTES = 128 * 1024
    private val identifier = Regex("""[A-Za-z0-9][A-Za-z0-9_-]{0,63}""")
    private fun words(value: String) = value.split(' ').filter(String::isNotEmpty).toSet()

    private fun language(
        id: String, name: String, ext: String, line: String? = null, block: Pair<String, String>? = null,
        keys: String = "", types: String = "", builtins: String = "", vararg patterns: Pair<String, String>,
    ) = CustomSyntaxGrammar(id, name, words(ext), lineComment = line, blockCommentStart = block?.first,
        blockCommentEnd = block?.second, keywords = words(keys), types = words(types), builtins = words(builtins),
        customRegexPatterns = patterns.toList())

    val builtInGrammars: List<CustomSyntaxGrammar> = listOf(
        language("smali", "Smali", "smali", "#", keys = "return-void invoke-direct invoke-static invoke-virtual move-result const-string new-instance",
            patterns = arrayOf("keyword" to """\.[a-z][a-z-]*""", "builtin" to """\b[vp]\d+\b""")),
        language("zig", "Zig", "zig zon", "//", keys = "const var fn pub struct enum union error comptime defer try catch if else switch while for return",
            types = "void bool usize isize u8 u16 u32 u64 i8 i16 i32 i64 f32 f64", patterns = arrayOf("builtin" to """@[A-Za-z_]\w*""")),
        language("nix", "Nix", "nix", "#", "/*" to "*/", "let in with rec inherit if then else assert or", builtins = "builtins derivation import map toString"),
        language("glsl", "GLSL", "glsl vert frag geom tesc tese comp", "//", "/*" to "*/", "layout uniform varying attribute in out precision discard return",
            "vec2 vec3 vec4 ivec2 mat2 mat3 mat4 sampler2D float int void", "gl_Position gl_FragCoord texture normalize dot mix"),
        language("hlsl", "HLSL", "hlsl hlsli fx", "//", "/*" to "*/", "cbuffer struct register in out inout return",
            "float float2 float3 float4 float4x4 Texture2D SamplerState", "mul saturate lerp normalize SV_Position SV_Target"),
        language("dts", "Device Tree", "dts dtsi", "//", "/*" to "*/", "compatible reg ranges interrupts status",
            patterns = arrayOf("keyword" to """/(?:dts-v1|include|plugin|delete-node|delete-property)/""", "builtin" to """&[\w-]+""")),
        language("csv", "CSV", "csv tsv", patterns = arrayOf("string" to """\"(?:[^\r\n"]|\"\")*\"""", "punctuation" to """[,\t]""")),
        language("lyrics", "LRC", "lrc lyrics", patterns = arrayOf("number" to """\[\d{1,3}:\d{2}(?:[.:]\d{1,3})?]""", "keyword" to """\[[a-zA-Z]+:""")),
        language("latex", "LaTeX", "tex latex sty cls bib", "%", patterns = arrayOf("keyword" to """\\[A-Za-z@]+""", "punctuation" to """[{}&$]""")),
        language("diff", "Diff", "diff patch", patterns = arrayOf("keyword" to """(?m)^@@[^\n]*""", "string" to """(?m)^\+[^\n]*""", "comment" to """(?m)^-[^\n]*""")),
    )

    fun parseGrammarJson(rawJson: String): CustomSyntaxGrammar {
        require(rawJson.length <= MAX_BYTES && rawJson.toByteArray().size <= MAX_BYTES) { "语法文件过大" }
        val json = JSONObject(rawJson)
        fun optional(key: String): String? = if (json.isNull(key)) null else
            (json.get(key) as? String)?.takeIf { it.isNotBlank() } ?: error("无效字段 $key")
        fun strings(key: String): Set<String> {
            if (!json.has(key)) return emptySet()
            val items = json.getJSONArray(key)
            return (0 until items.length()).map { i ->
                (items.get(i) as? String)?.trim()?.takeIf(String::isNotEmpty) ?: error("无效字段 $key")
            }.toSet()
        }
        val id = requireNotNull(optional("id")).also { require(identifier.matches(it)) { "语法 ID 无效" } }
        val name = requireNotNull(optional("name"))
        val extensions = strings("extensions").map { it.removePrefix(".").lowercase() }.toSet()
        val names = strings("fileNames").map(String::lowercase).toSet()
        require((extensions + names).all { it.isNotEmpty() && '/' !in it && '\\' !in it })
        require(extensions.isNotEmpty() || names.isNotEmpty()) { "语法需要文件名或扩展名" }
        val start = optional("blockCommentStart")
        val end = optional("blockCommentEnd")
        require((start == null) == (end == null)) { "块注释需要成对的界定符" }
        val custom = if (json.has("customRegexPatterns")) json.getJSONArray("customRegexPatterns") else JSONArray()
        require(custom.length() <= 32) { "自定义规则过多" }
        val patterns = (0 until custom.length()).map {
            val rule = custom.getJSONObject(it)
            val kind = rule.getString("tokenKind")
            require(identifier.matches(kind)) { "无效的 tokenKind" }
            kind to checkedPattern(rule.getString("regex"))
        }
        return CustomSyntaxGrammar(id, name, extensions, names, optional("lineComment"), start, end,
            strings("keywords"), strings("types"), strings("builtins"), optional("numberRegex")?.let(::checkedPattern), patterns)
    }

    // Limit the user grammar to consuming tokens. Expand optional/alternative groups only during
    // validation, so a quantified group can never hide nested repetition or ambiguous alternatives.
    private data class Atom(val pattern: String, val literal: Char?, val minimum: Int, val variable: Boolean)

    private class PatternReader(private val source: String) {
        private var offset = 0
        private var choices = 0

        fun validate() {
            val paths = alternatives(0)
            require(offset == source.length)
            for (path in paths) {
                require(path.any { it.minimum > 0 }) { "语法规则可能匹配空文本" }
                var repeated: Regex? = null
                for (atom in path) {
                    val previous = repeated
                    if (previous != null && atom.literal != null && atom.minimum > 0 &&
                        !previous.matches(atom.literal.toString())) repeated = null
                    if (atom.variable) {
                        require(repeated == null) { "重复匹配项之间需要明确的分隔符" }
                        repeated = Regex(atom.pattern)
                    }
                }
            }
        }

        private fun alternatives(depth: Int): List<List<Atom>> {
            require(depth <= 6) { "正则嵌套过深" }
            val branches = mutableListOf<List<Atom>>()
            do {
                var paths = listOf(emptyList<Atom>())
                while (offset < source.length && source[offset] !in "|)") {
                    val suffix = if (source[offset] == '(') group(depth) else listOf(listOf(atom()))
                    require(paths.size * suffix.size + branches.size <= 32) { "正则分支过多" }
                    paths = paths.flatMap { prefix -> suffix.map { prefix + it } }
                }
                branches.addAll(paths)
                if (source.getOrNull(offset) != '|') break
                offset++
            } while (true)
            return branches
        }

        private fun group(depth: Int): List<List<Atom>> {
            offset++
            if (source.startsWith("?:", offset)) offset += 2
            else require(source.getOrNull(offset) != '?') { "不支持环视或嵌入式选项" }
            val branches = alternatives(depth + 1)
            require(source.getOrNull(offset++) == ')')
            if (source.getOrNull(offset) != '?') return branches
            offset++
            return branches + listOf(emptyList())
        }

        private fun atom(): Atom {
            val start = offset
            val first = source[offset++]
            var zeroWidth = first == '^' || first == '$'
            val literal = when (first) {
                '\\' -> {
                    val next = source.getOrNull(offset++) ?: error("转义不完整")
                    require(!next.isLetterOrDigit() || next in "dDsSwWbBtnrf") { "不支持此正则转义" }
                    zeroWidth = next in "bB"
                    next.takeUnless(Char::isLetter)
                }
                '[' -> {
                    while (offset < source.length && source[offset] != ']') {
                        require(source[offset] != '[') { "不支持嵌套字符类" }
                        if (source[offset++] == '\\') offset++
                    }
                    require(source.getOrNull(offset++) == ']')
                    null
                }
                '.', '^', '$' -> null
                else -> first.also { require(it !in "*+?{}") { "不支持重复分组或连续量词" } }
            }
            val text = source.substring(start, offset)
            var min = if (zeroWidth) 0 else 1
            var variable = false
            when (source.getOrNull(offset)) {
                '+', '*', '?' -> {
                    val quantifier = source[offset++]
                    require(!zeroWidth)
                    min = if (quantifier == '+') 1 else 0
                    variable = quantifier != '?'
                    if (!variable) choices++
                }
                '{' -> {
                    val end = source.indexOf('}', offset + 1)
                    require(end > offset)
                    val limits = source.substring(offset + 1, end).split(',')
                    min = limits.first().toInt()
                    val max = if (limits.size == 2) limits.last().toIntOrNull() else min
                    require(!zeroWidth && limits.size <= 2 && min in 0..1024 &&
                        (max == null || max in min..1024))
                    variable = max != min
                    offset = end + 1
                }
            }
            require(choices <= 6) { "正则可选项过多" }
            return Atom(text, literal, min, variable)
        }
    }

    private fun checkedPattern(pattern: String): String {
        require(pattern.isNotBlank() && pattern.length <= 256) { "正则表达式为空或过长" }
        PatternReader(pattern).validate()
        Regex(pattern)
        return pattern
    }

    fun loadUserGrammars(dirs: List<File>): List<CustomSyntaxGrammar> = dirs.flatMap { dir ->
        dir.listFiles { f -> f.isFile && f.extension.equals("json", true) }.orEmpty().sortedBy { it.name }.mapNotNull {
            runCatching {
                require(it.length() <= MAX_BYTES)
                parseGrammarJson(it.readText())
            }.getOrNull()
        }
    }

    fun resolveGrammarForPath(path: String, userGrammars: List<CustomSyntaxGrammar> = emptyList()): CustomSyntaxGrammar? {
        val file = path.substringAfterLast('/').substringAfterLast('\\').lowercase()
        fun matches(grammar: CustomSyntaxGrammar) = grammar.fileNames.any { it.equals(file, true) } ||
            grammar.extensions.any { file.endsWith("." + it.removePrefix("."), true) }
        return userGrammars.firstOrNull(::matches) ?: builtInGrammars.firstOrNull(::matches)
    }

    fun saveUserGrammar(dir: File, rawJson: String): CustomSyntaxGrammar {
        val grammar = parseGrammarJson(rawJson)
        check(dir.isDirectory || dir.mkdirs()) { "无法创建语法目录" }
        val temp = File.createTempFile(".syntax-", ".tmp", dir)
        try {
            temp.writeText(rawJson)
            Files.move(temp.toPath(), File(dir, grammar.id + ".json").toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
        return grammar
    }
}
