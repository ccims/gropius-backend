package gropius.service.notification

import gropius.model.notification.NotificationLevel.*
import gropius.model.notification.NotificationTopic
import gropius.model.notification.NotificationTopic.COMMENTS
import gropius.model.notification.NotificationTopic.NEW_ISSUES
import kotlin.test.Test
import kotlin.test.assertEquals

class NotificationLevelsTest {

    private val ignore = LevelSetting(IGNORE)
    private val all = LevelSetting(ALL)
    private fun custom(vararg topics: NotificationTopic) = LevelSetting(CUSTOM, topics.toSet())

    @Test
    fun `each level lets the right events through`() {
        fun admitted(setting: LevelSetting) = listOf(
            setting.admits(COMMENTS, true), setting.admits(COMMENTS, false), setting.admits(NEW_ISSUES, false), setting.admits(null, false)
        )
        assertEquals(listOf(false, false, false, false), admitted(ignore))
        assertEquals(listOf(true, false, false, false), admitted(LevelSetting.DEFAULT))
        assertEquals(listOf(true, true, false, false), admitted(custom(COMMENTS)))
        assertEquals(listOf(true, true, true, false), admitted(all))
    }

    @Test
    fun `projects pass on what they add, but not IGNORE`() {
        assertEquals(LevelSetting.DEFAULT, NotificationLevels.fromProjects(emptyList()))
        assertEquals(LevelSetting.DEFAULT, NotificationLevels.fromProjects(listOf(ignore)))
        assertEquals(all, NotificationLevels.fromProjects(listOf(ignore, custom(COMMENTS), all)))
        assertEquals(
            custom(COMMENTS, NEW_ISSUES), NotificationLevels.fromProjects(listOf(custom(COMMENTS), custom(NEW_ISSUES), ignore))
        )
    }

    @Test
    fun `one trackable that lets it through is enough`() {
        assertEquals(LevelSetting.DEFAULT, NotificationLevels.fromTrackables(emptyList()))
        assertEquals(LevelSetting.DEFAULT, NotificationLevels.fromTrackables(listOf(ignore, LevelSetting.DEFAULT)))
        assertEquals(custom(COMMENTS), NotificationLevels.fromTrackables(listOf(ignore, custom(COMMENTS))))
        assertEquals(all, NotificationLevels.fromTrackables(listOf(all, ignore)))
        assertEquals(ignore, NotificationLevels.fromTrackables(listOf(ignore, ignore)))
    }
}
