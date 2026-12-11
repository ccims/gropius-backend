package gropius.service.sync

import gropius.model.architecture.IMS
import gropius.model.template.BaseTemplate
import gropius.model.user.IMSUser
import gropius.repository.user.IMSUserRepository
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.util.*

/**
 * Security checks of the templated fields the sync reads from IMSs / IMSProjects (beyond the JTD validation):
 * - templated fields with metadata `{"gropius-node": "IMSUser"}` (e.g. `sync-user`, the account the sync writes as)
 *   must reference an IMSUser of the owning IMS ([validateImsUserReferences]);
 * - the IMSProject field `sync-policy` (see gropius-sync `SyncPolicy`) can be checked for widening
 *   ([isPolicyWidening]), which needs ADMIN on the IMS;
 * - the IMS field `allowed-projects` restricts the IMSProject field `project` ([isProjectAllowed]); an IMSProject
 *   outside the allowlist needs ADMIN on the IMS.
 *
 * @param imsUserRepository used to load IMSUsers
 * @param objectMapper used to parse field values and schemas
 */
@Service
class SyncFieldGuardService(
    private val imsUserRepository: IMSUserRepository,
    private val objectMapper: ObjectMapper
) {

    /**
     * Checks that every templated field in [names] whose schema has metadata `gropius-node: IMSUser` is null or the
     * id of an IMSUser of [ims]
     *
     * @param template the template of the node
     * @param fields the (new) templated field values of the node (JSON strings)
     * @param names the fields to check (the changed ones)
     * @param ims the owning IMS, null if it does not exist yet (then no IMSUser can be referenced)
     * @throws IllegalArgumentException if a reference is invalid
     */
    suspend fun validateImsUserReferences(
        template: BaseTemplate<*, *>, fields: Map<String, String>, names: Collection<String>, ims: IMS?
    ) {
        for (name in names) {
            val schema = template.templateFieldSpecifications[name] ?: continue
            val node = parse(schema)?.path("metadata")?.path(GROPIUS_NODE)
            if (node == null || !node.isString || node.asString() != IMSUser::class.simpleName) {
                continue
            }
            val value = parse(fields[name])
            if (value == null || value.isNull) {
                continue
            }
            val id = if (value.isString) value.asString() else null
            val imsUser = id?.let { imsUserRepository.findById(it).awaitSingleOrNull() }
            if (imsUser == null || ims == null || imsUser.ims().value.rawId != ims.rawId) {
                throw IllegalArgumentException("Templated field $name must reference an IMSUser of the same IMS")
            }
        }
    }

    /**
     * True if the `sync-policy` value [new] is less restrictive than [old], see [policyWidening]
     *
     * @param old the old JSON value (string as stored), null if not set
     * @param new the new JSON value (string as stored), null if not set
     * @return true if widened
     */
    fun isPolicyWidening(old: String?, new: String?): Boolean = policyWidening(old, new).isNotEmpty()

    /**
     * The keys in which the `sync-policy` value [new] is less restrictive than [old] (missing keys and null take the
     * defaults of gropius-sync `SyncPolicy`; same rule as `SyncPolicy.wideningKeys` there). Widening = anything that
     * lets more data out of Gropius into the IMS project, or more copies into it:
     * - exportPolicy wider (LOCAL_ONLY < ORIGINALS_ONLY < ALL), direction gaining export (IMPORT_ONLY -> BOTH /
     *   EXPORT_ONLY), forwardImported or editForeignIssues false -> true, untrustedComments HOLD -> IMPORT (unknown /
     *   missing = HOLD), additional trustedSyncAccounts, originMode HASHED -> PLAIN;
     * - a loosened brake: higher hopLimit, maxCopies, maxCreatesPerCycle; lower holdCycles, echoWindowCycles;
     *   echoMatching or resolveRaces true -> false; identityPreserving false -> true.
     *
     * @param old the old JSON value (string as stored), null if not set
     * @param new the new JSON value (string as stored), null if not set
     * @return the widened keys, empty if the policy is the same or narrower
     */
    fun policyWidening(old: String?, new: String?): List<String> {
        val before = policy(old)
        val after = policy(new)
        return buildList {
            if (after.exportRank > before.exportRank) add("exportPolicy")
            if (after.exports && !before.exports) add("direction")
            if (after.forwardImported && !before.forwardImported) add("forwardImported")
            if (after.editForeignIssues && !before.editForeignIssues) add("editForeignIssues")
            if (after.importUntrustedComments && !before.importUntrustedComments) add("untrustedComments")
            if (!before.trustedSyncAccounts.containsAll(after.trustedSyncAccounts)) add("trustedSyncAccounts")
            if (after.plainOrigins && !before.plainOrigins) add("originMode")
            if (after.hopLimit > before.hopLimit) add("hopLimit")
            if (after.maxCopies > before.maxCopies) add("maxCopies")
            if (after.maxCreatesPerCycle > before.maxCreatesPerCycle) add("maxCreatesPerCycle")
            if (after.holdCycles < before.holdCycles) add("holdCycles")
            if (after.echoWindowCycles < before.echoWindowCycles) add("echoWindowCycles")
            if (!after.echoMatching && before.echoMatching) add("echoMatching")
            if (!after.resolveRaces && before.resolveRaces) add("resolveRaces")
            if (after.identityPreserving && !before.identityPreserving) add("identityPreserving")
        }
    }

    /**
     * Checks the IMS field `allowed-projects` (see gropius-sync, same matcher): null (or not declared by the IMS
     * template) = no restriction; otherwise [project] (the IMSProject field `project`) must match at least one
     * pattern. Patterns are compared case-insensitively on '/'-separated segments, `*` matches any characters within
     * one segment, `**` as a whole segment matches zero or more segments; an empty list allows nothing.
     *
     * @param ims the IMS
     * @param project the JSON value (as stored) of the IMSProject field `project`, null if not set
     * @return true if allowed
     */
    suspend fun isProjectAllowed(ims: IMS, project: String?): Boolean {
        val patterns = allowedProjects(ims) ?: return true
        val value = parse(project)?.takeIf { it.isString }?.asString() ?: return false
        return patterns.any { matchesProjectPattern(it, value) }
    }

    /**
     * The patterns of the IMS field `allowed-projects`, null if there is no restriction (field not declared by the
     * template, or null). A value which is not a list allows nothing (fail closed); non-string elements are ignored.
     */
    private suspend fun allowedProjects(ims: IMS): List<String>? {
        if (ALLOWED_PROJECTS_FIELD !in ims.template().value.templateFieldSpecifications) {
            return null
        }
        val raw = ims.templatedFields[ALLOWED_PROJECTS_FIELD] ?: return null
        val node = parse(raw) ?: return emptyList()
        if (node.isNull) {
            return null
        }
        if (!node.isArray) {
            return emptyList()
        }
        return (0 until node.size()).map { node.get(it) }.filter { it.isString }.map { it.asString() }
    }

    /**
     * True if the project path [value] matches [pattern] (see [isProjectAllowed])
     */
    fun matchesProjectPattern(pattern: String, value: String): Boolean {
        val patternSegments = pattern.lowercase(Locale.ROOT).split('/')
        val valueSegments = value.lowercase(Locale.ROOT).split('/')
        val memo = HashMap<Pair<Int, Int>, Boolean>()
        fun match(p: Int, v: Int): Boolean = memo.getOrPut(p to v) {
            when {
                p == patternSegments.size -> v == valueSegments.size
                patternSegments[p] == "**" -> match(p + 1, v) || (v < valueSegments.size && match(p, v + 1))
                v == valueSegments.size -> false
                else -> segmentMatches(patternSegments[p], valueSegments[v]) && match(p + 1, v + 1)
            }
        }
        return match(0, 0)
    }

    /**
     * True if one segment matches a pattern segment (`*` = any characters)
     */
    private fun segmentMatches(pattern: String, value: String): Boolean {
        val regex = pattern.split('*').joinToString(".*") { Regex.escape(it) }
        return Regex(regex, RegexOption.DOT_MATCHES_ALL).matches(value)
    }

    /**
     * The security relevant part of a sync policy
     */
    private data class Policy(
        val exportRank: Int,
        val exports: Boolean,
        val trustedSyncAccounts: Set<String>,
        val forwardImported: Boolean,
        val editForeignIssues: Boolean,
        val importUntrustedComments: Boolean,
        val plainOrigins: Boolean,
        val hopLimit: Int,
        val maxCopies: Int,
        val maxCreatesPerCycle: Int,
        val holdCycles: Int,
        val echoWindowCycles: Int,
        val echoMatching: Boolean,
        val resolveRaces: Boolean,
        val identityPreserving: Boolean
    )

    /**
     * Parses a policy (lenient per key: invalid values take the default; the JTD schema of the field rejects them on
     * save, and gropius-sync refuses to sync a project whose stored policy has an invalid key)
     */
    private fun policy(value: String?): Policy {
        val node = parse(value)?.let { if (it.isString) parse(it.asString()) else it }?.takeIf { it.isObject }
        fun text(name: String) = node?.get(name)?.takeIf { it.isString }?.asString()?.uppercase()
        fun bool(name: String, default: Boolean) = node?.get(name)?.takeIf { it.isBoolean }?.asBoolean() ?: default
        fun int(name: String, default: Int) =
            node?.get(name)?.takeIf { it.isIntegralNumber && it.canConvertToInt() }?.asInt() ?: default
        val exportRank = EXPORT_POLICY_RANK[text("exportPolicy")] ?: EXPORT_POLICY_RANK.getValue(DEFAULT_EXPORT_POLICY)
        val direction = text("direction")?.takeIf { it in DIRECTIONS } ?: DEFAULT_DIRECTION
        val trusted = node?.get("trustedSyncAccounts")?.takeIf { it.isArray }
            ?.let { array -> (0 until array.size()).map { array.get(it) } }
            ?.filter { it.isString }?.map { it.asString() }?.toSet() ?: emptySet()
        return Policy(
            exportRank = exportRank,
            exports = direction != "IMPORT_ONLY",
            trustedSyncAccounts = trusted,
            forwardImported = bool("forwardImported", true),
            editForeignIssues = bool("editForeignIssues", false),
            importUntrustedComments = text("untrustedComments") == "IMPORT",
            plainOrigins = text("originMode") != "HASHED",
            hopLimit = int("hopLimit", 6),
            maxCopies = int("maxCopies", 2),
            maxCreatesPerCycle = int("maxCreatesPerCycle", 50),
            holdCycles = int("holdCycles", 2),
            echoWindowCycles = int("echoWindowCycles", 5),
            echoMatching = bool("echoMatching", true),
            resolveRaces = bool("resolveRaces", true),
            identityPreserving = bool("identityPreserving", true)
        )
    }

    /**
     * Parses JSON, null if null or invalid
     */
    private fun parse(value: String?): JsonNode? = value?.let { runCatching { objectMapper.readTree(it) }.getOrNull() }

    companion object {
        /** Templated field of IMSProjects holding the sync policy */
        const val SYNC_POLICY_FIELD = "sync-policy"

        /** Templated field of IMSs holding the project allowlist (patterns for the IMSProject field [PROJECT_FIELD]) */
        const val ALLOWED_PROJECTS_FIELD = "allowed-projects"

        /** Templated field of IMSProjects naming the project on the IMS (e.g. `owner/repo`) */
        const val PROJECT_FIELD = "project"

        /** Schema metadata key naming the Gropius node type a templated field references */
        const val GROPIUS_NODE = "gropius-node"

        private val EXPORT_POLICY_RANK = mapOf("LOCAL_ONLY" to 0, "ORIGINALS_ONLY" to 1, "ALL" to 2)
        private const val DEFAULT_EXPORT_POLICY = "ORIGINALS_ONLY"
        private val DIRECTIONS = setOf("BOTH", "IMPORT_ONLY", "EXPORT_ONLY")
        private const val DEFAULT_DIRECTION = "BOTH"
    }
}
