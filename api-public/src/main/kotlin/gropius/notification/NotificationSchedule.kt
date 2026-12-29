package gropius.notification

import gropius.service.notification.NotificationJobs
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Duration

/**
 * Runs the [NotificationJobs]. Every instance does, see there.
 */
@Component
class NotificationSchedule(
    private val jobs: NotificationJobs,
    @Value("\${gropius.notifications.sync-check-interval:PT5M}") private val syncCheckInterval: Duration,
    @Value("\${gropius.notifications.cleanup-interval:PT1H}") private val cleanupInterval: Duration
) {

    private val logger = LoggerFactory.getLogger(NotificationSchedule::class.java)

    // starts late, so that the sync has time for a cycle after a common restart
    @Scheduled(
        initialDelayString = "\${gropius.notifications.sync-check-delay:PT5M}",
        fixedDelayString = "\${gropius.notifications.sync-check-interval:PT5M}"
    )
    suspend fun checkSync() = run("check for problems of the sync") { jobs.checkSync(syncCheckInterval) }

    @Scheduled(
        initialDelayString = "\${gropius.notifications.cleanup-delay:PT5M}",
        fixedDelayString = "\${gropius.notifications.cleanup-interval:PT1H}"
    )
    suspend fun cleanUp() = run("clean-up of notifications") { jobs.cleanUp(cleanupInterval) }

    private suspend fun run(name: String, job: suspend () -> Unit) {
        try {
            job()
        } catch (e: Exception) {
            logger.warn("The $name failed, trying again in the next run: {}", e.toString())
        }
    }
}
