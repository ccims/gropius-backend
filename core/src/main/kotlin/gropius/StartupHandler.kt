package gropius

import gropius.service.notification.NotificationDatabase
import gropius.service.sync.SyncChangeService
import io.github.graphglue.data.DefaultIndexCreator
import jakarta.annotation.PostConstruct
import org.springframework.stereotype.Component

/**
 * Handles startup tasks like creating indices.
 *
 * @param defaultIndexCreator the [DefaultIndexCreator] to use
 * @param gropiusCoreConfigurationProperties used to decide whether to create indices on startup
 * @param syncChangeService used to create the indices of the sync change feed
 * @param notificationDatabase used to create the indices of the notifications
 */
@Component
class StartupHandler(
    val defaultIndexCreator: DefaultIndexCreator,
    val gropiusCoreConfigurationProperties: GropiusCoreConfigurationProperties,
    val syncChangeService: SyncChangeService,
    val notificationDatabase: NotificationDatabase
) {

    /**
     * Called after startup
     */
    @PostConstruct
    fun onStartup() {
        if (gropiusCoreConfigurationProperties.createIndicesOnStartup) {
            defaultIndexCreator.createDefaultIndices()
            syncChangeService.ensureSchema()
            notificationDatabase.ensureSchema()
        }
    }

}