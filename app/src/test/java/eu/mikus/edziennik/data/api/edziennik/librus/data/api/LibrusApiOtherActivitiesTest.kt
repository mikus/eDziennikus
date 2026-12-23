/*
 * Copyright (c) Juliusz Sielski 2026-12-4.
 */
package eu.mikus.edziennik.data.api.edziennik.librus.data.api

import com.google.gson.JsonObject
import eu.mikus.edziennik.data.api.ERROR_LOGIN_DATA_MISSING
import eu.mikus.edziennik.data.api.edziennik.librus.ENDPOINT_LIBRUS_API_OTHER_ACTIVITIES
import eu.mikus.edziennik.data.api.models.DataRemoveModel
import eu.mikus.edziennik.data.db.entity.Lesson
import eu.mikus.edziennik.utils.models.Date
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The real `LibrusApiOtherActivities` driven over a canned `/3.0/Timetables/OtherActivitiesRegister`
 * body - see [CannedLibrusApi]. The body's shape was reconstructed from Librus' widget, which reads
 * the same endpoint; the names are made up.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LibrusApiOtherActivitiesTest {

    private val body = """
        {"data": [
          {"identifier": "LID-OAR-SCHEDULEEVENT-AAAAAAAAAAAAAAAAAAAA", "title": "Sprytna Główka",
           "teacherName": "Kowalska Anna", "date": "2026-12-04", "startTime": "13:25",
           "endTime": "15:00", "classroom": "F1", "status": "ACTIVE"},
          {"identifier": "LID-OAR-SCHEDULEEVENT-BBBBBBBBBBBBBBBBBBBB", "title": "Kanon rumikub",
           "teacherName": "Nowak Jan", "date": "2026-12-01", "startTime": "13:25",
           "endTime": "15:00", "classroom": {"symbol": "14"}, "status": "CANCELED"},
          {"identifier": "LID-OAR-SCHEDULEEVENT-CCCCCCCCCCCCCCCCCCCC", "title": "Muzyczne Wariacje",
           "teacherName": "Nowak Jan", "date": "2026-12-02", "startTime": "13:25",
           "endTime": "15:00", "classroom": null, "status": "SUBSTITUTED"}
        ]}
    """.trimIndent()

    private fun canned(endpointBody: String = body, code: Int = 200) = CannedLibrusApi().apply {
        serve("OtherActivitiesRegister", endpointBody, code)
        data.arguments = JsonObject().apply { addProperty("weekStart", "2026-11-30") }
    }

    private fun CannedLibrusApi.run() =
        drive { data, onSuccess -> LibrusApiOtherActivities(data, null, onSuccess) }

    private fun CannedLibrusApi.lessonOn(date: String): Lesson =
        data.lessonList.single { (it.date ?: it.oldDate) == Date.fromY_m_d(date) }

    @Test fun `asks API 3_0 for the synced week`() {
        val api = canned()

        assertEquals(ENDPOINT_LIBRUS_API_OTHER_ACTIVITIES, api.run())

        assertEquals(
            listOf("https://api.librus.pl/3.0/Timetables/OtherActivitiesRegister" +
                "?dateFrom=2026-11-30&dateTo=2026-12-06&hideOutdatedEntries=false"),
            api.requests,
        )
    }

    @Test fun `an entry becomes an extra lesson with its subject, teacher, times and classroom`() {
        val api = canned()
        api.run()

        val lesson = api.lessonOn("2026-12-04")
        assertEquals(Lesson.TYPE_NORMAL, lesson.type)
        assertTrue(lesson.isExtra)
        assertEquals("13:25", lesson.startTime?.stringHM)
        assertEquals("15:00", lesson.endTime?.stringHM)
        assertNull(lesson.lessonNumber)
        assertEquals("F1", lesson.classroom)
        assertEquals("Sprytna Główka", api.data.subjectList.get(lesson.subjectId ?: -1)?.longName)
        assertEquals("Anna Kowalska", api.data.teacherList.get(lesson.teacherId ?: -1)?.fullName)
    }

    @Test fun `a cancelled entry is stored as a cancelled extra lesson`() {
        val api = canned()
        api.run()

        val lesson = api.lessonOn("2026-12-01")
        assertEquals(Lesson.TYPE_CANCELLED, lesson.type)
        assertTrue(lesson.isExtra)
        assertEquals("13:25", lesson.oldStartTime?.stringHM)
        assertEquals("14", lesson.oldClassroom)
        assertEquals("Kanon rumikub", api.data.subjectList.get(lesson.oldSubjectId ?: -1)?.longName)
    }

    @Test fun `a substituted entry is skipped`() {
        val api = canned()
        api.run()

        assertEquals(2, api.data.lessonList.size)
        assertTrue(api.data.lessonList.none { (it.date ?: it.oldDate) == Date.fromY_m_d("2026-12-02") })
    }

    @Test fun `only the week's extra lessons are cleared before saving`() {
        val api = canned()
        api.run()

        assertEquals(
            listOf(DataRemoveModel.Timetable.between(
                Date.fromY_m_d("2026-11-30"), Date.fromY_m_d("2026-12-06"), isExtra = true,
            )),
            api.data.toRemove,
        )
    }

    @Test fun `an error response skips the endpoint without failing the sync or clearing old lessons`() {
        val api = canned("""{"Status": "Error", "Code": "NotFound", "Message": "Not found"}""", 404)

        assertEquals(ENDPOINT_LIBRUS_API_OTHER_ACTIVITIES, api.run())

        assertTrue(api.data.lessonList.isEmpty())
        assertTrue(api.data.toRemove.isEmpty())
    }

    @Test fun `an expired token is still reported, so the sync can log in again`() {
        val api = canned("""{"Status": "Error", "Code": "TokenIsExpired"}""", 401)

        val reported = api.drive(expectErrors = true) { data, onSuccess ->
            LibrusApiOtherActivities(data, null, onSuccess)
        }

        assertNotEquals(ENDPOINT_LIBRUS_API_OTHER_ACTIVITIES, reported)
        // Librus.onError logs in again after ERROR_LIBRUS_API_TOKEN_EXPIRED, which fails here
        assertEquals(listOf(ERROR_LOGIN_DATA_MISSING), api.errors.map { it.errorCode })
    }
}
