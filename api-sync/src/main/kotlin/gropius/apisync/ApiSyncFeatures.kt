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
     * Attachments: register, link and transfer images (gropius-sync `AttachmentSyncApi`). Advertised while a storage is
     * configured, whether or not it answers right now: the engine stops projects whose feature disappears.
     */
    const val ATTACHMENTS_V1 = "attachments-v1"

    /**
     * The advertised features
     *
     * @param attachments true if a storage for attachments is configured
     */
    fun features(attachments: Boolean): List<String> =
        listOfNotNull(COHORT_V1.takeIf { COHORT_V1_ENABLED }, ATTACHMENTS_V1.takeIf { attachments })
}
