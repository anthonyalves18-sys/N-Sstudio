package org.paw.app.model

/**
 * Pure, deterministic helpers for recording overwrite, legacy take-lane reconciliation,
 * and non-destructive comp compilation (preserved for opening 0.12 projects cleanly).
 */

/** Short edge de-click fade (5 ms) applied strictly inside newly cut overwrite boundaries. */
private fun overwriteEdgeFadeFrames(sampleRate: Int): Long =
    ((5L * sampleRate.toLong()) / 1000L).coerceAtLeast(1L)

/**
 * Replaces the half-open timeline interval [newClip.start, newClip.end) on [track] with [newClip]:
 *  - Every existing audio clip on [track] has [newClip.start, newClip.end) subtracted:
 *      * No overlap -> kept unchanged.
 *      * Complete cover -> removed completely.
 *      * Tail overlap -> left fragment [c.start, newClip.start) kept (any length >= 1 frame).
 *      * Head overlap -> right fragment [newClip.end, c.end) kept with srcStart advanced by (newClip.end - c.start).
 *      * Interior punch-in -> split into left fragment + right fragment with exact srcStart.
 *    Gain envelopes (gainDb, gainRanges) and applicable fades are preserved; a short de-click
 *    edge fade is applied strictly inside newly cut edges without extending clip bounds or
 *    leaking rejected audio.
 *  - [newClip] is placed once; pattern clips are untouched.
 *  - Legacy [Track.takeLanes] and [Track.compRegions] are reconciled against the subtracted
 *    interval so discarded takes can never be resurrected by comping or take-lane UI.
 *  - [Track.pitchRegions] belonging to takes that no longer appear on any surviving clip are
 *    pruned, while source-relative regions on surviving fragments remain intact.
 */
fun overwriteTrackWithRecordedClip(
    track: Track,
    newClip: Clip,
    sampleRate: Int,
    nextClipId: Int,
): Pair<Track, Int> {
    val recStart = newClip.start
    val recEnd = newClip.end
    if (recEnd <= recStart) return track to nextClipId

    val edgeFade = overwriteEdgeFadeFrames(sampleRate)
    var cid = nextClipId
    var cutAtStart = false
    var cutAtEnd = false
    val survivors = mutableListOf<Clip>()

    for (c in track.clips) {
        if (c.isPattern || c.end <= recStart || c.start >= recEnd) {
            survivors.add(c)
            continue
        }
        val hasLeft = c.start < recStart
        val hasRight = c.end > recEnd
        if (hasLeft) {
            cutAtStart = true
            val leftLen = recStart - c.start
            val leftFadeIn = c.fadeIn.coerceAtMost(leftLen)
            val leftFadeOut = minOf(edgeFade, leftLen / 2L)
            survivors.add(
                c.copy(
                    length = leftLen,
                    fadeIn = leftFadeIn,
                    fadeOut = leftFadeOut,
                ),
            )
        }
        if (hasRight) {
            cutAtEnd = true
            val rightLen = c.end - recEnd
            val rightOffset = recEnd - c.start
            val rightId = if (hasLeft) cid++ else c.id
            val rightFadeIn = minOf(edgeFade, rightLen / 2L)
            val rightFadeOut = c.fadeOut.coerceAtMost(rightLen)
            survivors.add(
                c.copy(
                    id = rightId,
                    srcStart = c.srcStart + rightOffset,
                    length = rightLen,
                    start = recEnd,
                    fadeIn = rightFadeIn,
                    fadeOut = rightFadeOut,
                ),
            )
        }
        // Complete cover (c.start >= recStart && c.end <= recEnd): neither fragment added.
    }

    val placed = newClip.copy(
        fadeIn = if (cutAtStart) maxOf(newClip.fadeIn, minOf(edgeFade, newClip.length / 2L)) else newClip.fadeIn,
        fadeOut = if (cutAtEnd) maxOf(newClip.fadeOut, minOf(edgeFade, newClip.length / 2L)) else newClip.fadeOut,
    ).clampFades()
    survivors.add(placed)
    survivors.sortBy { it.start }

    // Reconcile legacy takeLanes / compRegions against [recStart, recEnd) so discarded audio
    // can never reappear later.
    val survivingTakes = survivors.asSequence().filterNot { it.isPattern }.map { it.take }.toSet()
    val nextCompRegions = subtractCompRegions(track.compRegions, recStart, recEnd)
    val usedLaneIds = nextCompRegions.mapTo(HashSet()) { it.takeItemId }
    val nextTakeLanes = track.takeLanes.filter { item ->
        item.id in usedLaneIds && item.take in survivingTakes
    }
    val finalLanes = if (nextTakeLanes.size <= 1) emptyList() else nextTakeLanes
    val finalComp = if (finalLanes.isEmpty()) emptyList() else nextCompRegions.filter { r ->
        finalLanes.any { it.id == r.takeItemId }
    }
    val nextPitchRegions = track.pitchRegions.filter { it.take in survivingTakes }

    return track.copy(
        clips = survivors,
        takeLanes = finalLanes,
        compRegions = finalComp,
        pitchRegions = nextPitchRegions,
    ) to cid
}

