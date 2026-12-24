package app.libraryproxyreader.reader

/**
 * Finds LaTeX math in chapter HTML and writes simple formulas as ordinary text. Publishers embed
 * it as `\( … \)` or `\[ … \]` and rely on a script to typeset it, which the native reader
 * doesn't run.
 */
object TexMath {

    /** Marks a formula that needs real typesetting; see [ChapterHtmlParser]. */
    const val MARKER_ATTR = "data-reader-tex"

    private const val MAX_DEPTH = 24

    private const val TEX = """\\\(([^<]+?)\\\)|\\\[([^<]+?)\\]|\$\$([^<$]+?)\$\$"""
    private val TEX_REGEX = Regex(TEX)
    /** Code, and elements shown in a WebView, keep their source; tags are skipped for their attributes. */
    private val SCAN_REGEX = Regex(
        """<!--[\s\S]*?-->|<(pre|code|kbd|samp|tt|script|style|table|svg|math)\b[^>]*>[\s\S]*?</\1\s*>|<[^>]*>|$TEX""",
        RegexOption.IGNORE_CASE
    )
    /** `\d`, `\w` and the like: a regular expression in prose, not math. */
    private val REGEX_ESCAPE = Regex("""\\[dwsbDWB](?![a-zA-Z])""")

    fun containsTex(html: String): Boolean =
        mayContainTex(html) && TEX_REGEX.findAll(html).any { isMath(it.value) }

    /** Writes simple formulas as text and wraps the others in a marked `<math>` element. */
    fun prepareHtml(html: String): String {
        if (!mayContainTex(html)) return html
        return SCAN_REGEX.replace(html) { m ->
            if (m.value.startsWith("<") || !isMath(m.value)) return@replace m.value
            val inline = m.groupValues[2]
            val text = if (inline.isNotEmpty()) toHtml(ChapterHtmlParser.decodeHtmlEntities(inline)) else null
            text ?: "<math $MARKER_ATTR=\"1\">${m.value}</math>"
        }
    }

    /** Replaces formulas in plain [text], for one-line previews; ones it can't write stay as they are. */
    fun replaceInPlainText(text: String): String {
        if (!mayContainTex(text)) return text
        return TEX_REGEX.replace(text) { m ->
            val tex = m.groupValues.drop(1).first { it.isNotEmpty() }
            if (isMath(m.value)) toPlainText(tex) ?: m.value else m.value
        }
    }

    /** [tex] as HTML with sub/superscripts, or null if it needs real typesetting. */
    fun toHtml(tex: String): String? = convert(tex, html = true)

    /** [tex] as plain text, or null if it needs real typesetting. */
    fun toPlainText(tex: String): String? = convert(tex, html = false)

    private fun mayContainTex(s: String) = s.contains("\\(") || s.contains("\\[") || s.contains("$$")

    private fun isMath(match: String): Boolean {
        // "$$" is also a shell variable, so it needs something that looks like a formula.
        if (match.startsWith("$$") && match.none { it == '\\' || it == '^' || it == '_' || it == '=' }) return false
        return !REGEX_ESCAPE.containsMatchIn(match)
    }

    private fun convert(tex: String, html: Boolean): String? = try {
        Converter(tex, html).run()
            .replace(FUNCTION_AFTER_OPERAND, " ").replace(FUNCTION_START, "")
            .replace(SPACES, " ").trim().ifEmpty { null }
    } catch (_: Unsupported) {
        null
    }

    private class Unsupported : Exception()

    private class Converter(private val src: String, private val html: Boolean) {
        private var pos = 0
        private var depth = 0

        fun run(): String = sequence(end = null)

        private fun sequence(end: Char?): String {
            if (++depth > MAX_DEPTH) throw Unsupported()
            val out = StringBuilder()
            while (true) {
                if (pos >= src.length) {
                    if (end != null) throw Unsupported()
                    break
                }
                val c = src[pos]
                if (c == end) {
                    pos++
                    break
                }
                when {
                    c == '}' || c == '&' -> throw Unsupported()
                    c == '^' || c == '_' -> {
                        pos++
                        out.append(script(argument(), raised = c == '^'))
                    }
                    c == '+' || c == '-' -> {
                        pos++
                        val sign = if (c == '-') "−" else "+"
                        // A sign at the start or after another operator belongs to its number.
                        val before = out.trimEnd()
                        val afterScript = before.endsWith("</sup>") || before.endsWith("</sub>")
                        val unary = !afterScript && (before.isEmpty() || before.last() in UNARY_AFTER)
                        out.append(if (unary) sign else " $sign ")
                    }
                    else -> out.append(atom())
                }
            }
            depth--
            return out.toString()
        }

