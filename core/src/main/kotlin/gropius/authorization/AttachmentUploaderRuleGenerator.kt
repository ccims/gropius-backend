package gropius.authorization

import gropius.model.attachment.Attachment
import io.github.graphglue.authorization.AllowRuleGenerator
import io.github.graphglue.authorization.Permission
import io.github.graphglue.model.Rule
import org.neo4j.cypherdsl.core.Condition
import org.neo4j.cypherdsl.core.Cypher
import org.neo4j.cypherdsl.core.Node
import org.springframework.stereotype.Component

/**
 * The name of the rule which checks that an [Attachment] was uploaded by the user
 */
const val ATTACHMENT_UPLOADER_RULE = "attachmentUploaderRule"

/**
 * Grants a permission on an [Attachment] to the user who uploaded it
 * Requires a [GropiusAuthorizationContext] as authorization context
 */
@Component(ATTACHMENT_UPLOADER_RULE)
class AttachmentUploaderRuleGenerator : AllowRuleGenerator {

    override fun generateRule(node: Node, rule: Rule, permission: Permission): Condition {
        val userNode = (permission.context as GropiusAuthorizationContext).userNode
        return Cypher.match(node.relationshipTo(userNode, Attachment.UPLOADED_BY)).asCondition()
    }

}