/**
 * Reconciles legacy [Track.takeLanes], [Track.compRegions], and [Track.pitchRegions] after
 * a clip delete, move, or trim so discarded material is never resurrected by legacy comp state.
 */
fun reconcileTrackAfterClipEdit(track: Track): Track {
    val survivingTakes = track.clips.asSequence().filterNot { it.isPattern }.map { it.take }.toSet()
    val nextPitchRegions = track.pitchRegions.filter { it.take in survivingTakes }
    if (track.takeLanes.isEmpty() && track.compRegions.isEmpty()) {
        return if (nextPitchRegions == track.pitchRegions) track else track.copy(pitchRegions = nextPitchRegions)
    }
    val keptLanes = track.takeLanes.filter { lane ->
        lane.take in survivingTakes && track.clips.any { c ->
            !c.isPattern && c.take == lane.take && c.start < lane.end && c.end > lane.start
        }
    }
    val keptIds = keptLanes.mapTo(HashSet()) { it.id }
    val keptComp = track.compRegions.filter { r ->
        r.takeItemId in keptIds && track.clips.any { c ->
            !c.isPattern && c.start < r.end && c.end > r.start
        }
    }
    val finalLanes = if (keptLanes.size <= 1) emptyList() else keptLanes
    val finalComp = if (finalLanes.isEmpty()) emptyList() else keptComp
    return track.copy(
        takeLanes = finalLanes,
        compRegions = finalComp,
        pitchRegions = nextPitchRegions,
    )
}

private fun subtractCompRegions(
    existing: List<CompRegion>,
    cutStart: Long,
    cutEnd: Long,
): List<CompRegion> {
    if (existing.isEmpty() || cutEnd <= cutStart) return existing
    val out = mutableListOf<CompRegion>()
    for (r in existing) {
        when {
            r.end <= cutStart || r.start >= cutEnd -> out.add(r)
            r.start < cutStart && r.end > cutEnd -> {
                if (cutStart - r.start >= MIN_CLIP_FRAMES) out.add(r.copy(end = cutStart))
                if (r.end - cutEnd >= MIN_CLIP_FRAMES) out.add(r.copy(start = cutEnd))
            }
            r.start < cutStart -> if (cutStart - r.start >= MIN_CLIP_FRAMES) out.add(r.copy(end = cutStart))
            r.end > cutEnd -> if (r.end - cutEnd >= MIN_CLIP_FRAMES) out.add(r.copy(start = cutEnd))
            else -> {} // fully covered
        }
    }
    return out
}

/**
 * Splits/trims any existing comp regions overlapping [selStart, selEnd], inserts the new
 * selection for [takeItem], sorts by start frame, and merges adjacent regions from the same take.
 */
fun applyCompSelection(
    existing: List<CompRegion>,
    takeItem: TakeLaneItem,
    selStart: Long,
    selEnd: Long,
): List<CompRegion> {
    val s = selStart.coerceIn(takeItem.start, takeItem.end)
    val e = selEnd.coerceIn(takeItem.start, takeItem.end)
    if (e - s < MIN_CLIP_FRAMES) return existing

    val next = mutableListOf<CompRegion>()
    for (r in existing) {
        when {
            r.end <= s || r.start >= e -> next.add(r)
            r.start < s && r.end > e -> {
                if (s - r.start >= MIN_CLIP_FRAMES) next.add(r.copy(end = s))
                if (r.end - e >= MIN_CLIP_FRAMES) next.add(r.copy(start = e))
            }
            r.start < s -> if (s - r.start >= MIN_CLIP_FRAMES) next.add(r.copy(end = s))
            r.end > e -> if (r.end - e >= MIN_CLIP_FRAMES) next.add(r.copy(start = e))
            else -> {} // fully covered
        }
    }
    next.add(CompRegion(s, e, takeItem.id))
    val sorted = next.sortedBy { it.start }
    if (sorted.size <= 1) return sorted

    val merged = mutableListOf(sorted.first())
    for (i in 1 until sorted.size) {
        val cur = sorted[i]
        val prev = merged.last()
        if (prev.takeItemId == cur.takeItemId && prev.end == cur.start) {
            merged[merged.lastIndex] = prev.copy(end = cur.end)
        } else {
            merged.add(cur)
        }
    }
    return merged
}

/**
 * Compiles a track's [Track.compRegions] and [Track.takeLanes] into timeline [Clip]s with exact
 * source alignment and configurable linear crossfades across abutting comp boundaries.
 * Any non-overlapping clips outside the comped region (or pattern clips) are preserved.
 */
