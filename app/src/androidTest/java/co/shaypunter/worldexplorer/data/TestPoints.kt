package co.shaypunter.worldexplorer.data

/** The points the way the app saves them: each knows whether it starts a trail, from the exact times. */
internal fun List<ExploredPoint>.withTrailStarts(): List<ExploredPoint> =
    mapIndexed { i, p -> p.copy(startsTrail = startsTrail(getOrNull(i - 1)?.timestamp, p.timestamp)) }
