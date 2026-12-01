package net.mspanc.twinsenradio.phone

import java.util.Locale

/** Pure classification, controller matching, capability gating & deduplication for the Cast Speaker Manager. */
internal object PhoneCastSpeakerState {
    enum class SpeakerKind { DISPLAY, SPEAKER, GROUP }

    data class RouteRecord(
        val id: String,
        val name: String,
        val kind: SpeakerKind,
        val volume: Int? = null,
        val volumeMax: Int = 0,
        val subtitle: String? = null,
        val aliases: Set<String> = emptySet(),
        val isAggregateOrGroupRoute: Boolean = false,
        val isDynamicGroupRoute: Boolean = false,
        val isSelectedRoute: Boolean = false,
        val hasWritableVolume: Boolean = false,
        val isVerifiedCastRoute: Boolean = true
    )

    data class Mr2ControllerCandidate(
        val controllerId: String,
        val selectedRouteIds: List<String>,
        val hasCastFeature: Boolean = true
    )

    data class ActiveSpeaker(
        val id: String,
        val name: String,
        val kind: SpeakerKind,
        val canDeselect: Boolean,
        val volume: Int?,
        val volumeMax: Int,
        val writableAxRouteId: String? = null,
        val writableVolumeMax: Int = 0,
        val migrationTargetRouteId: String? = null,
        val migrationTargetAliases: Set<String> = emptySet(),
        val migrationTargetName: String? = null,
        val migrationSurvivorIds: List<String> = emptyList(),
        val aliases: Set<String> = emptySet()
    )

    data class AvailableSpeaker(
        val id: String,
        val name: String,
        val kind: SpeakerKind,
        val canAddToGroup: Boolean,
        val subtitle: String?,
        val aliases: Set<String> = emptySet()
    )

    data class Snapshot(
        val activeSpeakers: List<ActiveSpeaker>,
        val addableSpeakers: List<AvailableSpeaker>,
        val switchableSpeakers: List<AvailableSpeaker> = emptyList(),
        val isIndividualMembershipKnown: Boolean = false
    ) {
        val availableSpeakers: List<AvailableSpeaker>
            get() = addableSpeakers + switchableSpeakers
    }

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

    private const val GMS_CAST_PROVIDER_PREFIX = "com.google.android.gms/.cast."

    fun isVerifiedGmsCastRouteId(routeId: String): Boolean =
        routeId.trim().startsWith(GMS_CAST_PROVIDER_PREFIX)

    private fun extractVerifiedGmsDeviceKey(value: String): String? =
        value.trim().takeIf(::isVerifiedGmsCastRouteId)?.let(::canonicalKey)

    private fun isRawDeviceId(value: String): Boolean {
        val trimmed = value.trim()
        return trimmed.isNotEmpty() && ':' !in trimmed && '/' !in trimmed
    }

    fun normalizedAliases(routeId: String, extraAliases: Iterable<String> = emptyList()): Set<String> {
        val out = linkedSetOf<String>()
        val trimmed = routeId.trim()
        if (trimmed.isNotEmpty()) out.add(trimmed)
        for (alias in extraAliases) {
            val clean = alias.trim()
            if (clean.isNotEmpty()) out.add(clean)
        }
        return out
    }

    /**
     * Symmetric, provider-verified device/route comparison.
     * Matches exact identifiers, verified GMS-to-GMS suffix equivalents, or verified GMS route IDs
     * against raw Cast device IDs in either direction. Never matches non-GMS providers by suffix.
     */
    fun routeMatchesAliases(
        routeId: String,
        routeAliases: Set<String>,
        targetAliases: Set<String>
    ): Boolean {
        val left = normalizedAliases(routeId, routeAliases)
        val right = targetAliases.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (left.isEmpty() || right.isEmpty()) return false

        val leftLower = left.map { it.lowercase(Locale.ROOT) }.toSet()
        val rightLower = right.map { it.lowercase(Locale.ROOT) }.toSet()
        if (leftLower.any { it in rightLower }) return true

        val leftGms = left.mapNotNull(::extractVerifiedGmsDeviceKey).toSet()
        val rightGms = right.mapNotNull(::extractVerifiedGmsDeviceKey).toSet()
        if (leftGms.any { it in rightGms }) return true

        val leftRaw = left.filter(::isRawDeviceId).map { it.lowercase(Locale.ROOT) }.toSet()
        val rightRaw = right.filter(::isRawDeviceId).map { it.lowercase(Locale.ROOT) }.toSet()
        return leftGms.any { it in rightRaw } || rightGms.any { it in leftRaw }
    }

