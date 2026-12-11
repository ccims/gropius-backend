package gropius.apisync

/**
 * Optional features api-sync advertises in `syncInstance.features` (gropius-sync `SyncInstanceInfo.features`).
 */
object ApiSyncFeatures {

    /**
     * Cohort sync contract (design notes/cohort-sync-design.md §3.1–3.5, wp0-contract D8): extended fold / snapshot /
     * import input (WP1a) **and** scope, catalog, actions, report cap (WP1b). The engine uses no cohort call without it.
     */
    const val COHORT_V1 = "cohort-v1"

    /**
     * Switch for [COHORT_V1]. Off until both WP1a and WP1b are merged (an engine that sees the flag sends the new
     * change types, which an api-sync without WP1a rejects for the whole batch). Flip to true at that merge.
     */
    const val COHORT_V1_ENABLED: Boolean = false

    /** The advertised features */
    val features: List<String> get() = if (COHORT_V1_ENABLED) listOf(COHORT_V1) else emptyList()
}
