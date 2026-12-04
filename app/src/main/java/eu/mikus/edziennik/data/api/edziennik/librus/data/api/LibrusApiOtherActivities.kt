/*
 * Copyright (c) Juliusz Sielski 2026-12-4.
 */

package eu.mikus.edziennik.data.api.edziennik.librus.data.api

import com.google.gson.JsonObject
import eu.mikus.edziennik.data.api.*
import eu.mikus.edziennik.data.api.edziennik.librus.DataLibrus
import eu.mikus.edziennik.data.api.edziennik.librus.ENDPOINT_LIBRUS_API_OTHER_ACTIVITIES
import eu.mikus.edziennik.data.api.edziennik.librus.data.LibrusApi
import eu.mikus.edziennik.data.api.models.DataRemoveModel
import eu.mikus.edziennik.data.db.entity.Lesson
import eu.mikus.edziennik.data.db.entity.Metadata
import eu.mikus.edziennik.data.db.entity.SYNC_ALWAYS
import eu.mikus.edziennik.data.db.enums.MetadataType
import eu.mikus.edziennik.ext.*
import eu.mikus.edziennik.utils.models.Date
import eu.mikus.edziennik.utils.models.Time
import eu.mikus.edziennik.utils.models.Week

class LibrusApiOtherActivities(override val data: DataLibrus,
                               override val lastSync: Long?,
                               val onSuccess: (endpointId: Int) -> Unit
) : LibrusApi(data, lastSync) {
    companion object {
        const val TAG = "LibrusApiOtherActivities"
    }

    init {
        val currentWeekStart = Week.getWeekStart()

        if (Date.getToday().weekDay > 4) {
            currentWeekStart.stepForward(0, 0, 7)
        }

        val getDate = data.arguments?.getString("weekStart") ?: currentWeekStart.stringY_m_d

        val weekStart = Date.fromY_m_dOrNull(getDate) ?: currentWeekStart
        val weekEnd = weekStart.clone().stepForward(0, 0, 6)

        apiGet(TAG, "Timetables/OtherActivitiesRegister?dateFrom=${weekStart.stringY_m_d}&dateTo=${weekEnd.stringY_m_d}&hideOutdatedEntries=false",
                ignoreErrors = listOf(
                        ERROR_LIBRUS_API_RESOURCE_NOT_FOUND,
                        ERROR_LIBRUS_API_DATA_NOT_FOUND,
                        ERROR_LIBRUS_API_RESOURCE_ACCESS_DENIED,
                        ERROR_LIBRUS_API_INSUFFICIENT_SCOPES,
                        ERROR_LIBRUS_API_OTHER
                ),
                baseUrl = LIBRUS_API_V3_URL) { json ->
            json.getJsonArray("data")?.asJsonObjectList()?.let { lessons ->
                lessons.forEach { lesson ->
                    parseLesson(lesson)
                }

                data.toRemove.add(DataRemoveModel.Timetable.between(weekStart, weekEnd, isExtra = true))
            }

            data.setSyncNext(ENDPOINT_LIBRUS_API_OTHER_ACTIVITIES, SYNC_ALWAYS)
            onSuccess(ENDPOINT_LIBRUS_API_OTHER_ACTIVITIES)
        }
    }

    private fun parseLesson(lesson: JsonObject) {
        val status = lesson.getString("status")
        if (status == "SUBSTITUTED")
            return

        val lessonDate = Date.fromY_m_dOrNull(lesson.getString("date")) ?: return
        val startTime = Time.fromH_mOrNull(lesson.getString("startTime")) ?: return
        val endTime = Time.fromH_mOrNull(lesson.getString("endTime")) ?: return
        val subjectId = lesson.getString("title")?.let { data.getSubject(null, it).id }
        val teacherId = lesson.getString("teacherName")?.let { data.getTeacherByLastFirst(it).id }
        val classroom = lesson.getJsonObject("classroom")?.getString("symbol") ?: lesson.getString("classroom")

        val lessonObject = Lesson(profileId, -1)

        if (status == "CANCELED") {
            lessonObject.let {
                it.type = Lesson.TYPE_CANCELLED
                it.oldDate = lessonDate
                it.oldStartTime = startTime
                it.oldEndTime = endTime
                it.oldSubjectId = subjectId
                it.oldTeacherId = teacherId
                it.oldClassroom = classroom
            }
        }
        else {
            lessonObject.let {
                it.type = Lesson.TYPE_NORMAL
                it.date = lessonDate
                it.startTime = startTime
                it.endTime = endTime
                it.subjectId = subjectId
                it.teacherId = teacherId
                it.classroom = classroom
            }
        }

        lessonObject.isExtra = true
        lessonObject.id = lessonObject.buildId()
        lessonObject.ownerId = lessonObject.buildOwnerId()

        val seen = profile?.empty ?: false || lessonDate < Date.getToday()

        if (lessonObject.type != Lesson.TYPE_NORMAL) {
            data.metadataList.add(
                    Metadata(
                            profileId,
                            MetadataType.LESSON_CHANGE,
                            lessonObject.id,
                            seen,
                            seen
                    ))
        }
        data.lessonList.add(lessonObject)
    }
}
