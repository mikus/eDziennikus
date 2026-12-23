/*
 * Copyright (c) Mikolaj Olszewski 2026-12-21.
 */
package eu.mikus.edziennik.ui.grades

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.findViewTreeCompositionContext
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import eu.mikus.edziennik.R
import eu.mikus.edziennik.data.db.entity.Grade
import eu.mikus.edziennik.data.db.full.GradeFull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * Pins the period/kind line of [GradeDetailsDialog]'s header (backlog row 239, and the dialog half of
 * row 235): a yearly grade reads "cały rok", not "semestr N"; the six proposed/final types add
 * "proponowana" / "końcowa", because the dialog's filled box gives no other cue; every other grade
 * keeps "semestr N".
 *
 * The real dialog is shown in its own window on a Robolectric activity -- no Compose test rule, which
 * cannot be hosted here -- and the composed texts are read by hand from the unmerged semantics tree
 * of the window's `RootForTest`. The dialog's `Content()` reads the real `App` but this test writes
 * nothing to `App.db`.
 *
 * The dialog reads the grade's history on `Dispatchers.IO`, and that read outlives a dismissal.
 * [tearDown] waits for it, because Compose's UI dispatcher is one static object for the whole test JVM:
 * a resume posted to it after the last `idle()` is wiped from the main queue by Robolectric's reset
 * between tests, the dispatcher keeps believing it is scheduled, and no effect runs again in that JVM.
 * `GradesScreenProposedFinalTest`, which runs next, then failed at random.
 *
 * Not covered: the header box's shape, TalkBack itself, and the Grades-screen pill (row 235's main
 * part).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "pl")
class GradeDetailsDialogPeriodLabelTest {

    private lateinit var activity: AppCompatActivity

