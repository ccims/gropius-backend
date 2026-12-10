package gropius.apisync.service

import gropius.apisync.dto.SyncEnsureTemplatesResult
import gropius.apisync.dto.SyncImsTemplateSpecInput
import gropius.apisync.store.SyncStore
import gropius.model.template.*
import gropius.repository.common.NodeRepository
import gropius.repository.template.IMSTemplateRepository
import gropius.util.schema.Schema
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * Registration of IMSTemplates for sync IMS types (replaces the template handling of the old sync).
 *
 * Rules of [ensureTemplates]:
 * - a non-deprecated template registered for the type with identical field specs (IMS + 3 sub-templates, compared
 *   as parsed JSON) is reused; templates not registered for the type are never adopted (not even by name), so a
 *   caller cannot take over (and modify) templates used by other IMSs;
 * - else, if one is *compatible* (all its fields exist in the spec with the same schema, and all additional spec
 *   fields are nullable), it is updated in place: the new fields are added and set to `null` on all existing nodes;
 * - else a new template version (`<name> (v<n>)`) is created; older versions stay registered so existing IMSs keep
 *   working, the result message reports it.
 *
 * @param imsTemplateRepository used to load / save IMSTemplates
 * @param nodeRepository used to save nodes
 * @param store IMS type registry
 * @param objectMapper used to parse schemas
 */
