package com.kaorios.patcher.domain.actions.smali

import java.security.MessageDigest

/**
 * Các primitive dùng chung cho bộ patch Kaorios 2.0.6.2.
 *
 * Port 1-1 từ `kaorios_patcher.py`. Mọi hàm đều fail-closed: layout lạ → ném lỗi,
 * không bao giờ đoán ý.
 */
object SmaliOps {

    /** Literal chuỗi hoặc comment trên một dòng. */
    private val STRING_OR_COMMENT = Regex("\"(?:\\\\.|[^\"\\\\])*\"|#.*")

    private val REGISTER_TOKEN = Regex("""\b([vp]\d+)\b""")

    /** Nhãn duy nhất trong method: base nếu chưa tồn tại, ngược lại base_<hex4>. */
    fun uniqueLabel(base: String, methodBody: String): String {
        var candidate = base
        var suffix = sha256Hex(methodBody).take(4)
        while (Regex("(?m)^\\s*${Regex.escape(candidate)}\\s*$").containsMatchIn(methodBody)) {
            candidate = "${base}_$suffix"
            suffix = sha256Hex(methodBody + suffix).take(4)
        }
        return candidate
    }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** Bỏ literal chuỗi và comment khỏi một dòng, giữ phần code. */
    fun stripData(line: String): String = line.replace(STRING_OR_COMMENT, "")

    /**
     * Tương đương `re.split` của Python khi pattern có capture group: trả về danh sách
     * xen kẽ [code, data, code, data, ...]. Phần tử ở chỉ số chẵn là code.
     */
    fun splitCodeAndData(text: String): List<String> {
        val parts = mutableListOf<String>()
        var position = 0
        for (match in STRING_OR_COMMENT.findAll(text)) {
            parts.add(text.substring(position, match.range.first))
            parts.add(match.value)
            position = match.range.last + 1
        }
        parts.add(text.substring(position))
        return parts
    }

    /** Thay thế trên các đoạn code, giữ nguyên byte của string và comment. */
    fun replaceInCode(text: String, transform: (String) -> String): String {
        val parts = splitCodeAndData(text)
        val sb = StringBuilder(text.length)
        parts.forEachIndexed { index, part ->
            sb.append(if (index % 2 == 1) part else transform(part))
        }
        return sb.toString()
    }

    /**
     * Đổi alias `vN` của tham số thành `pN` trước khi thay directive `.registers`
     * bằng `.locals`, để tham số không bị dịch vật lý.
     *
     * @param registers số thanh ghi trong directive GỐC (trước khi bump)
     * @param paramCount số tham số vật lý của method
     */
    fun canonicalizeParamAliases(methodBody: String, registers: Int, paramCount: Int): String {
        val firstParamV = registers - paramCount
        require(firstParamV >= 0 && registers + 1 <= 65535) { "unsupported register allocation" }

        // Dải /range vắt qua ranh giới local/tham số sẽ lệch sau khi bump.
        methodBody.lineSequence().forEach { line ->
            val instruction = stripData(line)
            if ("/range" !in instruction) return@forEach
            Regex("\\{\\s*v(\\d+)\\s*\\.\\.\\s*([vp]\\d+)\\s*\\}").findAll(instruction).forEach { span ->
                val start = span.groupValues[1].toInt()
                val end = span.groupValues[2]
                val endPhysical = if (end.startsWith("p")) null else end.drop(1).toIntOrNull()
                if (start < firstParamV && (endPhysical == null || endPhysical >= firstParamV)) {
                    error("unsupported register shift: /range crosses local/parameter boundary")
                }
            }
        }

        val normalized = replaceInCode(methodBody) { code ->
            var result = code
            for (n in 0 until paramCount) {
                result = Regex("(?<![\\w/$;>:])v${firstParamV + n}(?![\\w/$;])").replace(result, "p$n")
            }
            result
        }

        verifyRegisterEncoding(normalized, registers + 1, paramCount)
        return normalized
    }

