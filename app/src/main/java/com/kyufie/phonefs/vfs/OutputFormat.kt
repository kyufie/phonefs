package com.kyufie.phonefs.vfs

/** Result of reading a readable VFS file node. */
sealed interface VfsOutput {
    data class Text(val text: String) : VfsOutput

    class Binary(val bytes: ByteArray) : VfsOutput {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Binary) return false
            return bytes.contentEquals(other.bytes)
        }

        override fun hashCode(): Int = bytes.contentHashCode()

        override fun toString(): String = "Binary(${bytes.size} bytes)"
    }
}

/** Standardized measurement units exposed in generated README format entries. */
enum class VfsUnit(val symbol: String) {
    PERCENT("%"),
    MILLISECONDS("ms"),
    SECONDS("s"),
    BYTES("B"),
    MILLIVOLTS("mV"),
    MICROAMPERES("uA"),
    MICROAMPERE_HOURS("uAh"),
    CELSIUS("C"),
    HZ("Hz"),
    DPI("dpi"),
    PIXELS("px"),
    DEGREES("deg"),
    DBM("dBm"),
    MBPS("Mbps"),
    MHZ("MHz"),
    LUX("lux"),
    CENTIMETERS("cm"),
    METERS("m"),
    METERS_PER_SECOND("m/s"),
    METERS_PER_SECOND_SQ("m/s^2"),
    RADIANS_PER_SECOND("rad/s"),
    MICROTESLA("uT"),
    HECTOPASCALS("hPa")
}

/** Width and height in pixels, formatted as `<width>x<height>\n`. */
data class Dimensions(val width: Int, val height: Int)

/**
 * Closed set of output format descriptors owned by core VFS.
 *
 * Every [ReadableFileNode] and [WatchableFileNode] binds its output type [T] to an [OutputFormat],
 * constraining node implementations at compile time while centralizing wire formatting and
 * schema introspection in VFS core.
 */
sealed interface OutputFormat<T> {
    fun describe(): String
}

/** Text-producing [OutputFormat] variants formatted by core VFS into UTF-8 wire strings. */
sealed interface TextOutputFormat<T> : OutputFormat<T> {
    fun format(value: T): String
    fun formatInline(value: T): String
}

object OutputFormats {
    data object Bool : TextOutputFormat<Boolean> {
        override fun formatInline(value: Boolean): String = if (value) "true" else "false"
        override fun format(value: Boolean): String = "${formatInline(value)}\n"
        override fun describe(): String = "bool"
    }

    data object Integer : TextOutputFormat<Int> {
        override fun formatInline(value: Int): String = value.toString()
        override fun format(value: Int): String = "$value\n"
        override fun describe(): String = "int"
    }

    data object LongInteger : TextOutputFormat<Long> {
        override fun formatInline(value: Long): String = value.toString()
        override fun format(value: Long): String = "$value\n"
        override fun describe(): String = "long"
    }

    data object FloatDecimal : TextOutputFormat<Float> {
        override fun formatInline(value: Float): String = value.toString()
        override fun format(value: Float): String = "$value\n"
        override fun describe(): String = "float"
    }

    data object DoubleDecimal : TextOutputFormat<Double> {
        override fun formatInline(value: Double): String = value.toString()
        override fun format(value: Double): String = "$value\n"
        override fun describe(): String = "double"
    }

    data object DimensionsValue : TextOutputFormat<Dimensions> {
        override fun formatInline(value: Dimensions): String = "${value.width}x${value.height}"
        override fun format(value: Dimensions): String = "${formatInline(value)}\n"
        override fun describe(): String = "dimensions(<width>x<height>)"
    }

    /** Single line of plain text; rejects line breaks to preserve line-oriented VFS invariants. */
    data class Line(val allowBlank: Boolean = true) : TextOutputFormat<String> {
        override fun formatInline(value: String): String {
            require(!value.contains('\n') && !value.contains('\r')) {
                "Line output must not contain line breaks"
            }
            if (!allowBlank) {
                require(value.isNotBlank()) { "Line output must not be blank" }
            }
            return value
        }

        override fun format(value: String): String = "${formatInline(value)}\n"

        override fun describe(): String = "line"
    }

    /** Single line with backslashes, tabs, newlines, and C0/C1 control characters escaped. */
    data object EscapedLine : TextOutputFormat<String> {
        override fun formatInline(value: String): String = escapeControlChars(value)
        override fun format(value: String): String = "${formatInline(value)}\n"
        override fun describe(): String = "escaped_line"
    }

    /** Finite set of lowercase wire tokens backed by [choices], queryable via [tokens]. */
    class Choice<E : Any>(
        val choices: List<E>,
        val wireName: (E) -> String
    ) : TextOutputFormat<E> {
        val tokens: List<String> = choices.map(wireName)

        init {
            require(choices.isNotEmpty()) { "Choice must declare at least one option" }
            require(tokens.distinct().size == tokens.size) {
                "Choice tokens must be unique: $tokens"
            }
            for (token in tokens) {
                require(token.isNotEmpty() && token == token.lowercase() && !token.any { it.isISOControl() }) {
                    "Invalid choice token '$token': expected non-empty lowercase plain text"
                }
            }
        }

        override fun formatInline(value: E): String = wireName(value)
        override fun format(value: E): String = "${formatInline(value)}\n"
        override fun describe(): String = "choice(${tokens.joinToString(", ")})"
    }

