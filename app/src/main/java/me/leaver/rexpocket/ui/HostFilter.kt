package me.leaver.rexpocket.ui

import me.leaver.rexpocket.core.Phase

internal enum class HostFilterMode { All, Online, Selected }

/** A projection of Home's saved hosts. It never changes monitoring or terminal selection. */
internal data class HostFilter(
    val mode: HostFilterMode = HostFilterMode.All,
    /** Before the first manual selection, every saved host starts checked. */
    val selectedHostIds: Set<String>? = null,
) {
    fun includes(hostId: String, phase: Phase?): Boolean = when (mode) {
        HostFilterMode.All -> true
        HostFilterMode.Online -> phase == Phase.Live
        HostFilterMode.Selected -> isSelected(hostId)
    }

    fun isSelected(hostId: String): Boolean = selectedHostIds?.contains(hostId) ?: true

    fun selectMode(next: HostFilterMode, savedHostIds: Collection<String>): HostFilter = copy(
        mode = next,
        selectedHostIds = if (next == HostFilterMode.Selected && selectedHostIds == null) {
            savedHostIds.toSet()
        } else selectedHostIds,
    )

    fun toggle(hostId: String, savedHostIds: Collection<String>): HostFilter {
        val selected = selectedHostIds ?: savedHostIds.toSet()
        return copy(
            mode = HostFilterMode.Selected,
            selectedHostIds = if (hostId in selected) selected - hostId else selected + hostId,
        )
    }
}