    /**
     * Biến thể dùng `base` (vị trí v-register của tham số đầu) thay vì số thanh ghi.
     * Tương ứng `_canonicalize_parameter_aliases` trong `patch-services-a17.py`.
     */
    fun canonicalizeParamAliasesAtBase(methodBody: String, base: Int, width: Int): String =
        replaceInCode(methodBody) { code ->
            var result = code
            for (parameter in 0 until width) {
                result = Regex("(?<![\\w/$;>:])v${base + parameter}(?![\\w/$;])")
                    .replace(result, "p$parameter")
            }
            result
        }

    /**
     * Từ chối các toán hạng có encoding không hợp lệ sau khi dịch tham số.
     *
     * @param registers số thanh ghi sau khi bump (dùng để tính vị trí vật lý của pN)
     */
    fun verifyRegisterEncoding(methodBody: String, registers: Int, paramCount: Int) {
        methodBody.lineSequence().forEach { line ->
            val instruction = stripData(line).trim()
            if (instruction.isEmpty() || instruction.startsWith(".") || instruction.startsWith(":")) {
                return@forEach
            }
            val opcode = instruction.split(Regex("\\s+")).first()
            var operands = instruction.split(Regex(",\\s*(?:L|\\[)"), 2).first()
            operands = Regex("(?<![\\w]):[\\w$]+").replace(operands, "")
            val names = REGISTER_TOKEN.findAll(operands).map { it.groupValues[1] }.toList()

            val narrow = opcode in NARROW_OPCODES ||
                opcode.startsWith("iget") || opcode.startsWith("iput") ||
                opcode.startsWith("neg-") || opcode.startsWith("not-") ||
                "-to-" in opcode ||
                opcode.endsWith("/2addr") ||
                ((opcode.startsWith("invoke-") || opcode.startsWith("filled-new-array")) && "/range" !in opcode)

            names.forEachIndexed { index, name ->
                val physical = name.drop(1).toInt() + if (name.startsWith("p")) registers - paramCount else 0
                var limit = if (narrow) 15 else 255
                val isInvokeRange =
                    (opcode.startsWith("invoke-") || opcode.startsWith("filled-new-array")) && "/range" in opcode
                val isMove16 = opcode.startsWith("move") && opcode.endsWith("/16")
                val isMoveFrom16Dest = opcode.startsWith("move") && opcode.endsWith("/from16") && index == 1
                if (isInvokeRange || isMove16) {
                    limit = 65535
                } else if (isMoveFrom16Dest) {
                    limit = 65535
                }
                require(physical <= limit) {
                    "unsupported register shift: $opcode operand $name becomes v$physical, encoding limit v$limit"
                }
            }
        }
    }

    /** Opcode chỉ mã hoá được thanh ghi 4-bit. */
    private val NARROW_OPCODES = setOf(
        "move", "move-wide", "move-object", "const/4", "array-length",
        "rsub-int", "add-int/lit16", "and-int/lit16", "or-int/lit16", "xor-int/lit16",
        "new-array", "instance-of", "if-eq", "if-ne", "if-lt", "if-ge", "if-gt", "if-le"
    )

    data class MethodSpanBySig(
        val start: Int,
        val end: Int, // exclusive of ".end method" end (matches Python: start .. end+len('.end method'))
        val body: String // content[start .. endOfBodyBeforeEndMethod]
    )

    data class NormalizedMethod(
        val body: String,
        val base: Int,
        val scratch: Int,
        val injectAt: Int,
        val saved: Map<Int, Int>
    )

    fun findMethodSpanBySig(content: String, methodSig: String): MethodSpanBySig? {
        val anchor = Regex(
            "(?m)^(\\.method[^\\r\\n]*?\\s+" + Regex.escape(methodSig) + "[ \\t\\r]*)$"
        ).find(content) ?: return null
        val endIdx = content.indexOf(".end method", anchor.range.first)
        require(endIdx != -1) { "unterminated method: $methodSig" }
        return MethodSpanBySig(
            start = anchor.range.first,
            end = endIdx + ".end method".length,
            body = content.substring(anchor.range.first, endIdx)
        )
    }

