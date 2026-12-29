package gropius

import io.github.graphglue.data.repositories.EnableGraphglueRepositories
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.boot.runApplication

/**
 * api-sync: internal GraphQL API for the sync services (gropius-sync)
 */
@SpringBootApplication
@EnableGraphglueRepositories
@ConfigurationPropertiesScan
class Application

fun main(args: Array<String>) {
    runApplication<Application>(*args)
}