fun compileCompClips(
    track: Track,
    sampleRate: Int,
    nextClipId: Int,
): Pair<List<Clip>, Int> {
    if (track.takeLanes.isEmpty() || track.compRegions.isEmpty()) return track.clips to nextClipId
    val byId = track.takeLanes.associateBy { it.id }
    val validRegions = track.compRegions
        .filter { it.end - it.start >= MIN_CLIP_FRAMES && it.takeItemId in byId }
        .sortedBy { it.start }
    if (validRegions.isEmpty()) return track.clips to nextClipId

    val xfadeFrames = ((track.compCrossfadeMs.coerceIn(0, 100) * sampleRate.toLong()) / 1000L)
    val halfXfade = xfadeFrames / 2L

    // Keep any clips that do not overlap the take-lane span (e.g. clips recorded elsewhere on the track).
    val laneMin = track.takeLanes.minOf { it.start }
    val laneMax = track.takeLanes.maxOf { it.end }
    val preserved = track.clips.filter { it.isPattern || it.end <= laneMin || it.start >= laneMax }

    var cid = nextClipId
    val compiled = mutableListOf<Clip>()
    for (i in validRegions.indices) {
        val r = validRegions[i]
        val item = byId.getValue(r.takeItemId)
        val prev = validRegions.getOrNull(i - 1)
        val next = validRegions.getOrNull(i + 1)
        val abutsPrev = prev != null && prev.end == r.start && prev.takeItemId != r.takeItemId
        val abutsNext = next != null && next.start == r.end && next.takeItemId != r.takeItemId

        val baseSrc = item.srcStart + (r.start - item.start)
        val baseLen = (r.end - r.start).coerceAtMost(item.length - (r.start - item.start))
        if (baseLen < MIN_CLIP_FRAMES) continue

        // Extend into the boundary by up to halfXfade when source audio allows, creating a clean linear crossfade.
        val availBefore = (r.start - item.start).coerceAtLeast(0L)
        val availAfter = (item.end - r.end).coerceAtLeast(0L)
        val leftExt = if (abutsPrev && halfXfade > 0L) minOf(halfXfade, availBefore, baseLen / 3L) else 0L
        val rightExt = if (abutsNext && halfXfade > 0L) minOf(halfXfade, availAfter, baseLen / 3L) else 0L

        val start = (r.start - leftExt).coerceAtLeast(0L)
        val srcStart = (baseSrc - leftExt).coerceAtLeast(0L)
        val length = baseLen + leftExt + rightExt
        val fadeIn = if (abutsPrev && xfadeFrames > 0L) minOf(xfadeFrames, length / 2L) else 0L
        val fadeOut = if (abutsNext && xfadeFrames > 0L) minOf(xfadeFrames, length / 2L) else 0L

        compiled.add(
            Clip(
                id = cid++,
                take = item.take,
                srcStart = srcStart,
                length = length,
                start = start,
                fadeIn = fadeIn,
                fadeOut = fadeOut,
            ),
        )
    }

    return (preserved + compiled).sortedBy { it.start } to cid
}

/**
 * Legacy helper preserved for existing comping tests; ordinary recording uses
 * [overwriteTrackWithRecordedClip] instead of auto-stacking alternate takes.
 */
fun appendRecordedTakeToLanes(
    track: Track,
    newClip: Clip,
    sampleRate: Int,
    nextClipId: Int,
): Pair<Track, Int> {
    var lanes = track.takeLanes.toMutableList()
    var regions = track.compRegions.toMutableList()
    var nextTakeId = (lanes.maxOfOrNull { it.id } ?: 0) + 1

    val overlappingExisting = track.clips.filter { !it.isPattern && it.start < newClip.end && it.end > newClip.start }
    if (overlappingExisting.isNotEmpty()) {
        for (old in overlappingExisting) {
            val alreadyTracked = lanes.any {
                it.take == old.take && it.start == old.start && it.length == old.length && it.srcStart == old.srcStart
            }
            if (!alreadyTracked) {
                val item = TakeLaneItem(
                    id = nextTakeId++,
                    take = old.take,
                    srcStart = old.srcStart,
                    length = old.length,
                    start = old.start,
                    label = "Take ${lanes.size + 1}",
                )
                lanes.add(item)
                if (regions.isEmpty()) {
                    regions.add(CompRegion(item.start, item.end, item.id))
                }
            }
        }
    }

    if (lanes.isEmpty()) {
        return track.copy(clips = track.clips + newClip) to nextClipId
    }

    val newItem = TakeLaneItem(
        id = nextTakeId,
        take = newClip.take,
        srcStart = newClip.srcStart,
        length = newClip.length,
        start = newClip.start,
        label = "Take ${lanes.size + 1}",
    )
    lanes.add(newItem)
    val updatedRegions = applyCompSelection(regions, newItem, newItem.start, newItem.end)
    val withLanes = track.copy(takeLanes = lanes, compRegions = updatedRegions)
    val (compiledClips, afterCid) = compileCompClips(withLanes, sampleRate, nextClipId)
    return withLanes.copy(clips = compiledClips) to afterCid
}
