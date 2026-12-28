package gropius.service.notification

import gropius.model.notification.NotificationGraph.SETTING
import gropius.model.notification.NotificationLevel
import gropius.model.notification.NotificationPlaceKind
import org.springframework.stereotype.Component

/**
 * What a user set for a Component or Project
 *
 * @param trackableId the Component or Project
 * @param own the setting for it, null if there is none
 * @param projects the settings for the Projects a Component is part of, by id
 */
class TrackableSettings(val trackableId: String, private val own: LevelSetting?, private val projects: Map<String, LevelSetting>) {

    /** The setting that counts */
    val used: LevelSetting = own ?: NotificationLevels.fromProjects(projects.values)

    /** Ids of the nodes [used] comes from, empty if nothing is set */
    val sources: Set<String> = when {
        own != null -> setOf(trackableId)
        used.level == NotificationLevel.PARTICIPATING -> emptySet()
        else -> projects.filterValues { it.level == used.level }.keys
    }
}

/**
 * Reads the settings for Components and Projects. What a user cannot read (any more) does not count.
 *
 * @param database used to read them
 * @param readRules used to check READ
 */
@Component
class TrackableSettingsReader(private val database: NotificationDatabase, private val readRules: ReadRules) {

    /**
     * The settings for the Trackables of an Issue, by user
     *
     * @param issueId the Issue
     * @param users ids of GropiusUsers, those with a setting for a Trackable are added
     * @return for each user all Trackables they can read, also without a setting
     */
    suspend fun ofIssue(issueId: String, users: Collection<String>): Map<String, List<TrackableSettings>> =
        read("(:Issue {id: ${'$'}id})<-[:ISSUE]-(t:Trackable)", issueId, users)

    /** The settings of a user for a Component or Project */
    suspend fun ofTrackable(trackableId: String, user: String): TrackableSettings? =
        read("(t:Trackable {id: ${'$'}id})", trackableId, listOf(user))[user]?.singleOrNull()

    private suspend fun read(match: String, id: String, users: Collection<String>): Map<String, List<TrackableSettings>> {
        val passedOn = "(t)-[:VERSION]->(:ComponentVersion)<-[:COMPONENT]-(p:Project)"
        return database.query(
            """
            MATCH $match
            CALL (t) {
                MATCH (u:GropiusUser) WHERE u.id IN ${'$'}users RETURN u
                UNION MATCH (t)<-[:$SETTING]-(u:GropiusUser) RETURN u
                UNION MATCH $passedOn<-[:$SETTING]-(u:GropiusUser) RETURN u
            }
            WITH t, u WHERE ${readRules.canReadTrackable("t")}
            RETURN u.id AS user, t.id AS trackable, head([(t)<-[s:$SETTING]-(u) | s {.*}]) AS own, COLLECT {
                MATCH $passedOn<-[s:$SETTING]-(u) WHERE ${readRules.canRead(NotificationPlaceKind.PROJECT, "p")}
                RETURN DISTINCT s { .*, project: p.id }
            } AS projects
            """, *readRules.parameters.toList().toTypedArray(), "id" to id, "users" to users.toList()
        ).groupBy({ it["user"] as String }) { row ->
            TrackableSettings(
                row["trackable"] as String, (row["own"] as Map<*, *>?)?.toSetting(),
                (row["projects"] as List<*>).associate { (it as Map<*, *>)["project"] as String to it.toSetting() }
            )
        }
    }

    private fun Map<*, *>.toSetting() = LevelSetting.fromStored(this["level"], this["topics"])
}
