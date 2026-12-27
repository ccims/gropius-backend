package gropius

import io.github.graphglue.data.repositories.EnableGraphglueRepositories
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.boot.runApplication
import org.springframework.context.annotation.PropertySource

@SpringBootApplication
@EnableGraphglueRepositories
@ConfigurationPropertiesScan
@PropertySource("classpath:api-public-defaults.properties")
class Application

fun main(args: Array<String>) {
    runApplication<Application>(*args)
}