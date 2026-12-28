package gropius.service.notification

import gropius.authorization.GropiusAuthorizationContextBase
import gropius.model.architecture.Component
import gropius.model.architecture.IMS
import gropius.model.architecture.IMSProject
import gropius.model.architecture.Project
import gropius.model.issue.Issue
import gropius.model.notification.NotificationPlaceKind
import gropius.model.user.GropiusUser
import gropius.model.user.permission.NodePermission
import io.github.graphglue.authorization.Permission
import io.github.graphglue.definition.NodeDefinitionCollection
import org.neo4j.cypherdsl.core.Cypher
import org.neo4j.cypherdsl.core.Node
import org.neo4j.cypherdsl.core.renderer.Configuration
import org.neo4j.cypherdsl.core.renderer.Renderer
import kotlin.reflect.KClass

/**
 * The rules of GraphGlue for READ as text, to use them in own statements for many users or nodes at once
 *
 * @param nodeDefinitions used to generate the rules
 * @param configuration defines the dialect
 */
@org.springframework.stereotype.Component
class ReadRules(private val nodeDefinitions: NodeDefinitionCollection, private val configuration: Configuration) {

    /** All parameters used by the rules, must be added to each statement with a rule */
    val parameters: Map<String, Any?> by lazy { rules.values.flatMap { it.second.entries }.associate { it.key to it.value } }

    private val rules: Map<NotificationPlaceKind, Pair<String, Map<String, Any?>>> by lazy {
        mapOf(
            NotificationPlaceKind.COMPONENT to generate(Component::class),
            NotificationPlaceKind.PROJECT to generate(Project::class),
            NotificationPlaceKind.IMS to generate(IMS::class),
            NotificationPlaceKind.IMS_PROJECT to generate(IMSProject::class),
            NotificationPlaceKind.ISSUE to generate(Issue::class)
        )
    }

    /**
     * Condition that the user [user] can read the node [node], admins can read everything
     *
     * @param kind the type of the node
     * @param node the variable of the node in the statement
     * @param user the variable of the GropiusUser in the statement
     * @return the condition, usable after `WHERE`
     */
    fun canRead(kind: NotificationPlaceKind, node: String, user: String = "u"): String {
        val rule = rules.getValue(kind).first
        return "(coalesce($user.isAdmin, false) OR COUNT { WITH $node AS $RULE_NODE, $user AS $RULE_USER " +
                "MATCH ($RULE_NODE) WHERE $rule RETURN 1 } > 0)"
    }

    /** Condition that the user can read a Component or Project */
    fun canReadTrackable(node: String, user: String = "u"): String =
        "(($node:Component AND ${canRead(NotificationPlaceKind.COMPONENT, node, user)}) OR " +
                "($node:Project AND ${canRead(NotificationPlaceKind.PROJECT, node, user)}))"

    /** Renders the condition and gives its parameters names of their own */
    private fun generate(type: KClass<out io.github.graphglue.model.Node>): Pair<String, Map<String, Any?>> {
        val user = Cypher.node(GropiusUser::class.simpleName!!).named(RULE_USER)
        val context = object : GropiusAuthorizationContextBase(true) {
            override val userNode: Node get() = user
        }
        val definition = nodeDefinitions.getNodeDefinition(type)
        val node = definition.node().named(RULE_NODE)
        val condition = nodeDefinitions.generateAuthorizationCondition(
            definition, Permission(NodePermission.READ, context)
        ).generateCondition(node)
        // the user has to be matched before, else its name is left out in the condition
        val statement = Cypher.match(user, node).where(condition).returning(Cypher.literalTrue()).build()
        val cypher = Renderer.getRenderer(configuration).render(statement)
        val prefix = "read${type.simpleName}_"
        val rule = cypher.substringAfter(" WHERE ").substringBeforeLast(" RETURN ").replace("$", "$$prefix")
        check(isBoundToUser(rule)) { "The rule for ${type.simpleName} does not check the user everywhere: $rule" }
        return rule to statement.catalog.parameters.mapKeys { prefix + it.key }
    }

    companion object {
        private const val RULE_NODE = "ruleNode"
        private const val RULE_USER = "ruleUser"

        /** A node without a name, which matches any user */
        private val unnamedNode = Regex("""\(\s*(:[^)]*)?\)""")

        /**
         * True if each permission in a rendered rule is checked for the matched user, and no other user appears. A rule
         * without this would tell users about what they cannot read.
         */
        internal fun isBoundToUser(rule: String): Boolean {
            val permissions = rule.split(".allUsers = true").size - 1
            val users = rule.split("($RULE_USER)").size - 1
            return permissions > 0 && permissions == users && unnamedNode !in rule && GropiusUser::class.simpleName!! !in rule
        }
    }
}
