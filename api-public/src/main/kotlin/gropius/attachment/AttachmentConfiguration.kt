package gropius.attachment

import gropius.service.attachment.AttachmentCleanup
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.server.coRouter

/**
 * REST endpoints and clean-up of attachments
 */
@Configuration
@EnableScheduling
class AttachmentConfiguration {

    /**
     * Provides the endpoints
     */
    @Bean
    fun attachmentRoutes(handler: AttachmentHandler) = coRouter {
        POST("/attachments", handler::upload)
        GET("/attachments/{id}", handler::download)
        HEAD("/attachments/{id}", handler::head)
    }

}

/**
 * Runs the [AttachmentCleanup] hourly. Every instance does, see there.
 */
@Component
class AttachmentCleanupJob(private val attachmentCleanup: AttachmentCleanup) {

    private val logger = LoggerFactory.getLogger(AttachmentCleanupJob::class.java)

    @Scheduled(
        initialDelayString = "\${gropius.storage.cleanup-delay:PT5M}",
        fixedDelayString = "\${gropius.storage.cleanup-interval:PT1H}"
    )
    suspend fun run() {
        try {
            attachmentCleanup.run()
        } catch (e: Exception) {
            logger.warn("The clean-up of attachments failed, trying again in the next run: {}", e.toString())
        }
    }

}
