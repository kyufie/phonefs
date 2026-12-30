package com.kyufie.phonefs.vfs

sealed interface ArgType {
    fun parse(name: String, raw: String): Any
    fun describe(): String

    data class Text(val allowBlank: Boolean = false) : ArgType {
        override fun parse(name: String, raw: String): String {
            if (!allowBlank && raw.isBlank()) {
                throw ProviderException.InvalidValueException("Argument '$name' must not be blank")
            }
            return raw
        }

        override fun describe(): String = "text"
    }

    data class Integer(val min: Int? = null, val max: Int? = null) : ArgType {
        init {
            if (min != null && max != null) {
                require(min <= max) { "Integer min ($min) must be <= max ($max)" }
            }
        }

        override fun parse(name: String, raw: String): Int {
            val parsed = raw.toIntOrNull()
                ?: throw ProviderException.InvalidValueException("Argument '$name' must be an integer: $raw")
            if (min != null && parsed < min) {
                throw ProviderException.InvalidValueException("Argument '$name' must be >= $min: $parsed")
            }
            if (max != null && parsed > max) {
                throw ProviderException.InvalidValueException("Argument '$name' must be <= $max: $parsed")
            }
            return parsed
        }

        override fun describe(): String = when {
            min != null && max != null -> "int($min..$max)"
            min != null -> "int(>=$min)"
            max != null -> "int(<=$max)"
            else -> "int"
        }
    }

    object Bool : ArgType {
        override fun parse(name: String, raw: String): Boolean = when (raw.lowercase()) {
            "true", "1" -> true
            "false", "0" -> false
            else -> throw ProviderException.InvalidValueException(
                "Argument '$name' must be a boolean (true/false/1/0): $raw"
            )
        }

        override fun describe(): String = "bool"
    }

    data class Choice(val values: List<String>) : ArgType {
        override fun parse(name: String, raw: String): String {
            if (values.isEmpty()) {
                throw ProviderException.InvalidValueException("Argument '$name' has no valid choices")
            }
            if (raw !in values) {
                throw ProviderException.InvalidValueException(
                    "Argument '$name' must be one of ${values.joinToString(", ")}: $raw"
                )
            }
            return raw
        }

        override fun describe(): String = "choice(${values.joinToString(", ")})"
    }
}

data class ActionArg(
    val name: String,
    val type: ArgType,
    val required: Boolean = false,
    val default: String? = null,
    val doc: String,
    val unit: VfsUnit? = null
) {
    init {
        require(name.isNotBlank()) { "ActionArg name must not be blank" }
        require(!name.contains('=')) { "ActionArg name must not contain '=': $name" }
        require(!(required && default != null)) {
            "ActionArg '$name' cannot be both required and have a default"
        }
        if (default != null) {
            try {
                type.parse(name, default)
            } catch (e: ProviderException.InvalidValueException) {
                throw IllegalArgumentException("Invalid default for ActionArg '$name': ${e.message}", e)
            }
        }
    }
}

class ActionArgs(private val values: Map<String, Any>) {
    fun string(name: String): String =
        optionalString(name) ?: error("Missing string argument: $name")

    fun optionalString(name: String): String? {
        val value = values[name] ?: return null
        return value as? String ?: error("Argument '$name' is not a String")
    }

    fun int(name: String): Int =
        optionalInt(name) ?: error("Missing int argument: $name")

    fun optionalInt(name: String): Int? {
        val value = values[name] ?: return null
        return value as? Int ?: error("Argument '$name' is not an Int")
    }

    fun bool(name: String): Boolean =
        optionalBool(name) ?: error("Missing bool argument: $name")

    fun optionalBool(name: String): Boolean? {
        val value = values[name] ?: return null
        return value as? Boolean ?: error("Argument '$name' is not a Boolean")
    }
}

sealed interface ActionOutput {
    data object Ok : ActionOutput

    data class Text(val text: String) : ActionOutput {
        init {
            require(text.isNotEmpty()) { "ActionOutput.Text must not be empty" }
        }
    }

    class Binary(val bytes: ByteArray) : ActionOutput {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Binary) return false
            return bytes.contentEquals(other.bytes)
        }

        override fun hashCode(): Int = bytes.contentHashCode()

        override fun toString(): String = "Binary(${bytes.size} bytes)"
    }
}

object ActionArgParser {
    fun parse(specs: List<ActionArg>, rawArgs: List<String>): ActionArgs {
        val specsByName = specs.associateBy { it.name }
        val parsed = linkedMapOf<String, Any>()
        var nextPositionalIndex = 0
        var namedStarted = false

        for (token in rawArgs) {
            val eqIndex = token.indexOf('=')
            if (eqIndex <= 0 && !namedStarted) {
                val spec = specs.getOrNull(nextPositionalIndex)
                    ?: throw ProviderException.InvalidValueException("Too many positional arguments: $token")
                if (spec.name in parsed) throw ProviderException.InvalidValueException("Duplicate argument: ${spec.name}")
                parsed[spec.name] = spec.type.parse(spec.name, token)
                nextPositionalIndex++
                continue
            }
            if (eqIndex <= 0) {
                throw ProviderException.InvalidValueException("Positional argument after named argument: $token")
            }
            namedStarted = true

            val key = token.substring(0, eqIndex)
            val rawValue = token.substring(eqIndex + 1)
            val spec = specsByName[key] ?: throw ProviderException.InvalidValueException(
                "Unknown argument '$key'" + if (specs.isNotEmpty()) {
                    " (expected: ${specs.joinToString(", ") { it.name }})"
                } else {
                    ""
                }
            )

            if (key in parsed) {
                throw ProviderException.InvalidValueException("Duplicate argument: $key")
            }

            parsed[key] = spec.type.parse(key, rawValue)
        }

        val missing = specs.filter { it.required && it.name !in parsed }
        if (missing.isNotEmpty()) {
            throw ProviderException.InvalidValueException(
                "Missing required argument(s): ${missing.joinToString(", ") { it.name }}" +
                    " (expected: ${specs.joinToString(", ") { it.name }})"
            )
        }

        for (spec in specs) {
            if (spec.name !in parsed && spec.default != null) {
                parsed[spec.name] = spec.type.parse(spec.name, spec.default)
            }
        }

        return ActionArgs(parsed)
    }
}
