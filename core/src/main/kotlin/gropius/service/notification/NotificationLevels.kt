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
     * The setting of an Issue without an own one: whatever one of its Trackables lets through counts
     *
     * @param trackables the settings of the Trackables
     */
    fun fromTrackables(trackables: Collection<LevelSetting>): LevelSetting {
        val passedOn = fromProjects(trackables)
        return if (trackables.isNotEmpty() && trackables.all { it.level == NotificationLevel.IGNORE }) {
            LevelSetting(NotificationLevel.IGNORE)
        } else {
            passedOn
        }
    }
}