    private val recomposers = mutableListOf<Recomposer>()

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(AppCompatActivity::class.java).setup().get()
        // Robolectric's default locale is en-US, where the line reads "semester 1": a "no semestr"
        // check would then pass over the bug.
        assertEquals("semestr 1", activity.getString(R.string.dialog_grade_details_semester_format, 1))
    }

    @After
    fun tearDown() {
        ShadowDialog.getShownDialogs().forEach { it.dismiss() }
        awaitEffects()
    }

    @Test
    fun `a yearly proposed grade reads cały rok and proponowana`() =
        assertEquals(
            listOf("5+", "cały rok · proponowana", "Matematyka"),
            header(grade(1, "5+", Grade.TYPE_YEAR_PROPOSED, semester = 2)),
        )

    @Test
    fun `a yearly final grade reads cały rok and końcowa`() =
        assertEquals(
            listOf("4-", "cały rok · końcowa", "Matematyka"),
            header(grade(2, "4-", Grade.TYPE_YEAR_FINAL, semester = 2)),
        )

    @Test
    fun `a semester proposed grade names its semester and proponowana`() {
        assertEquals(
            listOf("5", "semestr 1 · proponowana", "Matematyka"),
            header(grade(3, "5", Grade.TYPE_SEMESTER1_PROPOSED, semester = 1)),
        )
        assertEquals(
            listOf("5", "semestr 2 · proponowana", "Matematyka"),
            header(grade(4, "5", Grade.TYPE_SEMESTER2_PROPOSED, semester = 2)),
        )
    }

    @Test
    fun `a semester final grade names its semester and końcowa`() {
        assertEquals(
            listOf("4", "semestr 1 · końcowa", "Matematyka"),
            header(grade(5, "4", Grade.TYPE_SEMESTER1_FINAL, semester = 1)),
        )
        assertEquals(
            listOf("4", "semestr 2 · końcowa", "Matematyka"),
            header(grade(6, "4", Grade.TYPE_SEMESTER2_FINAL, semester = 2)),
        )
    }

    @Test
    fun `a normal grade keeps semestr N`() =
        assertEquals(
            listOf("3", "semestr 2", "Matematyka"),
            header(grade(7, "3", Grade.TYPE_NORMAL, semester = 2)),
        )

    @Test
    fun `every other grade type keeps semestr N`() {
        val types = mapOf(
            "TYPE_POINT_AVG" to Grade.TYPE_POINT_AVG,
            "TYPE_POINT_SUM" to Grade.TYPE_POINT_SUM,
            "TYPE_DESCRIPTIVE" to Grade.TYPE_DESCRIPTIVE,
            "TYPE_DESCRIPTIVE_TEXT" to Grade.TYPE_DESCRIPTIVE_TEXT,
            "TYPE_TEXT" to Grade.TYPE_TEXT,
            "TYPE_NO_GRADE" to Grade.TYPE_NO_GRADE,
        )
        var id = 100L
        types.forEach { (typeName, type) ->
            // A distinct name per fixture, so a read of the previous dialog cannot pass for this one.
            val name = "t$type"
            assertEquals(
                "$typeName must keep semestr N",
                listOf(name, "semestr 1", "Matematyka"),
                header(grade(id++, name, type, semester = 1)),
            )
        }
    }

    @Test
    fun `a yearly grade's dialog names no semester in any composed text`() {
        listOf(Grade.TYPE_YEAR_PROPOSED, Grade.TYPE_YEAR_FINAL).forEach { type ->
            val all = allTexts(grade(200L + type, "5", type, semester = 2))
            // The walk must be this dialog's own: an empty or wrong walk has no period line.
            assertTrue("the walk has no 'cały rok' line: $all", all.any { it.startsWith("cały rok · ") })
            assertTrue("a yearly grade's dialog mentions a semester: $all", all.none { "semestr" in it })
        }
        // Positive control: the same walk does find "semestr" in a normal grade's dialog.
        val control = allTexts(grade(300L, "5", Grade.TYPE_NORMAL, semester = 2))
        assertTrue("the walk cannot see 'semestr': $control", control.any { "semestr" in it })
    }

    private fun grade(id: Long, name: String, type: Int, semester: Int) =
        GradeFull(1, id, name, type, 0f, 0f, 0, null, null, null, semester, 1L, 1L).apply {
            notes = mutableListOf()
            // A real points grade carries its maximum; getWeightString formats it for TYPE_POINT_AVG.
            valueMax = 10f
            subjectLongName = "Matematyka"
        }

    private fun header(grade: GradeFull): List<String> = allTexts(grade).take(3)

    /** Opens the dialog, collects every composed text in tree order, and dismisses it. */
    private fun allTexts(grade: GradeFull): List<String> {
        val before = ShadowDialog.getLatestDialog()
        val dialog = GradeDetailsDialog(activity, grade)
        dialog.show()
        idle()
        val shown = ShadowDialog.getLatestDialog()
        assertNotSame("the dialog just shown is not the latest one", before, shown)
        assertTrue("the latest dialog is not showing", shown.isShowing)
        val root = findRoot(shown.window!!.decorView) ?: throw AssertionError("no RootForTest in the dialog window")
        recomposers += (root as View).findViewTreeCompositionContext() as Recomposer
        val texts = all(root.semanticsOwner.unmergedRootSemanticsNode)
            .flatMap { it.config.getOrNull(SemanticsProperties.Text)?.map { t -> t.text } ?: emptyList() }
        shown.dismiss()
        idle()
        return texts
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Idles until every dismissed dialog's recomposer is shut down, which it is only once all its effects ended. */
    private fun awaitEffects() {
        repeat(500) {
            idle()
            if (recomposers.all { it.currentState.value == Recomposer.State.ShutDown }) return
            Thread.sleep(10)
        }
        fail("a dismissed dialog's effects never ended: ${recomposers.map { it.currentState.value }}")
    }

    private fun findRoot(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findRoot(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun all(node: SemanticsNode): List<SemanticsNode> =
        listOf(node) + node.children.flatMap { all(it) }
}
