package org.paw.app.model

/**
 * Pure, deterministic helpers for non-destructive take lanes and composite compilation.
 * Original recorded WAV files and TakeLaneItems are never modified or deleted.
 */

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
 * Ensures any existing audio clips overlapping a new take are captured into [Track.takeLanes]
 * before adding the new take so prior performances are never lost.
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

    // If this track already had audio clips overlapping the newly recorded take and no take lanes yet,
    // import those existing clips as Take 1..K so they remain preserved and compable.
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

    // Only create take lanes once there are 2+ overlapping takes OR the track already uses take lanes.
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
