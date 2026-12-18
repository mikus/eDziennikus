/*
 * Copyright (c) Mikolaj Olszewski 2026-12-18.
 */
package eu.mikus.edziennik.ui.grades

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.geometry.Rect
import eu.mikus.edziennik.R
import eu.mikus.edziennik.data.db.entity.Grade
import eu.mikus.edziennik.data.db.full.GradeFull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Pins the proposed/final pills on the Grades screen (backlog row 224).
 *
 * A Librus teacher's note on a proposed/final grade lives in `Grade.description`. The pills used to
 * have no tap and no indication, so the note was unreachable from this screen. Now:
 *  1. every proposed and final pill, in a collapsed subject header, an expanded one and a semester
 *     header, opens the details of its own grade (`onGradeClick` with that very object) and does not
 *     toggle the header it sits in;
 *  2. a pill whose description is not blank carries the comment marker, announced as "Opis"; a null,
 *     empty or whitespace description does not;
 *  3. `onItemSeen` still fires exactly once per pill, before and after the pills are tapped;
 *  4. the header around the pills still toggles when tapped outside them.
 *
 * The real `GradesScreen` is composed in a real window (no Compose test rule, see CLAUDE.md) and the
 * merged semantics tree is walked by hand. The test writes nothing to `App.db`.
 *
 * NOT covered: `OnClick` is invoked on the pill's own semantics node, so this pins that the pill is
 * clickable and what it calls, not that a real touch lands on the inner clickable rather than on the
 * header behind it. That is the device check's job.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h2400dp")
class GradesScreenProposedFinalTest {

    private lateinit var activity: AppCompatActivity

    private val clicked = mutableListOf<GradeFull>()
    private val seen = mutableListOf<Long>()
    private val subjectToggles = mutableListOf<Long>()
    private val semesterToggles = mutableListOf<Pair<Long, Int>>()

    private val yearProposed1 = grade(101, "3+", Grade.TYPE_YEAR_PROPOSED, "Year note")
    private val yearFinal1 = grade(102, "3", Grade.TYPE_YEAR_FINAL, null)
    private val yearProposed2 = grade(201, "4-", Grade.TYPE_YEAR_PROPOSED, "  ")
    private val yearFinal2 = grade(202, "4", Grade.TYPE_YEAR_FINAL, null)
    private val semProposed2 = grade(211, "5-", Grade.TYPE_SEMESTER1_PROPOSED, "Semester note")
    private val semFinal2 = grade(212, "5", Grade.TYPE_SEMESTER1_FINAL, "")

    private val pills = listOf(
        "3+" to yearProposed1, "3" to yearFinal1,
        "4-" to yearProposed2, "4" to yearFinal2,
        "5-" to semProposed2, "5" to semFinal2,
    )

    private fun grade(id: Long, name: String, type: Int, description: String?) =
        GradeFull(1, id, name, type, 0f, 0f, 0, null, description, null, 1, 1L, 1L).also {
            it.notes = mutableListOf()
            it.seen = true
        }

    private val averages = AveragesSnapshot(0f, 0, 0f, 0f, 0f, 0f, 0f, null, null)

    private fun semester(subjectId: Long, proposed: GradeFull?, final: GradeFull?, expanded: Boolean) = SemesterItem(
        subjectId = subjectId, number = 1, grades = emptyList(), proposedGrade = proposed, finalGrade = final,
        averages = averages, hasUnseen = false, hideEditor = true, expanded = expanded,
    )

    private fun subject(id: Long, name: String, expanded: Boolean, proposed: GradeFull?, final: GradeFull?, sem: SemesterItem) =
        SubjectItem(
            subjectId = id, name = name, isUnknown = false, semesters = listOf(sem), proposedGrade = proposed,
            finalGrade = final, averages = averages, gradeCount = 0, hasUnseen = false, expanded = expanded,
            firstNonEmptySemesterNumber = null,
        )

    private val formatters = GradesFormatters(
        gradeColor = { Color.Gray },
        averageText = { null },
        semesterAverageText = { _, _ -> null },
        yearAverageText = { null },
        yearSummaryText = { _, _ -> "" },
        weightText = { null },
        gradeDateText = { null },
    )

