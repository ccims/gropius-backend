package gropius.service.notification

import gropius.model.notification.NotificationLevel
import gropius.model.notification.NotificationTopic

/**
 * A stored or resulting setting
 *
 * @param topics only used for [NotificationLevel.CUSTOM]
 */
data class LevelSetting(val level: NotificationLevel, val topics: Set<NotificationTopic> = emptySet()) {

    /**
     * True if the user wants to know about something
     *
     * @param topic the topic, null if only the persons concerned are told
     * @param personal true if the user is concerned
     */
    fun admits(topic: NotificationTopic?, personal: Boolean): Boolean = when (level) {
        NotificationLevel.IGNORE -> false
        NotificationLevel.PARTICIPATING -> personal
        NotificationLevel.CUSTOM -> personal || topic in topics
        NotificationLevel.ALL -> personal || topic != null
    }

    companion object {
        /** Used without any setting */
        val DEFAULT = LevelSetting(NotificationLevel.PARTICIPATING)

        /** Reads the properties of a relationship */
        fun fromStored(level: Any?, topics: Any?): LevelSetting = LevelSetting(
            NotificationLevel.valueOf(level as String),
            (topics as List<*>?).orEmpty().map { NotificationTopic.valueOf(it as String) }.toSet()
        )
    }
}

/**
 * Finds the setting that counts, see "Settings" in the documentation: the nearest one
 */
object NotificationLevels {

    /**
     * The setting of a Component without an own one: `ALL` and `CUSTOM` are passed on by the Projects it is part of
     *
     * @param projects the settings of these Projects
     */
    fun fromProjects(projects: Collection<LevelSetting>): LevelSetting = when {
        projects.any { it.level == NotificationLevel.ALL } -> LevelSetting(NotificationLevel.ALL)
        projects.any { it.level == NotificationLevel.CUSTOM } -> LevelSetting(
            NotificationLevel.CUSTOM,
            projects.filter { it.level == NotificationLevel.CUSTOM }.flatMap { it.topics }.toSet()
        )

        else -> LevelSetting.DEFAULT
    }

    /**
     * True if a user is told about something that happened in an Issue
     *
     * @param issue the setting of the Issue, null if there is none
     * @param trackables the settings of all Trackables of the Issue: one that lets it through is enough
     */
    fun admits(
        issue: LevelSetting?, trackables: Collection<LevelSetting>, topic: NotificationTopic?, personal: Boolean
    ): Boolean = issue?.admits(topic, personal) ?: trackables.any { it.admits(topic, personal) }
}