    /**
     * Strictly resolves a unique, verified Cast AndroidX route for privileged mutations
     * (migration transfer target, Switch destination, or writable member volume).
     * Rejects non-Cast routes, aggregate/selected routes when standalone is required,
     * and any ambiguous multi-match.
     */
    fun matchUniqueVerifiedAxRoute(
        targetId: String,
        targetAliases: Set<String>,
        discoveredAx: List<RouteRecord>,
        excludeRouteId: String? = null,
        requireStandalone: Boolean = false,
        requireWritableVolume: Boolean = false
    ): RouteRecord? {
        val eligible = discoveredAx.filter { candidate ->
            candidate.isVerifiedCastRoute &&
                (excludeRouteId == null || candidate.id != excludeRouteId) &&
                (!requireStandalone || (!candidate.isAggregateOrGroupRoute && !candidate.isSelectedRoute && candidate.kind != SpeakerKind.GROUP)) &&
                (!requireWritableVolume || (candidate.hasWritableVolume && candidate.volumeMax > 0))
        }
        if (eligible.isEmpty()) return null

        val exactId = eligible.filter { it.id == targetId }
        if (exactId.size == 1) return exactId.single()
        if (exactId.size > 1) return null

        val normalizedTargetAliases = normalizedAliases(targetId, targetAliases)
            .map { it.lowercase(Locale.ROOT) }
            .toSet()
        if (normalizedTargetAliases.isNotEmpty()) {
            val byAlias = eligible.filter { candidate ->
                val candAliases = normalizedAliases(candidate.id, candidate.aliases)
                    .map { it.lowercase(Locale.ROOT) }
                candAliases.any { it in normalizedTargetAliases }
            }
            if (byAlias.size == 1) return byAlias.single()
            if (byAlias.size > 1) return null
        }

        val targetGmsKeys = normalizedAliases(targetId, targetAliases)
            .mapNotNull(::extractVerifiedGmsDeviceKey)
            .toSet()
        if (targetGmsKeys.isNotEmpty()) {
            val byVerifiedGms = eligible.filter { candidate ->
                val candGmsKeys = normalizedAliases(candidate.id, candidate.aliases)
                    .mapNotNull(::extractVerifiedGmsDeviceKey)
                candGmsKeys.any { it in targetGmsKeys }
            }
            if (byVerifiedGms.size == 1) return byVerifiedGms.single()
            if (byVerifiedGms.size > 1) return null
        }

        return null
    }

    /**
     * Binds strictly to a non-system Google Play Services Cast MR2 controller demonstrably
     * associated with the current Cast session (verified GMS Cast provider prefix + Cast feature,
     * matched uniquely via Cast deviceId or verified Cast-provider AndroidX route/member IDs).
     * Never matches unrelated providers (e.g. miracast) or ambiguous controllers.
     */
    fun matchMr2ControllerId(
        candidates: List<Mr2ControllerCandidate>,
        castDeviceId: String?,
        verifiedAxMemberIds: Set<String>
    ): String? {
        val castCandidates = candidates.filter { ctrl ->
            ctrl.hasCastFeature && ctrl.selectedRouteIds.any(::isVerifiedGmsCastRouteId)
        }
        if (castCandidates.isEmpty()) return null
        val deviceKey = castDeviceId?.takeIf { it.isNotBlank() }?.let(::canonicalKey)
        if (deviceKey != null) {
            val byDevice = castCandidates.filter { ctrl ->
                ctrl.selectedRouteIds.any { id ->
                    isVerifiedGmsCastRouteId(id) &&
                        (canonicalKey(id) == deviceKey || id.endsWith(":$castDeviceId"))
                }
            }
            if (byDevice.size == 1) return byDevice.single().controllerId
            if (byDevice.size > 1) return null
        }
        val axKeys = verifiedAxMemberIds.filter { it.isNotBlank() }.map(::canonicalKey).toSet()
        if (axKeys.isNotEmpty()) {
            val byAx = castCandidates.filter { ctrl ->
                ctrl.selectedRouteIds.any { id ->
                    isVerifiedGmsCastRouteId(id) && canonicalKey(id) in axKeys
                }
            }
            if (byAx.size == 1) return byAx.single().controllerId
        }
        return null
    }