        /** One character, group or command. */
        private fun atom(): String {
            val c = src[pos++]
            return when {
                c == '{' -> sequence('}')
                c == '\\' -> command()
                c.isWhitespace() -> ""
                c == '~' -> " "
                c == '\'' -> "′"
                c == '=' -> " = "
                c == '<' || c == '>' -> " ${escape(c.toString())} "
                c == ',' -> ", "
                else -> escape(c.toString())
            }
        }

        private fun argument(): String {
            skipSpaces()
            if (pos >= src.length || src[pos] in "}^_&") throw Unsupported()
            if (++depth > MAX_DEPTH) throw Unsupported()
            return atom().trim().also { depth-- }
        }

        /** The unparsed contents of a `{…}` argument. */
        private fun rawArgument(): String {
            skipSpaces()
            if (pos >= src.length || src[pos] != '{') throw Unsupported()
            val close = src.indexOf('}', pos)
            val raw = if (close < 0) throw Unsupported() else src.substring(pos + 1, close)
            if (raw.any { it == '{' || it == '\\' || it == '$' }) throw Unsupported()
            pos = close + 1
            return raw
        }

        private fun skipSpaces() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        private fun command(): String {
            if (pos >= src.length) throw Unsupported()
            val start = pos
            while (pos < src.length && (src[pos] in 'a'..'z' || src[pos] in 'A'..'Z')) pos++
            if (pos == start) {
                return when (val c = src[pos++]) {
                    ',', ';', ':', ' ' -> " "
                    '!' -> ""
                    '%', '$', '#', '&', '_', '{', '}' -> escape(c.toString())
                    '|' -> "‖"
                    else -> throw Unsupported()
                }
            }
            val name = src.substring(start, pos)
            SYMBOLS[name]?.let { return it }
            RELATIONS[name]?.let { return " $it " }
            return when (name) {
                in FUNCTIONS -> "$FUNCTION_START$name "
                in IGNORED -> ""
                "left", "right" -> {
                    skipSpaces()
                    if (pos < src.length && src[pos] == '.') {
                        pos++
                        ""
                    } else {
                        argument()
                    }
                }
                "frac", "dfrac", "tfrac" -> "${grouped(argument())}/${grouped(argument())}"
                "sqrt" -> {
                    skipSpaces()
                    val index = if (pos < src.length && src[pos] == '[') {
                        pos++
                        sequence(']').trim()
                    } else {
                        ""
                    }
                    (if (index.isEmpty()) "" else script(index, raised = true)) + "√" + grouped(argument())
                }
                "text", "textrm", "textbf", "textit", "texttt", "mbox" -> escape(rawArgument())
                "operatorname" -> "${argument()} "
                "mathrm", "mathbf", "mathit", "mathsf", "mathtt", "mathcal", "boldsymbol", "bm" -> argument()
                "mathbb" -> argument().let { BLACKBOARD[it] ?: it }
                "hat", "bar", "overline", "tilde", "vec", "dot" -> {
                    val base = argument()
                    // A combining mark only covers one letter.
                    if (base.length == 1) base + ACCENTS.getValue(name) else throw Unsupported()
                }
                else -> throw Unsupported()
            }
        }

        private fun script(value: String, raised: Boolean): String {
            if (html) return if (raised) "<sup>$value</sup>" else "<sub>$value</sub>"
            val map = if (raised) SUPERSCRIPTS else SUBSCRIPTS
            val compact = value.replace(" ", "")
            if (compact.isNotEmpty() && compact.all { it in map }) return compact.map(map::getValue).joinToString("")
            return (if (raised) "^" else "_") + if (value.length == 1) value else "($value)"
        }

        private fun grouped(value: String): String =
            if (value.all { it.isLetterOrDigit() || it == '.' }) value else "($value)"

        private fun escape(value: String): String =
            if (html) value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;") else value
    }

    private val SPACES = Regex(" {2,}")
    /** Stands before a function name until it's known whether it needs a space: "n log n", "(log n". */
    private const val FUNCTION_START = "\u0001"
    private val FUNCTION_AFTER_OPERAND = Regex("(?<=[\\p{L}\\p{N})>])$FUNCTION_START")
    private const val UNARY_AFTER = "=(,[<>;≤≥≈≠∈→×·/±|"