    /** Wraps a non-null [inner] format to permit `null`, emitting [absentToken] when absent. */
    class Optional<T : Any>(
        val inner: TextOutputFormat<T>,
        val absentToken: String = "none"
    ) : TextOutputFormat<T?> {
        init {
            require(!absentToken.contains('\n') && !absentToken.contains('\r')) {
                "Absent token must be single-line"
            }
        }

        override fun formatInline(value: T?): String =
            value?.let { inner.formatInline(it) } ?: absentToken

        override fun format(value: T?): String =
            if (value == null) "$absentToken\n" else inner.format(value)

        override fun describe(): String =
            if (absentToken.isEmpty()) "${inner.describe()}?" else "${inner.describe()} (or $absentToken)"
    }

    /** Joins a list of [itemFormat] values on a single line with [separator], or [emptyToken] if empty. */
    class Delimited<E>(
        val itemFormat: TextOutputFormat<E>,
        val separator: String = " ",
        val emptyToken: String? = "none"
    ) : TextOutputFormat<List<E>> {
        init {
            require(!separator.contains('\n') && !separator.contains('\r')) {
                "Separator must be single-line"
            }
            if (emptyToken != null) {
                require(!emptyToken.contains('\n') && !emptyToken.contains('\r')) {
                    "Empty token must be single-line"
                }
            }
        }

        override fun formatInline(value: List<E>): String {
            if (value.isEmpty()) return emptyToken ?: ""
            return value.joinToString(separator) { itemFormat.formatInline(it) }
        }

        override fun format(value: List<E>): String = "${formatInline(value)}\n"

        override fun describe(): String = buildString {
            append("delimited(").append(itemFormat.describe()).append(", sep=").append(describeSeparator(separator))
            if (emptyToken != null) {
                append(", empty=").append(emptyToken)
            }
            append(')')
        }
    }

    /** Named column extractor paired with its column [TextOutputFormat]. */
    class Field<R, V>(
        val name: String,
        val format: TextOutputFormat<V>,
        val extract: (R) -> V
    ) {
        fun formatCell(row: R): String = format.formatInline(extract(row))
    }

    /** Single delimited record line composed of typed [fields]. */
    class Row<R>(
        val fields: List<Field<R, *>>,
        val separator: String = "\t"
    ) : TextOutputFormat<R> {
        init {
            require(fields.isNotEmpty()) { "Row must declare at least one field" }
            require(!separator.contains('\n') && !separator.contains('\r')) {
                "Row separator must be single-line"
            }
        }

        override fun formatInline(value: R): String =
            fields.joinToString(separator) { it.formatCell(value) }

        override fun format(value: R): String = "${formatInline(value)}\n"

        override fun describe(): String {
            val cols = fields.joinToString(", ") { "${it.name}:${it.format.describe()}" }
            return if (separator == "\t") {
                "row($cols)"
            } else {
                "row($cols, sep=${describeSeparator(separator)})"
            }
        }
    }

    /** Multi-line list formatted one item per line via [rowFormat], or [emptyToken] if empty. */
    class Lines<R>(
        val rowFormat: TextOutputFormat<R>,
        val emptyToken: String? = null
    ) : TextOutputFormat<List<R>> {
        init {
            if (emptyToken != null) {
                require(!emptyToken.contains('\n') && !emptyToken.contains('\r')) {
                    "Empty token must be single-line"
                }
            }
        }

        override fun formatInline(value: List<R>): String {
            throw UnsupportedOperationException("Multi-line format cannot be embedded inline")
        }

        override fun format(value: List<R>): String {
            if (value.isEmpty()) {
                return emptyToken?.let { "$it\n" } ?: ""
            }
            return value.joinToString("") { rowFormat.format(it) }
        }

        override fun describe(): String = buildString {
            append("lines(").append(rowFormat.describe())
            if (emptyToken != null) {
                append(", empty=").append(emptyToken)
            }
            append(')')
        }
    }

    /** Confirmation token for actions that return `"ok\n"`. */
    data object Ok : TextOutputFormat<Unit> {
        override fun formatInline(value: Unit): String = "ok"
        override fun format(value: Unit): String = "ok\n"
        override fun describe(): String = "ok"
    }

    /** Raw byte payload for binary readable or action nodes. */
    data object Binary : OutputFormat<ByteArray> {
        override fun describe(): String = "binary"
    }

    private fun describeSeparator(separator: String): String = when (separator) {
        "\t" -> "tab"
        " " -> "' '"
        else -> "'$separator'"
    }

    fun <E : Enum<E>> enumChoice(entries: List<E>, wireName: (E) -> String): Choice<E> =
        Choice(entries, wireName)

    fun <R, V> field(name: String, format: TextOutputFormat<V>, extract: (R) -> V): Field<R, V> =
        Field(name, format, extract)

    /** Escapes backslashes, tabs, newlines, and C0/C1 control characters into printable escapes. */
    fun escapeControlChars(value: String): String {
        val sb = StringBuilder(value.length)
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '\t' -> sb.append("\\t")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                else -> {
                    val code = ch.code
                    if (code < 0x20 || code == 0x7F || code in 0x80..0x9F) {
                        sb.append("\\x")
                        sb.append(code.toString(16).padStart(2, '0'))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        return sb.toString()
    }
}