    /** Read-only display enrichment only; NEVER merged into verified routing aliases. */
    private fun findDisplayOnlyVolumeMatch(
        route: RouteRecord,
        discoveredAx: List<RouteRecord>
    ): RouteRecord? {
        val key = canonicalKey(route.id)
        return discoveredAx.filter { canonicalKey(it.id) == key }.singleOrNull()
    }

    /**
     * Combines active/selectable/deselectable MediaRouter2 routes with discovered AndroidX
     * MediaRouter routes using verified identity keys only (preserving distinct devices that
     * happen to share a display name), splitting addable vs switch-only destinations and
     * capability-gating host migration strictly on uniquely matched standalone Cast routes.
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
        val axByKey = discoveredAx.groupBy { canonicalKey(it.id) }
            .mapValues { (_, list) -> list.singleOrNull() }
        val deselectableKeys = deselectableIds.map(::canonicalKey).toSet()
        val deselectableExact = deselectableIds.toSet()

        val activeRecords = mutableListOf<RouteRecord>()
        val activeList = mutableListOf<ActiveSpeaker>()
        val activeKeys = linkedSetOf<String>()
        var individualMembershipKnown = false

        for (route in selectedMr2) {
            val key = canonicalKey(route.id)
            if (!activeKeys.add(key)) continue
            // Strictly verified AX match ONLY may contribute aliases; display-only fallback is never merged!
            val strictAx = matchUniqueVerifiedAxRoute(
                targetId = route.id,
                targetAliases = route.aliases,
                discoveredAx = discoveredAx
            )
            val writableAx = matchUniqueVerifiedAxRoute(
                targetId = route.id,
                targetAliases = route.aliases,
                discoveredAx = discoveredAx,
                requireWritableVolume = true
            )
            val displayAx = strictAx ?: findDisplayOnlyVolumeMatch(route, discoveredAx)
            val vol = writableAx?.volume ?: displayAx?.volume ?: route.volume
            val volMax = when {
                writableAx != null && writableAx.volumeMax > 0 -> writableAx.volumeMax
                displayAx != null && displayAx.volumeMax > 0 -> displayAx.volumeMax
                else -> route.volumeMax
            }
            val verifiedAliases = normalizedAliases(
                route.id,
                route.aliases + (strictAx?.aliases.orEmpty()) + listOfNotNull(strictAx?.id)
            )
            activeRecords.add(route.copy(aliases = verifiedAliases))
            activeList.add(
                ActiveSpeaker(
                    id = route.id,
                    name = route.name,
                    kind = route.kind,
                    canDeselect = route.id in deselectableExact || key in deselectableKeys,
                    volume = vol?.takeIf { volMax > 0 },
                    volumeMax = volMax,
                    writableAxRouteId = writableAx?.id,
                    writableVolumeMax = writableAx?.volumeMax ?: 0,
                    aliases = verifiedAliases
                )
            )
        }
        if (selectedMr2.isNotEmpty() && activeList.isNotEmpty()) {
            // Only true when every MR2 selected record is a concrete individual route (not a group/aggregate).
            individualMembershipKnown = selectedMr2.none {
                it.isAggregateOrGroupRoute || it.kind == SpeakerKind.GROUP
            }
        }

        if (activeList.isEmpty()) {
            val selectedAx = selectedAxId?.let { id ->
                discoveredAx.firstOrNull { it.id == id } ?: axByKey[canonicalKey(id)]
            }
            if (selectedAx != null) {
                val key = canonicalKey(selectedAx.id)
                activeKeys.add(key)
                // AndroidX fallback never establishes complete individual multi-speaker membership
                // (MR2 selectedRoutes may be temporarily unavailable or hiding an aggregate session).
                individualMembershipKnown = false
                val verifiedAliases = normalizedAliases(selectedAx.id, selectedAx.aliases)
                activeRecords.add(selectedAx.copy(aliases = verifiedAliases))
                activeList.add(
                    ActiveSpeaker(
                        id = selectedAx.id,
                        name = selectedAx.name,
                        kind = selectedAx.kind,
                        canDeselect = false,
                        volume = selectedAx.volume?.takeIf { selectedAx.volumeMax > 0 },
                        volumeMax = selectedAx.volumeMax,
                        writableAxRouteId = selectedAx.id.takeIf {
                            selectedAx.isVerifiedCastRoute && selectedAx.hasWritableVolume && selectedAx.volumeMax > 0
                        },
                        writableVolumeMax = if (selectedAx.isVerifiedCastRoute && selectedAx.hasWritableVolume) {
                            selectedAx.volumeMax
                        } else 0,
                        aliases = verifiedAliases
                    )
                )
            } else if (!fallbackActiveName.isNullOrBlank()) {
                val id = fallbackActiveId?.takeIf { it.isNotBlank() } ?: fallbackActiveName
                activeKeys.add(canonicalKey(id))
                individualMembershipKnown = false
                val verifiedAliases = normalizedAliases(id)
                activeRecords.add(RouteRecord(id = id, name = fallbackActiveName, kind = SpeakerKind.SPEAKER, aliases = verifiedAliases))
                activeList.add(
                    ActiveSpeaker(
                        id = id,
                        name = fallbackActiveName,
                        kind = SpeakerKind.SPEAKER,
                        canDeselect = false,
                        volume = null,
                        volumeMax = 0,
                        aliases = verifiedAliases
                    )
                )
            }
        }

        // Capability-gate host migration: only allow removing a non-deselectable speaker when 2+
        // speakers are active AND another active member uniquely resolves to an enabled,
        // independently selectable non-aggregate Cast AndroidX destination using verified aliases only.
        val enrichedActive = if (activeList.size >= 2) {
            activeList.mapIndexed { idx, speaker ->
                if (speaker.canDeselect) {
                    speaker
                } else {
                    var targetRoute: RouteRecord? = null
                    var targetSpeaker: ActiveSpeaker? = null
                    for (otherIdx in activeList.indices) {
                        if (otherIdx == idx) continue
                        val candidateSpeaker = activeList[otherIdx]
                        val candidateRec = activeRecords[otherIdx]
                        val resolved = matchUniqueVerifiedAxRoute(
                            targetId = candidateRec.id,
                            targetAliases = candidateRec.aliases,
                            discoveredAx = discoveredAx,
                            excludeRouteId = selectedAxId,
                            requireStandalone = true
                        )
                        if (resolved != null) {
                            targetRoute = resolved
                            targetSpeaker = candidateSpeaker
                            break
                        }
                    }
                    if (targetRoute != null && targetSpeaker != null) {
                        val targetAliases = normalizedAliases(
                            targetRoute.id,
                            targetRoute.aliases + targetSpeaker.aliases + targetSpeaker.id
                        )
                        val survivors = activeList
                            .filter { it.id != speaker.id && it.id != targetSpeaker.id }
                            .map { it.id }
                        speaker.copy(
                            migrationTargetRouteId = targetRoute.id,
                            migrationTargetAliases = targetAliases,
                            migrationTargetName = targetSpeaker.name,
                            migrationSurvivorIds = survivors
                        )
                    } else {
                        speaker
                    }
                }
            }
        } else {
            activeList
        }

        val addableList = mutableListOf<AvailableSpeaker>()
        val switchableList = mutableListOf<AvailableSpeaker>()
        val seenAvailableKeys = linkedSetOf<String>()
        selectedAxId?.let { seenAvailableKeys.add(canonicalKey(it)) }
        seenAvailableKeys.addAll(activeKeys)

        for (route in selectableMr2) {
            val key = canonicalKey(route.id)
            if (!seenAvailableKeys.add(key)) continue
            addableList.add(
                AvailableSpeaker(
                    id = route.id,
                    name = route.name,
                    kind = route.kind,
                    canAddToGroup = true,
                    subtitle = route.subtitle,
                    aliases = normalizedAliases(route.id, route.aliases)
                )
            )
        }

        for (route in discoveredAx) {
            // Never surface ephemeral active Cast dynamic group routes (`...-groupRoute`) in Switch list.
            if (route.isDynamicGroupRoute || route.id.endsWith("-groupRoute")) continue
            val key = canonicalKey(route.id)
            if (key in seenAvailableKeys) continue
            seenAvailableKeys.add(key)
            switchableList.add(
                AvailableSpeaker(
                    id = route.id,
                    name = route.name,
                    kind = route.kind,
                    canAddToGroup = false,
                    subtitle = route.subtitle,
                    aliases = normalizedAliases(route.id, route.aliases)
                )
            )
        }

        return Snapshot(
            activeSpeakers = enrichedActive,
            addableSpeakers = addableList,
            switchableSpeakers = switchableList,
            isIndividualMembershipKnown = individualMembershipKnown
        )
    }
}