    private val stats = StatsItem(0f, 0f, 0f, false, 0f, 0f, 0f, false, 0f, 0f, 0f, false, 0f, 0f, 0f)

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(AppCompatActivity::class.java).setup().get()
        val state = GradesUiState.Content(
            subjects = listOf(
                subject(1, "Subject One", expanded = false, yearProposed1, yearFinal1,
                    semester(1, null, null, expanded = false)),
                subject(2, "Subject Two", expanded = true, yearProposed2, yearFinal2,
                    semester(2, semProposed2, semFinal2, expanded = false)),
            ),
            stats = stats,
        )
        activity.setContent {
            MaterialTheme {
                GradesScreen(
                    state = state,
                    formatters = formatters,
                    onSubjectToggle = { subjectToggles += it },
                    onSemesterToggle = { id, n -> semesterToggles += id to n },
                    onGradeClick = { clicked += it },
                    onEditorClick = { _, _ -> },
                    onItemSeen = { seen += it.id },
                )
            }
        }
        idle()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun findRoot(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findRoot(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun root(): SemanticsNode =
        (findRoot(activity.window.decorView) ?: fail("no RootForTest in the window") as Nothing)
            .semanticsOwner.rootSemanticsNode

    private fun all(node: SemanticsNode = root()): List<SemanticsNode> =
        listOf(node) + node.children.flatMap { all(it) }

    private fun texts(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }

    private fun pill(name: String): SemanticsNode =
        all().singleOrNull { texts(it) == listOf(name) } ?: fail("no node of its own for pill $name") as Nothing

    private fun click(node: SemanticsNode) {
        node.config[SemanticsActions.OnClick].action!!.invoke()
        idle()
    }

    @Test
    fun `every proposed and final pill opens the details of its own grade`() {
        for ((name, grade) in pills) {
            clicked.clear()
            val node = pill(name)
            assertTrue("pill $name has no OnClick", node.config.contains(SemanticsActions.OnClick))
            click(node)
            assertEquals("pill $name opened the wrong number of grades", 1, clicked.size)
            assertSame("pill $name opened another grade", grade, clicked.single())
            assertEquals(emptyList<Long>(), subjectToggles)
            assertEquals(emptyList<Pair<Long, Int>>(), semesterToggles)
        }
    }

    @Test
    fun `a pill carries the note marker only when its description is not blank`() {
        val opis = activity.getString(R.string.dialog_grade_details_description)
        for (name in listOf("3+", "5-")) {
            assertEquals("pill $name", listOf(opis), pill(name).config.getOrNull(SemanticsProperties.ContentDescription))
        }
        for (name in listOf("3", "4-", "4", "5")) {
            assertNull("pill $name", pill(name).config.getOrNull(SemanticsProperties.ContentDescription))
        }
    }

    @Test
    fun `each proposed and final pill marks itself seen exactly once`() {
        val expected = mapOf(101L to 1, 102L to 1, 201L to 1, 202L to 1, 211L to 1, 212L to 1)
        assertEquals(expected, seen.groupingBy { it }.eachCount())
        for ((name, _) in pills) if (all().any { texts(it) == listOf(name) }) click(pill(name))
        assertEquals(expected, seen.groupingBy { it }.eachCount())
    }

    @Test
    fun `a subject header still toggles when tapped outside its pills`() {
        val header = all().first { node -> texts(node)?.contains("Subject Two") == true }
        click(header)
        assertEquals(listOf(2L), subjectToggles)
        assertEquals(emptyList<GradeFull>(), clicked)
    }

    private fun unmerged(node: SemanticsNode): List<SemanticsNode> =
        listOf(node) + node.children.flatMap { unmerged(it) }

    private fun Rect.contains(o: Rect) = o.left >= left && o.top >= top && o.right <= right && o.bottom <= bottom

    /**
     * The marker is drawn inside its own pill's layout bounds, so the parent lays out room for it and
     * it never overdraws content another composable owns (the year summary above the pills). Only box
     * and icon sizes are compared: Robolectric's text metrics are fake.
     */
    @Test
    fun `each note marker lies inside the layout bounds of the pill that owns it`() {
        val opis = activity.getString(R.string.dialog_grade_details_description)
        val markers = unmerged(findRoot(activity.window.decorView)!!.semanticsOwner.unmergedRootSemanticsNode)
            .filter { it.config.getOrNull(SemanticsProperties.ContentDescription) == listOf(opis) }
        assertEquals("markers in the fixture", 2, markers.size)
        for (marker in markers) {
            var owner = marker.parent
            while (owner != null && !owner.config.contains(SemanticsActions.OnClick)) owner = owner.parent
            val bounds = owner?.boundsInRoot ?: fail("marker has no clickable ancestor") as Nothing
            assertTrue("marker ${marker.boundsInRoot} sticks out of its pill ${bounds}", bounds.contains(marker.boundsInRoot))
        }
    }

    /**
     * A row where only one pill has a note keeps both boxes aligned (both reserve the marker's room);
     * a row with no noted pill reserves nothing, so it is exactly 8 dp shorter than a noted one.
     */
    @Test
    fun `the marker's room is reserved by both pills of a noted row and by no pill of a plain one`() {
        val density = activity.resources.displayMetrics.density
        for ((p, f) in listOf("3+" to "3", "5-" to "5", "4-" to "4")) {
            val a = pill(p).boundsInRoot
            val b = pill(f).boundsInRoot
            assertEquals("$p/$f tops", a.top, b.top, 0.5f)
            assertEquals("$p/$f heights", a.height, b.height, 0.5f)
        }
        val noted = pill("3+").boundsInRoot.height
        val plain = pill("4-").boundsInRoot.height
        assertEquals("room reserved by a noted row", 8 * density, noted - plain, 0.5f)
    }
}