    fun scratchEntryOffset(methodBody: String, directiveEnd: Int): Int {
        var offset = directiveEnd
        var annotationDepth = 0
        var position = directiveEnd
        while (position < methodBody.length) {
            val newlineAt = methodBody.indexOf('\n', position)
            val lineEnd = if (newlineAt < 0) methodBody.length else newlineAt + 1
            val stripped = methodBody.substring(position, lineEnd).trim()
            when {
                stripped.startsWith(".annotation ") || stripped.startsWith(".subannotation ") ->
                    annotationDepth++
                stripped.startsWith(".end annotation") || stripped.startsWith(".end subannotation") ->
                    annotationDepth--
                annotationDepth == 0 && stripped.isNotEmpty() &&
                    !stripped.startsWith("#") && !stripped.startsWith(".param ") &&
                    !stripped.startsWith(".end param") && !stripped.startsWith(".line ") &&
                    !stripped.startsWith(".local ") && !stripped.startsWith(".end local") &&
                    !stripped.startsWith(".restart local") && !stripped.startsWith(".prologue") &&
                    !stripped.startsWith(".epilogue") -> {
                    require(!stripped.startsWith(".")) { "unsupported method metadata: $stripped" }
                    return offset
                }
            }
            offset = lineEnd
            position = lineEnd
        }
        error("method stock instructions not found")
    }

    fun parseMethodParamTypes(methodHeader: String): Pair<List<String>, Int?> {
        val sigPrefix = methodHeader.substringBefore('(')
        val paramsDesc = methodHeader.substringAfter('(', "").substringBefore(')')
        val modifiers = sigPrefix.split(Regex("\\s+")).toSet()
        val types = if ("static" in modifiers) mutableListOf<String>() else mutableListOf("obj")
        var firstIntSlot: Int? = null
        var i = 0
        while (i < paramsDesc.length) {
            when (val ch = paramsDesc[i]) {
                'J', 'D' -> {
                    types.add("wide")
                    types.add("wide_hi")
                    i++
                }
                'L' -> {
                    val end = paramsDesc.indexOf(';', i)
                    require(end != -1) { "malformed descriptor in method header: $methodHeader" }
                    types.add("obj")
                    i = end + 1
                }
                '[' -> {
                    i++
                    while (i < paramsDesc.length && paramsDesc[i] == '[') i++
                    if (i < paramsDesc.length && paramsDesc[i] == 'L') {
                        val end = paramsDesc.indexOf(';', i)
                        require(end != -1) { "malformed array descriptor in method header: $methodHeader" }
                        i = end + 1
                    } else if (i < paramsDesc.length) {
                        i++
                    }
                    types.add("obj")
                }
                else -> {
                    if (ch == 'I' && firstIntSlot == null) firstIntSlot = types.size
                    types.add("int")
                    i++
                }
            }
        }
        return types to firstIntSlot
    }

