package dev.dertyp.services.settings

class ServerSettingsRegistry(val settings: List<ServerSetting<*>>) {
    private val byKey: Map<String, ServerSetting<*>> = settings.associateBy { it.key }

    init {
        val duplicates = settings.groupBy { it.key }.filterValues { it.size > 1 }.keys
        require(duplicates.isEmpty()) { "Duplicate server setting keys: $duplicates" }
        val groupTitles = settings.groupBy { it.group.id }.filterValues { group -> group.map { it.group }.distinct().size > 1 }.keys
        require(groupTitles.isEmpty()) { "Server setting groups declared more than once: $groupTitles" }
    }

    fun groups(): Map<ServerSettingGroup, List<ServerSetting<*>>> = settings.groupBy { it.group }

    fun contains(setting: ServerSetting<*>): Boolean = byKey[setting.key] === setting
}
