package gropius.service.sync

import gropius.authorization.GropiusAuthorizationContext
import gropius.model.architecture.IMSProject
import gropius.model.sync.*
import gropius.model.user.permission.NodePermission
import gropius.repository.architecture.IMSProjectRepository
import gropius.repository.architecture.TrackableRepository
import gropius.service.common.NodeService
import io.github.graphglue.authorization.Permission
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.data.neo4j.core.ReactiveNeo4jClient
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.JsonNodeFactory
import java.security.MessageDigest

/**
 * Catalog of the Gropius vocabulary an IMSProject's `sync-mapping` may reference (cohort sync, design §3.3, wp0-contract
 * D13): api-sync `syncCatalog(projectId)` (for the engine) and api-public `IMSProject.syncCatalog` (for the mapping
 * editor).
 *
 * - templates: every non-deprecated IssueTemplate (abstract ones flagged) plus every IssueTemplate used by an issue on
 *   the primary or a scope Trackable (`inUse`), ordered by name; states, types, priorities, assignment and relation
 *   types are the template's effective ones (attached to the template or to a template it extends, transitively),
 *   ordered by name; `fieldSpecs` = the template's templated field schemas (inherited ones are copied into the
 *   template by core on creation);
 * - trackables: the primary Trackable first, then the scope Trackables by name;
 * - scopeCandidates: Components of a Project primary that are not in scope (see [SyncScopeService.scopeCandidateIds]);
 * - revision: hex SHA-256 of the JSON form of all of the above (unfiltered).
 *
 * @param repository used to load IMSProjects
 * @param trackableRepository used to load Trackables (READ filter of the api-public variant)
 * @param neo4jClient used for the catalog queries
 * @param objectMapper used to parse field specs and to hash the catalog
 * @param syncReadService used for the MANAGE_IMS check of the api-public variant
 */
