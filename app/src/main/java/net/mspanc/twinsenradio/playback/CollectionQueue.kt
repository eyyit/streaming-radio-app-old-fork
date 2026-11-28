package net.mspanc.twinsenradio.playback

/** Selecting a collection keeps its current member, otherwise starts at its first station. */
internal object CollectionQueue {
    /** A station route supplies a fallback only before a collection has been selected. */
    fun stationScope(active: String, clickedParent: String?, explicitSelection: Boolean = false): String =
        if (explicitSelection && clickedParent != null) clickedParent
        else active.ifBlank { clickedParent ?: "/all" }

    fun <T> withSelected(members: List<T>, selected: T, key: (T) -> String): List<T> =
        if (members.any { key(it) == key(selected) }) members else listOf(selected) + members

    fun startIndex(ids: List<String>, current: String?): Int? =
        if (ids.isEmpty()) null else ids.indexOf(current).coerceAtLeast(0)

    /**
     * Reconciles a snapshotted queue order against updated collection membership:
     * removes departed stations and appends newcomers without re-ranking survivors.
     */
    fun reconcileSnapshot(snapshot: List<String>, currentMembers: List<String>): List<String> {
        if (snapshot.isEmpty()) return currentMembers.distinct()
        val available = currentMembers.toSet()
        val kept = snapshot.filter { it in available }.distinct()
        val keptSet = kept.toSet()
        val added = currentMembers.filter { it !in keptSet }.distinct()
        return kept + added
    }
}
