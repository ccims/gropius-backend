package gropius.service.sync

import gropius.model.common.BaseNode
import gropius.model.issue.Issue
import gropius.model.issue.timeline.TimelineItem
import org.reactivestreams.Publisher
import org.springframework.beans.factory.ObjectProvider
import org.springframework.core.Ordered
import org.springframework.data.neo4j.core.mapping.callback.ReactiveBeforeBindCallback
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono

/**
 * Stamps the change sequence of the current transaction on every saved [Issue] and [TimelineItem].
 * As all writes of all apps (api-public, api-internal, api-sync) go through the Spring Data Neo4j template, this
 * catches every change of an issue or its timeline. The feed computes the sequence of an issue as the maximum of the
 * sequence of the issue and its timeline items.
 *
 * @param syncChangeService provides the sequence of the current transaction
 */
@Component
class SyncSequenceCallback(
    private val syncChangeService: ObjectProvider<SyncChangeService>
) : ReactiveBeforeBindCallback<BaseNode>, Ordered {

    override fun onBeforeBind(entity: BaseNode): Publisher<BaseNode> {
        return when (entity) {
            is Issue -> syncChangeService.getObject().currentSequence().map {
                entity.syncSequence = it
                entity
            }

            is TimelineItem -> syncChangeService.getObject().currentSequence().map {
                entity.syncSequence = it
                entity
            }

            else -> Mono.just(entity)
        }
    }

    override fun getOrder(): Int = 0
}