@Service
class SyncCatalogService(
    repository: IMSProjectRepository,
    private val trackableRepository: TrackableRepository,
    private val neo4jClient: ReactiveNeo4jClient,
    private val objectMapper: ObjectMapper,
    private val syncReadService: SyncReadService
) : NodeService<IMSProject, IMSProjectRepository>(repository) {

    /**
     * The full catalog of an IMSProject (no permission checks; api-sync checks the project scope of the token)
     *
     * @param projectId the IMSProject
     * @return the catalog
     * @throws IllegalArgumentException if the IMSProject does not exist
     */
    suspend fun catalog(projectId: String): SyncCatalog {
        val trackableRecord = query(
            """
            MATCH (p:IMSProject {id: ${'$'}id})<-[:SYNCS_TO]-(t:Trackable)
            RETURN t.id AS id, t.name AS name, t:Project AS project,
                [(p)-[:${IMSProject.SYNC_SCOPE}]->(s:Trackable) | {id: s.id, name: s.name, project: s:Project}] AS scope,
                CASE WHEN t:Project THEN [(t)-[:COMPONENT]->(:ComponentVersion)<-[:VERSION]-(c:Component)
                    WHERE NOT (p)-[:${IMSProject.SYNC_SCOPE}]->(c) | {id: c.id, name: c.name, project: false}]
                ELSE [] END AS candidates
            """.trimIndent(), mapOf("id" to projectId)
        ).firstOrNull() ?: throw IllegalArgumentException("IMSProject $projectId not found")
        val primary = SyncCatalogTrackable(
            trackableRecord["id"] as String, trackableRecord["name"] as String? ?: "",
            kind(trackableRecord["project"]), true
        )
        val scope = list(trackableRecord["scope"]).map { trackable(it) }.distinctBy { it.id }
            .filter { it.id != primary.id }.sortedWith(compareBy({ it.name }, { it.id }))
        val candidates = list(trackableRecord["candidates"]).map { trackable(it) }.distinctBy { it.id }
            .sortedWith(compareBy({ it.name }, { it.id }))

        val templates = query(
            """
            MATCH (p:IMSProject {id: ${'$'}id})
            OPTIONAL MATCH (p)-[:SYNCS_TO|${IMSProject.SYNC_SCOPE}]-(t:Trackable)
            WITH collect(DISTINCT t) AS ts
            CALL {
                WITH ts
                UNWIND ts AS t
                MATCH (t)-[:ISSUE]->(:Issue)<-[:USED_IN]-(used:IssueTemplate)
                RETURN collect(DISTINCT used.id) AS used
            }
            MATCH (tpl:IssueTemplate) WHERE tpl.id IN used OR NOT coalesce(tpl.isDeprecated, false)
            RETURN properties(tpl) AS props, tpl.id IN used AS inUse,
                [(x:IssueState)-[:PART_OF]->(:IssueTemplate)<-[:EXTENDS*0..]-(tpl) |
                    {id: x.id, name: x.name, open: x.isOpen}] AS states,
                [(x:IssueType)-[:PART_OF]->(:IssueTemplate)<-[:EXTENDS*0..]-(tpl) | {id: x.id, name: x.name}] AS types,
                [(x:IssuePriority)-[:PART_OF]->(:IssueTemplate)<-[:EXTENDS*0..]-(tpl) |
                    {id: x.id, name: x.name, value: x.value}] AS priorities,
                [(x:AssignmentType)-[:PART_OF]->(:IssueTemplate)<-[:EXTENDS*0..]-(tpl) |
                    {id: x.id, name: x.name}] AS assignmentTypes,
                [(x:IssueRelationType)-[:PART_OF]->(:IssueTemplate)<-[:EXTENDS*0..]-(tpl) |
                    {id: x.id, name: x.name, inverseName: x.inverseName}] AS relationTypes
            """.trimIndent(), mapOf("id" to projectId)
        ).map { template(it) }.sortedWith(compareBy({ it.name }, { it.id }))

        val trackables = listOf(primary) + scope
        return SyncCatalog(projectId, revision(projectId, templates, trackables, candidates), templates, trackables, candidates)
    }

    /**
     * The catalog for api-public: null unless the user has MANAGE_IMS on the Trackable of the IMSProject; trackables
     * and scope candidates the user cannot READ are left out (the revision stays the one of the full catalog)
     *
     * @param project the IMSProject (READ checked by the caller)
     * @param authorizationContext the user, null = no permission check
     * @param scope the request scope
     * @return the catalog or null
     */
    suspend fun catalogFor(
        project: IMSProject, authorizationContext: GropiusAuthorizationContext?, scope: SyncReadScope = SyncReadScope()
    ): SyncCatalog? {
        if (!syncReadService.canSeeDetails(project, authorizationContext, scope)) {
            return null
        }
        val catalog = scope.limited { catalog(project.rawId!!) }
        if (authorizationContext == null) {
            return catalog
        }
        val ids = (catalog.trackables + catalog.scopeCandidates).map { it.id }.distinct()
        val readable = scope.limited { trackableRepository.findAllById(ids).collectList().awaitSingle() }
            .filter { evaluatePermission(it, Permission(NodePermission.READ, authorizationContext)) }
            .map { it.rawId!! }.toSet()
        return SyncCatalog(
            catalog.projectId, catalog.revision, catalog.templates, catalog.trackables.filter { it.id in readable },
            catalog.scopeCandidates.filter { it.id in readable }
        )
    }

    /**
     * Converts a template record of the catalog query
     */
    private fun template(record: Map<String, Any?>): SyncCatalogTemplate {
        val props = map(record["props"])
        val specs = JsonNodeFactory.instance.objectNode()
        props.keys.filter { it.startsWith(FIELD_SPEC_PREFIX) }.sorted().forEach { key ->
            val raw = props[key] as? String ?: return@forEach
            val parsed = runCatching { objectMapper.readTree(raw) }.getOrNull() ?: JsonNodeFactory.instance.stringNode(raw)
            specs.set(key.removePrefix(FIELD_SPEC_PREFIX), parsed)
        }
        fun entries(name: String) = list(record[name]).distinctBy { it["id"] }
            .sortedWith(compareBy({ it["name"] as String? ?: "" }, { it["id"] as String }))
        return SyncCatalogTemplate(
            id = props["id"] as String,
            name = props["name"] as String? ?: "",
            deprecated = props["isDeprecated"] as Boolean? ?: false,
            abstract = props["isAbstract"] as Boolean? ?: false,
            inUse = record["inUse"] as Boolean? ?: false,
            fieldSpecs = specs,
            states = entries("states").map {
                SyncCatalogState(it["id"] as String, it["name"] as String? ?: "", it["open"] as Boolean? ?: true)
            },
            types = entries("types").map { SyncCatalogEntry(it["id"] as String, it["name"] as String? ?: "") },
            priorities = entries("priorities").map {
                SyncCatalogPriority(it["id"] as String, it["name"] as String? ?: "", (it["value"] as Number?)?.toDouble() ?: 0.0)
            },
            assignmentTypes = entries("assignmentTypes").map {
                SyncCatalogEntry(it["id"] as String, it["name"] as String? ?: "")
            },
            relationTypes = entries("relationTypes").map {
                SyncCatalogRelationType(it["id"] as String, it["name"] as String? ?: "", it["inverseName"] as String? ?: "")
            }
        )
    }

    /**
     * Hex SHA-256 of the JSON form of the catalog content
     */
    private fun revision(
        projectId: String,
        templates: List<SyncCatalogTemplate>,
        trackables: List<SyncCatalogTrackable>,
        candidates: List<SyncCatalogTrackable>
    ): String {
        val content = mapOf(
            "projectId" to projectId,
            "templates" to templates.map {
                mapOf(
                    "id" to it.id, "name" to it.name, "deprecated" to it.deprecated, "abstract" to it.abstract,
                    "inUse" to it.inUse, "fieldSpecs" to it.fieldSpecs,
                    "states" to it.states.map { s -> listOf(s.id, s.name, s.open) },
                    "types" to it.types.map { e -> listOf(e.id, e.name) },
                    "priorities" to it.priorities.map { p -> listOf(p.id, p.name, p.value) },
                    "assignmentTypes" to it.assignmentTypes.map { e -> listOf(e.id, e.name) },
                    "relationTypes" to it.relationTypes.map { r -> listOf(r.id, r.name, r.inverseName) }
                )
            },
            "trackables" to trackables.map { listOf(it.id, it.name, it.kind.name, it.primary) },
            "scopeCandidates" to candidates.map { listOf(it.id, it.name, it.kind.name) }
        )
        val bytes = objectMapper.writeValueAsBytes(content)
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun trackable(value: Map<String, Any?>) =
        SyncCatalogTrackable(value["id"] as String, value["name"] as String? ?: "", kind(value["project"]), false)

    private fun kind(project: Any?) = if (project == true) SyncTrackableKind.PROJECT else SyncTrackableKind.COMPONENT

    @Suppress("UNCHECKED_CAST")
    private fun map(value: Any?): Map<String, Any?> = value as Map<String, Any?>? ?: emptyMap()

    @Suppress("UNCHECKED_CAST")
    private fun list(value: Any?): List<Map<String, Any?>> = (value as List<*>?)?.map { it as Map<String, Any?> } ?: emptyList()

    private suspend fun query(cypher: String, params: Map<String, Any?>): List<Map<String, Any?>> {
        var spec: ReactiveNeo4jClient.RunnableSpec = neo4jClient.query(cypher)
        for ((name, value) in params) {
            spec = spec.bind(value).to(name)
        }
        return spec.fetch().all().collectList().awaitSingle()
    }

    companion object {
        /** Prefix of the composite property holding the templated field specifications of a template */
        private const val FIELD_SPEC_PREFIX = "templateFieldSpecifications."
    }
}