    private val SYMBOLS = mapOf(
        "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ", "epsilon" to "ϵ", "varepsilon" to "ε",
        "zeta" to "ζ", "eta" to "η", "theta" to "θ", "vartheta" to "ϑ", "iota" to "ι", "kappa" to "κ",
        "lambda" to "λ", "mu" to "μ", "nu" to "ν", "xi" to "ξ", "pi" to "π", "rho" to "ρ", "sigma" to "σ",
        "tau" to "τ", "upsilon" to "υ", "phi" to "ϕ", "varphi" to "φ", "chi" to "χ", "psi" to "ψ", "omega" to "ω",
        "Gamma" to "Γ", "Delta" to "Δ", "Theta" to "Θ", "Lambda" to "Λ", "Xi" to "Ξ", "Pi" to "Π",
        "Sigma" to "Σ", "Upsilon" to "Υ", "Phi" to "Φ", "Psi" to "Ψ", "Omega" to "Ω",
        "infty" to "∞", "partial" to "∂", "nabla" to "∇", "sum" to "∑", "prod" to "∏", "int" to "∫",
        "forall" to "∀", "exists" to "∃", "emptyset" to "∅", "varnothing" to "∅", "neg" to "¬", "lnot" to "¬",
        "ell" to "ℓ", "hbar" to "ℏ", "Re" to "ℜ", "Im" to "ℑ", "prime" to "′", "circ" to "∘", "degree" to "°",
        "ldots" to "…", "dots" to "…", "cdots" to "⋯", "vdots" to "⋮", "top" to "⊤", "bot" to "⊥",
        "langle" to "⟨", "rangle" to "⟩", "lfloor" to "⌊", "rfloor" to "⌋", "lceil" to "⌈", "rceil" to "⌉",
        "lbrace" to "{", "rbrace" to "}", "vert" to "|", "Vert" to "‖", "quad" to " ", "qquad" to " "
    )

    /** Operators and relations, written with a space on each side. */
    private val RELATIONS = mapOf(
        "times" to "×", "cdot" to "·", "div" to "÷", "pm" to "±", "mp" to "∓", "ast" to "∗", "star" to "⋆",
        "le" to "≤", "leq" to "≤", "ge" to "≥", "geq" to "≥", "ne" to "≠", "neq" to "≠", "ll" to "≪", "gg" to "≫",
        "approx" to "≈", "equiv" to "≡", "sim" to "∼", "simeq" to "≃", "cong" to "≅", "propto" to "∝",
        "in" to "∈", "notin" to "∉", "ni" to "∋", "subset" to "⊂", "subseteq" to "⊆", "supset" to "⊃",
        "supseteq" to "⊇", "cup" to "∪", "cap" to "∩", "setminus" to "∖", "land" to "∧", "wedge" to "∧",
        "lor" to "∨", "vee" to "∨", "oplus" to "⊕", "otimes" to "⊗", "odot" to "⊙", "mid" to "|", "parallel" to "∥",
        "perp" to "⊥", "to" to "→", "rightarrow" to "→", "leftarrow" to "←", "leftrightarrow" to "↔",
        "Rightarrow" to "⇒", "Leftarrow" to "⇐", "Leftrightarrow" to "⇔", "implies" to "⇒", "iff" to "⇔",
        "mapsto" to "↦", "gets" to "←"
    )

    private val FUNCTIONS = setOf(
        "log", "ln", "lg", "exp", "sin", "cos", "tan", "cot", "sec", "csc", "arcsin", "arccos", "arctan",
        "sinh", "cosh", "tanh", "max", "min", "sup", "inf", "lim", "arg", "det", "dim", "ker", "gcd", "Pr"
    )

    private val IGNORED = setOf(
        "displaystyle", "textstyle", "limits", "nolimits", "big", "Big", "bigg", "Bigg", "bigl", "bigr", "Bigl", "Bigr"
    )

    private val BLACKBOARD = mapOf(
        "R" to "ℝ", "N" to "ℕ", "Z" to "ℤ", "Q" to "ℚ", "C" to "ℂ", "P" to "ℙ", "E" to "𝔼"
    )

    private val ACCENTS = mapOf(
        "hat" to "\u0302", "bar" to "\u0304", "overline" to "\u0304", "tilde" to "\u0303",
        "vec" to "\u20D7", "dot" to "\u0307"
    )

    private val SUPERSCRIPTS = "0123456789+−=()ni".zip("⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁻⁼⁽⁾ⁿⁱ").toMap()
    private val SUBSCRIPTS = "0123456789+−=()".zip("₀₁₂₃₄₅₆₇₈₉₊₋₌₍₎").toMap()
}
