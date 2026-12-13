package com.wristai.ui.markdown

/**
 * 把常见 LaTeX 公式转成 Unicode 纯文本（手表上不值得带一个公式排版引擎）：
 * 希腊字母 / 运算符 / 上下标 / \frac / \sqrt / 重音 / \mathbb 等。认不出的命令原样保留名字。
 */
object Tex {
    private val symbols = mapOf(
        // 希腊字母
        "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ", "epsilon" to "ε", "varepsilon" to "ε",
        "zeta" to "ζ", "eta" to "η", "theta" to "θ", "vartheta" to "ϑ", "iota" to "ι", "kappa" to "κ",
        "lambda" to "λ", "mu" to "μ", "nu" to "ν", "xi" to "ξ", "pi" to "π", "varpi" to "ϖ", "rho" to "ρ",
        "sigma" to "σ", "varsigma" to "ς", "tau" to "τ", "upsilon" to "υ", "phi" to "φ", "varphi" to "φ",
        "chi" to "χ", "psi" to "ψ", "omega" to "ω",
        "Gamma" to "Γ", "Delta" to "Δ", "Theta" to "Θ", "Lambda" to "Λ", "Xi" to "Ξ", "Pi" to "Π",
        "Sigma" to "Σ", "Upsilon" to "Υ", "Phi" to "Φ", "Psi" to "Ψ", "Omega" to "Ω",
        // 运算与关系
        "times" to "×", "div" to "÷", "cdot" to "·", "pm" to "±", "mp" to "∓", "ast" to "∗", "star" to "⋆",
        "le" to "≤", "leq" to "≤", "ge" to "≥", "geq" to "≥", "ne" to "≠", "neq" to "≠", "approx" to "≈",
        "equiv" to "≡", "sim" to "∼", "simeq" to "≃", "cong" to "≅", "propto" to "∝", "ll" to "≪", "gg" to "≫",
        "infty" to "∞", "partial" to "∂", "nabla" to "∇", "sum" to "∑", "prod" to "∏", "int" to "∫",
        "iint" to "∬", "oint" to "∮", "in" to "∈", "notin" to "∉", "ni" to "∋", "subset" to "⊂",
        "subseteq" to "⊆", "supset" to "⊃", "supseteq" to "⊇", "cup" to "∪", "cap" to "∩", "emptyset" to "∅",
        "varnothing" to "∅", "forall" to "∀", "exists" to "∃", "neg" to "¬", "lnot" to "¬", "land" to "∧",
        "wedge" to "∧", "lor" to "∨", "vee" to "∨", "oplus" to "⊕", "otimes" to "⊗",
        "to" to "→", "rightarrow" to "→", "Rightarrow" to "⇒", "leftarrow" to "←", "gets" to "←",
        "Leftarrow" to "⇐", "leftrightarrow" to "↔", "Leftrightarrow" to "⇔", "iff" to "⇔", "implies" to "⇒",
        "mapsto" to "↦", "uparrow" to "↑", "downarrow" to "↓", "longrightarrow" to "⟶", "Longrightarrow" to "⟹",
        "angle" to "∠", "perp" to "⊥", "parallel" to "∥", "mid" to "∣", "degree" to "°", "circ" to "∘",
        "cdots" to "⋯", "ldots" to "…", "dots" to "…", "vdots" to "⋮", "ddots" to "⋱", "prime" to "′",
        "hbar" to "ℏ", "ell" to "ℓ", "Re" to "ℜ", "Im" to "ℑ", "aleph" to "ℵ", "therefore" to "∴",
        "because" to "∵", "triangle" to "△", "square" to "□", "checkmark" to "✓", "langle" to "⟨", "rangle" to "⟩",
        "lfloor" to "⌊", "rfloor" to "⌋", "lceil" to "⌈", "rceil" to "⌉", "vert" to "|", "Vert" to "‖",
        "lvert" to "|", "rvert" to "|", "backslash" to "\\",
        // 间距与排版命令：去掉
        "quad" to " ", "qquad" to "  ", "," to " ", ";" to " ", ":" to " ", "!" to "", " " to " ",
        "left" to "", "right" to "", "big" to "", "Big" to "", "bigg" to "", "Bigg" to "",
        "bigl" to "", "bigr" to "", "Bigl" to "", "Bigr" to "", "displaystyle" to "", "textstyle" to "",
        "limits" to "", "nolimits" to "", "nonumber" to "", "notag" to "", "hline" to "",
        // 转义字符
        "%" to "%", "$" to "$", "&" to "&", "#" to "#", "_" to "_", "{" to "{", "}" to "}",
    )

    /** 直接输出名字的函数名 */
    private val functions = setOf(
        "sin", "cos", "tan", "cot", "sec", "csc", "arcsin", "arccos", "arctan", "sinh", "cosh", "tanh",
        "log", "ln", "lg", "exp", "lim", "max", "min", "sup", "inf", "det", "gcd", "deg", "dim", "ker", "arg", "mod",
    )

    /** 只取花括号里文字的命令 */
    private val textual = setOf(
        "text", "mathrm", "mathbf", "mathit", "mathsf", "mathtt", "textbf", "textit", "textrm", "operatorname",
        "mbox", "boldsymbol", "bm", "mathcal", "mathscr", "mathfrak", "emph",
    )

    private val accents = mapOf(
        "hat" to '̂', "widehat" to '̂', "bar" to '̄', "overline" to '̅', "vec" to '⃗',
        "dot" to '̇', "ddot" to '̈', "tilde" to '̃', "widetilde" to '̃', "underline" to '̲',
    )

    private val blackboard = mapOf('R' to "ℝ", 'N' to "ℕ", 'Z' to "ℤ", 'Q' to "ℚ", 'C' to "ℂ", 'P' to "ℙ", 'E' to "𝔼")

