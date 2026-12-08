package gropius.apisync

import gropius.apisync.store.SyncStore
import gropius.model.sync.SyncGraph
import gropius.service.sync.SyncChangeService
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.stereotype.Component

/**
 * Startup tasks of api-sync: creates the sync constraints / indices (independent of
 * `GROPIUS_CORE_CREATE_INDICES_ON_STARTUP`), the instance id, back-fills the indexed `claimedOrigin` of links written
 * before it existed, and back-fills the change sequence of issues created before the change feed existed (so
 * `afterSequence = 0` returns all issues).
 *
 * @param store sync storage
 * @param syncChangeService change sequence
 * @param properties api-sync configuration
 */
@Component
class ApiSyncStartup(
    private val store: SyncStore,
    private val syncChangeService: SyncChangeService,
    private val properties: GropiusSyncApiConfigurationProperties
) : ApplicationRunner {

    private val logger = LoggerFactory.getLogger(ApiSyncStartup::class.java)

    override fun run(args: ApplicationArguments) {
        syncChangeService.ensureSchema()
        store.ensureSchema()
        runBlocking {
            val instanceId = store.instanceId()
            logger.info("api-sync instance id: $instanceId")
            val claims = store.backfillClaimedOrigins()
            if (claims > 0) {
                logger.info("Back-filled claimedOrigin of $claims sync links")
            }
            if (properties.backfillSequences) {
                val count = store.query(
                    """
                    MATCH (i:Issue) WHERE i.syncSequence IS NULL
                    WITH collect(i) AS issues
                    CALL {
                        WITH issues
                        MATCH (c:${SyncGraph.COUNTER} {key: 'global'})
                        WHERE size(issues) > 0
                        SET c.value = c.value + 1
                        RETURN c.value AS seq
                    }
                    FOREACH (i IN issues | SET i.syncSequence = seq)
                    RETURN size(issues) AS count
                    """.trimIndent()
                ).firstOrNull()?.get("count") as Long? ?: 0
                if (count > 0) {
                    logger.info("Back-filled the change sequence of $count issues")
                }
            }
        }
    }
}
