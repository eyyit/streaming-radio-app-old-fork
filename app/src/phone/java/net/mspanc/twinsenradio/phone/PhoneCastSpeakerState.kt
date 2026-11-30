package net.mspanc.twinsenradio.phone

import java.util.Locale

/** Pure classification, controller matching & deduplication model for the in-app Cast Speaker Manager. */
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

    data class Mr2ControllerCandidate(
        val controllerId: String,
        val selectedRouteIds: List<String>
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
        routeId.trim().substringAfterLast(':').lowercase(Locale.ROOT)

    fun classifyKind(
        isGroup: Boolean,
        isTvOrDisplay: Boolean,
        description: String? = null
    ): SpeakerKind {
        if (isGroup) return SpeakerKind.GROUP
        val desc = description?.lowercase(Locale.ROOT).orEmpty()
        if ("group" in desc) return SpeakerKind.GROUP
        if (isTvOrDisplay || "hub" in desc || "display" in desc || "tv" in desc) {
            return SpeakerKind.DISPLAY
        }
        return SpeakerKind.SPEAKER
    }

    /**
     * Binds strictly to a non-system MR2 controller demonstrably associated with the current
     * Cast session (via Cast deviceId or verified Cast-provider AndroidX route/member IDs).
     * Never falls back to an unrelated controller when identity is ambiguous.
     */
    fun matchMr2ControllerId(
        candidates: List<Mr2ControllerCandidate>,
        castDeviceId: String?,
        verifiedAxMemberIds: Set<String>
    ): String? {
        if (candidates.isEmpty()) return null
        val deviceKey = castDeviceId?.takeIf { it.isNotBlank() }?.let(::canonicalKey)
        if (deviceKey != null) {
            val byDevice = candidates.filter { ctrl ->
                ctrl.selectedRouteIds.any { id ->
                    canonicalKey(id) == deviceKey || id.endsWith(":$castDeviceId")
                }
            }
            if (byDevice.size == 1) return byDevice.single().controllerId
            if (byDevice.size > 1) return null
        }
        val axKeys = verifiedAxMemberIds.filter { it.isNotBlank() }.map(::canonicalKey).toSet()
        if (axKeys.isNotEmpty()) {
            val byAx = candidates.filter { ctrl ->
                ctrl.selectedRouteIds.any { id ->
                    "cast" in id.lowercase(Locale.ROOT) && canonicalKey(id) in axKeys
                }
            }
            if (byAx.size == 1) return byAx.single().controllerId
        }
        return null
    }

    /**
     * Combines active/selectable/deselectable MediaRouter2 routes with discovered AndroidX
     * MediaRouter routes using verified identity keys only (preserving distinct devices that
     * happen to share a display name).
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

        for (route in selectedMr2) {
            val key = canonicalKey(route.id)
            if (!activeKeys.add(key)) continue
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