    fun normalizeWithPreserved(
        body: String,
        paramTypes: List<String>,
        extraLocals: Int,
        preserveSlots: List<Int> = emptyList()
    ): NormalizedMethod {
        val width = paramTypes.size
        val directiveRe = Regex("(?m)^(?<indent>[ \\t]*)\\.(locals|registers)[ \\t]+(?<num>\\d+)(?<tail>[ \\t]*(?:\\r?\\n|$))")
        val directive = directiveRe.find(body)
            ?: error("unsupported method: missing .locals/.registers directive")
        val count = directive.groups["num"]!!.value.toInt()
        val isLocals = directive.groupValues[2] == "locals"
        val base = if (isLocals) count else count - width
        val scratch = base + width
        val saveBase = scratch + extraLocals
        val totalLocals = saveBase + preserveSlots.size
        require(base >= 0 && totalLocals <= 255) { "unsupported method: register limit exceeded" }
        require(!(extraLocals > 0 && base < 2 && totalLocals + 2 > 255)) {
            "unsupported method: register limit exceeded"
        }

        val nl = if ("\r\n" in body) "\r\n" else "\n"
        val lines = body.trimEnd('\r', '\n').split(Regex("\\r?\\n")).toMutableList()
        for (idx in lines.indices) {
            val line = lines[idx]
            val trimmed = line.trim()
            if (trimmed.startsWith(".param ") || trimmed.startsWith(".end param")) continue
            val commentAt = line.indexOf('#')
            val inst = if (commentAt < 0) line else line.substring(0, commentAt)
            val suffix = if (commentAt < 0) "" else line.substring(commentAt)
            val rewritten = replaceInCode(inst) { code ->
                Regex("(?<![\\w/$;>:])p(\\d+)(?![\\w/$;])").replace(code) { m ->
                    "v${base + m.groupValues[1].toInt()}"
                }
            }
            lines[idx] = rewritten + suffix
        }
        val normalizedBody = lines.joinToString(nl) + (if (body.endsWith("\n") || body.endsWith("\r")) nl else "")
        val d2 = directiveRe.find(normalizedBody) ?: error("missing register directive")
        val indent = d2.groups["indent"]!!.value.ifEmpty { "    " }
        val updatedDirective = "$indent.locals $totalLocals$nl"
        val withDirective = normalizedBody.substring(0, d2.range.first) + updatedDirective +
            normalizedBody.substring(d2.range.last + 1)

        val prologueLines = mutableListOf<String>()
        paramTypes.forEachIndexed { idx, ptype ->
            if (ptype == "wide_hi") return@forEachIndexed
            val op = when (ptype) {
                "obj" -> "move-object/16"
                "wide" -> "move-wide/16"
                else -> "move/16"
            }
            prologueLines += "    $op v${base + idx}, p$idx"
        }
        val saved = linkedMapOf<Int, Int>()
        preserveSlots.forEachIndexed { k, slot ->
            val ptype = paramTypes[slot]
            val op = when (ptype) {
                "obj" -> "move-object/16"
                "wide" -> "move-wide/16"
                else -> "move/16"
            }
            val reg = saveBase + k
            saved[slot] = reg
            prologueLines += "    $op v$reg, p$slot"
        }
        val marker = ".locals $totalLocals"
        val markerPos = withDirective.indexOf(marker) + marker.length
        val entry = scratchEntryOffset(withDirective, markerPos)
        val prologue = prologueLines.joinToString(nl) + nl
        val resultBody = withDirective.substring(0, entry) + prologue + withDirective.substring(entry)
        return NormalizedMethod(resultBody, base, scratch, entry + prologue.length, saved)
    }

    fun normalizeForScratch(
        body: String,
        paramTypes: List<String>,
        extraLocals: Int
    ): NormalizedMethod = normalizeWithPreserved(body, paramTypes, extraLocals)

    fun injectBeforeObjectReturns(
        body: String,
        buildHook: (reg: String, indent: String, nl: String) -> String
    ): Pair<String, Int> {
        val pattern = Regex(
            "(?m)^(?<indent>[ \\t]*)return-object[ \\t]+(?<reg>[vp]\\d+)[ \\t]*(?:#[^\\r\\n]*)?[ \\t\\r]*$"
        )
        val matches = pattern.findAll(body).toList()
        require(matches.isNotEmpty()) { "return-object not found for post-hook injection" }
        var newBody = body
        val nl = if ("\r\n" in body) "\r\n" else "\n"
        for (m in matches.reversed()) {
            val hook = buildHook(m.groups["reg"]!!.value, m.groups["indent"]!!.value, nl)
            newBody = newBody.substring(0, m.range.first) + hook + newBody.substring(m.range.first)
        }
        return newBody to matches.size
    }
}
