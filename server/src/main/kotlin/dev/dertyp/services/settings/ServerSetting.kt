package dev.dertyp.services.settings

data class ServerSettingGroup(val id: String, val titleKey: String)

sealed class ServerSetting<T : Any>(
    val key: String,
    val group: ServerSettingGroup,
    val titleKey: String,
    val helperKey: String?,
    val default: T,
) {
    abstract fun decode(raw: String): T?

    abstract fun normalize(value: T): T

    fun encode(value: T): String = normalize(value).toString()

    class Bool(
        key: String,
        group: ServerSettingGroup,
        titleKey: String,
        helperKey: String? = null,
        default: Boolean,
    ) : ServerSetting<Boolean>(key, group, titleKey, helperKey, default) {
        override fun decode(raw: String): Boolean? = raw.toBooleanStrictOrNull()

        override fun normalize(value: Boolean): Boolean = value
    }

    class IntRange(
        key: String,
        group: ServerSettingGroup,
        titleKey: String,
        helperKey: String? = null,
        default: Int,
        val min: Int,
        val max: Int,
    ) : ServerSetting<Int>(key, group, titleKey, helperKey, default) {
        init {
            require(min <= max) { "Setting '$key' has min $min above max $max" }
            require(default in min..max) { "Setting '$key' has default $default outside $min..$max" }
        }

        override fun decode(raw: String): Int? = raw.toIntOrNull()

        override fun normalize(value: Int): Int = value.coerceIn(min, max)

        fun accepts(value: Int): Boolean = value in min..max
    }
}
