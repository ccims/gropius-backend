package gropius.graphql

import io.github.graphglue.definition.NodeDefinitionCollection
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.stereotype.Component

/**
 * Looks up the inverse of every relationship once at startup.
 * Graphglue keeps the results in a map which is not safe for concurrent changes: without this, the first requests after a
 * start fail with a [ConcurrentModificationException] if they are made at the same time.
 *
 * @param nodeDefinitionCollection provides the definitions of all nodes and their relationships
 */
@Component
class RelationshipDefinitionWarmup(
    private val nodeDefinitionCollection: NodeDefinitionCollection
) : SmartInitializingSingleton {

    override fun afterSingletonsInstantiated() {
        val relationships = nodeDefinitionCollection.flatMap { it.relationshipDefinitions }.toSet()
        for (nodeDefinition in nodeDefinitionCollection) {
            relationships.forEach(nodeDefinition::getRelationshipDefinitionByInverse)
        }
    }

}
