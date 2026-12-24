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
     * Switch for [COHORT_V1]: on since WP1a (fold / snapshot / import) and WP1b (scope, catalog, actions) are both in
     * (an engine that sees the flag sends the new change types).
     */
    const val COHORT_V1_ENABLED: Boolean = true

    /**
     * Attachments: register, link and transfer images and other files (gropius-sync `AttachmentSyncApi`). Advertised only
     * if a storage is configured; not implemented yet.
     */
    const val ATTACHMENTS_V1 = "attachments-v1"

    /** The advertised features */
    val features: List<String> get() = if (COHORT_V1_ENABLED) listOf(COHORT_V1) else emptyList()
}
