package net.mspanc.twinsenradio.phone

/** Pure classification & deduplication model for the in-app Cast Speaker Manager. */
internal object PhoneCastSpeakerState {
    enum class SpeakerKind { DISPLAY, SPEAKER, GROUP }

    data class RouteRecord(
        val id: String,
        val name: String,
        val kind: SpeakerKind,
        val volume: Int? = null,
        val volumeMax: Int = 0,
        val subtitle: String? = null
    )

    data class ActiveSpeaker(
        val id: String,
        val name: String,
        val kind: SpeakerKind,
        val canDeselect: Boolean,
        val volume: Int?,
        val volumeMax: Int
    )

    data class AvailableSpeaker(
        val id: String,
        val name: String,
        val kind: SpeakerKind,
        val canAddToGroup: Boolean,
        val subtitle: String?
    )

    data class Snapshot(
        val activeSpeakers: List<ActiveSpeaker>,
        val availableSpeakers: List<AvailableSpeaker>
    )

    fun canonicalKey(routeId: String): String =
        routeId.trim().substringAfterLast(':').lowercase(java.util.Locale.ROOT)

    fun classifyKind(
        isGroup: Boolean,
        isTvOrDisplay: Boolean,
        description: String? = null
    ): SpeakerKind {
        if (isGroup) return SpeakerKind.GROUP
        val desc = description?.lowercase(java.util.Locale.ROOT).orEmpty()
        if ("group" in desc) return SpeakerKind.GROUP
        if (isTvOrDisplay || "hub" in desc || "display" in desc || "tv" in desc) {
            return SpeakerKind.DISPLAY
        }
        return SpeakerKind.SPEAKER
    }

    /**
     * Combines active/selectable/deselectable MediaRouter2 routes with discovered AndroidX
     * MediaRouter routes so the dialog shows live group members, `+ Add` speakers, and
     * one-tap `Switch` speakers/groups without duplicate rows.
     */
    fun build(
        selectedMr2: List<RouteRecord>,
        deselectableIds: Set<String>,
        selectableMr2: List<RouteRecord>,
        discoveredAx: List<RouteRecord>,
        selectedAxId: String?,
        fallbackActiveName: String?,
        fallbackActiveId: String?
    ): Snapshot {
        val axByKey = discoveredAx.associateBy { canonicalKey(it.id) }
        val deselectableKeys = deselectableIds.map(::canonicalKey).toSet()

        val activeList = mutableListOf<ActiveSpeaker>()
        val activeKeys = linkedSetOf<String>()
        val activeNames = linkedSetOf<String>()

        for (route in selectedMr2) {
            val key = canonicalKey(route.id)
            if (!activeKeys.add(key)) continue
            activeNames.add(route.name.trim().lowercase(java.util.Locale.ROOT))
            val axMatch = axByKey[key]
            val vol = axMatch?.volume ?: route.volume
            val volMax = if (axMatch != null && axMatch.volumeMax > 0) axMatch.volumeMax else route.volumeMax
            activeList.add(
                ActiveSpeaker(
                    id = route.id,
                    name = route.name,
                    kind = route.kind,
                    canDeselect = key in deselectableKeys,
                    volume = vol?.takeIf { volMax > 0 },
                    volumeMax = volMax
                )
            )
        }

        if (activeList.isEmpty()) {
            val selectedAx = selectedAxId?.let { axByKey[canonicalKey(it)] }
            if (selectedAx != null) {
                val key = canonicalKey(selectedAx.id)
                activeKeys.add(key)
                activeNames.add(selectedAx.name.trim().lowercase(java.util.Locale.ROOT))
                activeList.add(
                    ActiveSpeaker(
                        id = selectedAx.id,
                        name = selectedAx.name,
                        kind = selectedAx.kind,
                        canDeselect = false,
                        volume = selectedAx.volume?.takeIf { selectedAx.volumeMax > 0 },
                        volumeMax = selectedAx.volumeMax
                    )
                )
            } else if (!fallbackActiveName.isNullOrBlank()) {
                val id = fallbackActiveId?.takeIf { it.isNotBlank() } ?: fallbackActiveName
                activeKeys.add(canonicalKey(id))
                activeNames.add(fallbackActiveName.trim().lowercase(java.util.Locale.ROOT))
                activeList.add(
                    ActiveSpeaker(
                        id = id,
                        name = fallbackActiveName,
                        kind = SpeakerKind.SPEAKER,
                        canDeselect = false,
                        volume = null,
                        volumeMax = 0
                    )
                )
            }
        }

        val availableList = mutableListOf<AvailableSpeaker>()
        val seenAvailableKeys = linkedSetOf<String>()
        selectedAxId?.let { seenAvailableKeys.add(canonicalKey(it)) }
        seenAvailableKeys.addAll(activeKeys)

        for (route in selectableMr2) {
            val key = canonicalKey(route.id)
            if (!seenAvailableKeys.add(key)) continue
            availableList.add(
                AvailableSpeaker(
                    id = route.id,
                    name = route.name,
                    kind = route.kind,
                    canAddToGroup = true,
                    subtitle = route.subtitle
                )
            )
        }

        for (route in discoveredAx) {
            val key = canonicalKey(route.id)
            if (key in seenAvailableKeys) continue
            // Avoid listing the exact same single speaker already active under a slightly different MR2/AX key.
            if (activeList.size == 1 && route.name.trim().lowercase(java.util.Locale.ROOT) in activeNames) continue
            seenAvailableKeys.add(key)
            availableList.add(
                AvailableSpeaker(
                    id = route.id,
                    name = route.name,
                    kind = route.kind,
                    canAddToGroup = false,
                    subtitle = route.subtitle
                )
            )
        }

        return Snapshot(
            activeSpeakers = activeList,
            availableSpeakers = availableList
        )
    }
}