    private const val SUP_SRC = "0123456789+-=()abcdefghijklmnoprstuvwxyzABDEGHIJKLMNOPRTUVW"
    private const val SUP_DST = "⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁻⁼⁽⁾ᵃᵇᶜᵈᵉᶠᵍʰⁱʲᵏˡᵐⁿᵒᵖʳˢᵗᵘᵛʷˣʸᶻᴬᴮᴰᴱᴳᴴᴵᴶᴷᴸᴹᴺᴼᴾᴿᵀᵁⱽᵂ"
    private const val SUB_SRC = "0123456789+-=()aehijklmnoprstuvx"
    private const val SUB_DST = "₀₁₂₃₄₅₆₇₈₉₊₋₌₍₎ₐₑₕᵢⱼₖₗₘₙₒₚᵣₛₜᵤᵥₓ"

    /** 流式输出时公式经常是残缺的（如以 \not 结尾）；任何解析异常都退回原文，绝不能让渲染崩溃 */
    fun toUnicode(src: String): String = try {
        convert(src)
    } catch (e: Throwable) {
        src
    }

    /** 不带兜底的转换，测试用来确认残缺输入本身不会抛异常 */
    internal fun convert(src: String): String = Reader(src).readAll().replace(Regex(" {2,}"), " ").trim()

    private fun script(s: String, sup: Boolean): String {
        val from = if (sup) SUP_SRC else SUB_SRC
        val to = if (sup) SUP_DST else SUB_DST
        val t = s.replace(" ", "")
        if (t.isNotEmpty() && t.all { c -> from.indexOf(c) >= 0 || (sup && (c == '′' || c == '∘' || c == '°')) }) {
            return t.map { c ->
                when (c) {
                    '′' -> "′"
                    '∘', '°' -> "°"
                    else -> to[from.indexOf(c)].toString()
                }
            }.joinToString("")
        }
        val mark = if (sup) "^" else "_"
        return if (t.length == 1) "$mark$t" else "$mark($t)"
    }

    /** 分子分母是单个「词」时不加括号：1/2、a/b；复杂的加括号 */
    private fun wrap(s: String): String =
        if (s.length <= 1 || s.all { it.isLetterOrDigit() || it == '.' }) s else "($s)"

    private class Reader(val s: String) {
        var i = 0

        fun readAll(): String {
            val sb = StringBuilder()
            while (i < s.length) sb.append(readAtom(top = true))
            return sb.toString()
        }

        /** 读一个花括号组，或单个字符 / 命令 */
        fun readArg(): String {
            while (i < s.length && s[i] == ' ') i++
            if (i >= s.length) return ""
            if (s[i] == '{') {
                i++
                val sb = StringBuilder()
                while (i < s.length && s[i] != '}') sb.append(readAtom(top = false))
                if (i < s.length) i++ // 跳过 }
                return sb.toString()
            }
            return readAtom(top = false)
        }

        /** 方括号可选参数，如 \sqrt[3]{x} */
        fun readOptional(): String? {
            if (i < s.length && s[i] == '[') {
                val end = s.indexOf(']', i)
                if (end > i) {
                    val v = s.substring(i + 1, end)
                    i = end + 1
                    return toUnicode(v)
                }
            }
            return null
        }

        fun readAtom(top: Boolean): String {
            if (i >= s.length) return ""
            val c = s[i]
            return when {
                c == '\\' -> readCommand()
                c == '^' -> { i++; script(readArg(), sup = true) }
                c == '_' -> { i++; script(readArg(), sup = false) }
                c == '{' -> readArg()
                c == '}' -> { i++; "" } // 多余的右括号
                c == '&' -> { i++; " " }
                c == '~' -> { i++; " " }
                else -> { i++; c.toString() }
            }
        }

        fun readCommand(): String {
            i++ // 跳过 \
            if (i >= s.length) return ""
            val start = i
            if (s[i].isLetter()) {
                while (i < s.length && s[i].isLetter()) i++
            } else {
                i++
            }
            val name = s.substring(start, i)
            symbols[name]?.let { return it }
            if (name in functions) return "$name "
            return when (name) {
                "\\" -> "\n"
                "frac", "dfrac", "tfrac", "cfrac" -> {
                    val a = readArg()
                    val b = readArg()
                    "${wrap(a)}/${wrap(b)}"
                }
                "binom", "dbinom", "tbinom" -> {
                    val n = readArg()
                    val k = readArg()
                    "C($n,$k)"
                }
                "sqrt" -> {
                    val n = readOptional()
                    val x = readArg()
                    val root = when (n) {
                        null, "2" -> "√"
                        "3" -> "∛"
                        "4" -> "∜"
                        else -> script(n, sup = true) + "√"
                    }
                    root + wrap(x)
                }
                "mathbb" -> readArg().map { ch -> blackboard[ch] ?: ch.toString() }.joinToString("")
                "boxed" -> "[" + readArg() + "]"
                "begin", "end" -> {
                    readArg()
                    // array 之类的列格式参数 {cc}
                    if (name == "begin" && i < s.length && s[i] == '{') readArg()
                    if (name == "begin") "" else "\n"
                }
                "color", "textcolor" -> { readArg(); "" }
                "label", "tag" -> { readArg(); "" }
                in textual -> readArg()
                in accents.keys -> {
                    val x = readArg()
                    if (x.length == 1) x + accents.getValue(name) else "$x${accents.getValue(name)}"
                }
                "not" -> {
                    val x = readArg()
                    when (x) {
                        "=" -> "≠"
                        "∈" -> "∉"
                        "⊂" -> "⊄"
                        else -> "¬$x"
                    }
                }
                else -> name
            }
        }
    }
}
