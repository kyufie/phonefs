package com.kyufie.phonefs.ssh

/** An `authorized_keys` line split into its options and the key with its comment. */
data class KeyLine(val options: List<String>, val key: String) {

    /** The unquoted value of [name], joining repeats as MINA does, or null if absent or valueless. */
    fun value(name: String): String? = options
        .filter { nameOf(it) == name && '=' in it }
        .map { it.substringAfter('=').removeSurrounding("\"") }
        .takeIf { it.isNotEmpty() }
        ?.joinToString(",")

    val shellDisabled: Boolean get() = options.any { nameOf(it) in SHELL_BLOCKERS }

    fun withShell(allowed: Boolean): KeyLine = when {
        allowed -> copy(options = options.filterNot { nameOf(it) in SHELL_BLOCKERS })
        shellDisabled -> this
        else -> copy(options = options + "no-shell")
    }

    /** Sets or, if [value] is null, removes a quoted option. An unchanged value is left as written. */
    fun withValue(name: String, value: String?): KeyLine {
        if (value == value(name)) return this
        val others = options.filterNot { nameOf(it) == name }
        return copy(options = if (value == null) others else others + "$name=\"$value\"")
    }

    /** What the line grants: everything except the key's comment and the order of options. */
    fun access(): Pair<List<String>, List<String>> =
        options.sorted() to key.split(WHITESPACE).take(2)

    override fun toString(): String =
        if (options.isEmpty()) key else "${options.joinToString(",")} $key"

    companion object {
        private val SHELL_BLOCKERS = setOf("no-shell", "no-pty", "restrict")
        private val WHITESPACE = Regex("\\s+")
        private val KEY_TYPE_PREFIXES = listOf("ssh-", "ecdsa-", "sk-")

        private fun nameOf(option: String) = option.substringBefore('=').trim().lowercase()

        fun parse(line: String): KeyLine {
            val text = line.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim()
            if (KEY_TYPE_PREFIXES.any { text.startsWith(it) }) return KeyLine(emptyList(), text)
            val options = mutableListOf<String>()
            var quoted = false
            var start = 0
            for ((i, c) in text.withIndex()) {
                if (c == '"') quoted = !quoted
                if (quoted || (c != ',' && c != ' ')) continue
                options.add(text.substring(start, i))
                start = i + 1
                if (c == ' ') return KeyLine(options.filter { it.isNotEmpty() }, text.substring(start).trim())
            }
            return KeyLine(emptyList(), text)
        }
    }
}