@Service
class SyncTemplateService(
    private val imsTemplateRepository: IMSTemplateRepository,
    private val nodeRepository: NodeRepository,
    private val store: SyncStore,
    private val objectMapper: ObjectMapper
) {

    /**
     * Template field specs of an IMSTemplate and its sub templates
     */
    private class Specs(
        val ims: Map<String, String>,
        val project: Map<String, String>,
        val issue: Map<String, String>,
        val user: Map<String, String>
    ) {
        val parts get() = listOf(ims, project, issue, user)
    }

    /**
     * Ensures the templates of an IMS type exist, see class doc
     *
     * @param spec the template definitions
     * @return the result
     */
    suspend fun ensureTemplates(spec: SyncImsTemplateSpecInput): SyncEnsureTemplatesResult {
        require(spec.imsType.matches(Regex("[a-z0-9][a-z0-9_-]*"))) { "Invalid imsType ${spec.imsType}" }
        val wanted = Specs(
            fieldMap(spec.imsFields), fieldMap(spec.imsProjectFields), fieldMap(spec.imsIssueFields),
            fieldMap(spec.imsUserFields)
        )
        wanted.parts.forEach { part -> part.forEach { (name, schema) -> validateSchema(name, schema) } }

        val registeredIds = store.registeredTemplates(spec.imsType)
        val candidates = registeredIds.map { imsTemplateRepository.findById(it).awaitSingle() }
            .distinctBy { it.rawId }.filter { !it.isDeprecated && !it.isAbstract }

        for (candidate in candidates) {
            val existing = specsOf(candidate)
            if (existing.parts.zip(wanted.parts).all { (a, b) -> sameFields(a, b) }) {
                store.registerTemplate(spec.imsType, candidate.rawId!!)
                return SyncEnsureTemplatesResult(candidate.rawId!!, created = false, updated = false, message = null)
            }
        }
        for (candidate in candidates) {
            val existing = specsOf(candidate)
            if (existing.parts.zip(wanted.parts).all { (a, b) -> isCompatible(a, b) }) {
                val added = updateInPlace(candidate, wanted)
                store.registerTemplate(spec.imsType, candidate.rawId!!)
                return SyncEnsureTemplatesResult(
                    candidate.rawId!!, created = false, updated = true,
                    message = "Updated IMSTemplate '${candidate.name}' in place, added fields: $added"
                )
            }
        }
        val existingNames = imsTemplateRepository.findAll().collectList().awaitSingle().map { it.name }.toSet()
        val versionedName = if (spec.name !in existingNames) {
            spec.name
        } else {
            generateSequence(candidates.size + 1) { it + 1 }.map { "${spec.name} (v$it)" }.first { it !in existingNames }
        }
        val template = IMSTemplate(versionedName, spec.description, wanted.ims.toMutableMap(), false, false)
        template.imsProjectTemplate().value =
            IMSProjectTemplate("$versionedName Project", spec.description, wanted.project.toMutableMap())
        template.imsIssueTemplate().value =
            IMSIssueTemplate("$versionedName Issue", spec.description, wanted.issue.toMutableMap())
        template.imsUserTemplate().value =
            IMSUserTemplate("$versionedName User", spec.description, wanted.user.toMutableMap())
        val saved = nodeRepository.save(template).awaitSingle() as IMSTemplate
        store.registerTemplate(spec.imsType, saved.rawId!!)
        return SyncEnsureTemplatesResult(
            saved.rawId!!, created = true, updated = false, message = if (candidates.isNotEmpty()) {
                "Created new IMSTemplate version '$versionedName' (incompatible with ${candidates.map { it.name }})"
            } else {
                null
            }
        )
    }

    /**
     * Adds missing fields of [wanted] to [template] and its sub templates, sets them to null on existing nodes
     *
     * @return names of the added fields
     */
    private suspend fun updateInPlace(template: IMSTemplate, wanted: Specs): List<String> {
        val templates: List<BaseTemplate<*, *>> = listOf(
            template, template.imsProjectTemplate().value, template.imsIssueTemplate().value,
            template.imsUserTemplate().value
        )
        val added = mutableListOf<String>()
        for ((t, fields) in templates.zip(wanted.parts)) {
            val newFields = fields.filterKeys { it !in t.templateFieldSpecifications }
            if (newFields.isEmpty()) {
                continue
            }
            t.templateFieldSpecifications.putAll(newFields)
            nodeRepository.save(t).awaitSingle()
            for (name in newFields.keys) {
                added += name
                store.query(
                    """
                    MATCH (t:BaseTemplate {id: ${'$'}id})-[:USED_IN]->(n)
                    WHERE n[${'$'}prop] IS NULL
                    SET n[${'$'}prop] = 'null'
                    """.trimIndent(), mapOf("id" to t.rawId, "prop" to SyncStore.TEMPLATED_FIELDS_PREFIX + name)
                )
            }
        }
        return added
    }

    /**
     * Field specs of a template and its sub templates
     */
    private suspend fun specsOf(template: IMSTemplate) = Specs(
        template.templateFieldSpecifications,
        template.imsProjectTemplate().value.templateFieldSpecifications,
        template.imsIssueTemplate().value.templateFieldSpecifications,
        template.imsUserTemplate().value.templateFieldSpecifications
    )

    /**
     * True if both field maps define the same fields with semantically equal schemas
     */
    private fun sameFields(a: Map<String, String>, b: Map<String, String>): Boolean {
        return a.keys == b.keys && a.all { (k, v) -> parse(v) == parse(b.getValue(k)) }
    }

    /**
     * True if [existing] can be updated to [wanted] in place: all existing fields are kept with equal schema
     * and all added fields are nullable
     */
    private fun isCompatible(existing: Map<String, String>, wanted: Map<String, String>): Boolean {
        return existing.all { (k, v) -> wanted[k]?.let { parse(it) == parse(v) } ?: false } &&
                wanted.filterKeys { it !in existing }.values.all { parse(it).path("nullable").asBoolean(false) }
    }

    /**
     * Parses a JSON string
     */
    private fun parse(value: String): JsonNode = objectMapper.readTree(value)

    /**
     * Converts a JSON object (name -> schema string or schema object) into a field map
     */
    private fun fieldMap(value: Any?): Map<String, String> {
        val node = value as? JsonNode ?: objectMapper.valueToTree<JsonNode>(value)
        if (node == null || node.isNull || node.isMissingNode) {
            return emptyMap()
        }
        require(node.isObject) { "Template fields must be a JSON object (field name -> JTD schema)" }
        return node.properties().associate { (name, schema) ->
            name to if (schema.isString) schema.asString() else objectMapper.writeValueAsString(schema)
        }
    }

    /**
     * Validates a JTD schema
     */
    private fun validateSchema(name: String, schema: String) {
        try {
            objectMapper.readValue(schema, Schema::class.java).verify()
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid JTD schema for templated field $name: ${e.message}")
        }
    }
}
