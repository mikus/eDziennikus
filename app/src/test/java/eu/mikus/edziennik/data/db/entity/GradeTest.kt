/*
 * Copyright (c) Mikolaj Olszewski 2026-12-21.
 */
package eu.mikus.edziennik.data.db.entity

import eu.mikus.edziennik.data.db.full.GradeFull
import java.lang.reflect.Modifier
import kotlin.test.assertEquals
import org.junit.jupiter.api.Test

/** The type classification on [Grade]: [Grade.isProposed], [Grade.isFinal], [Grade.isYearly]. */
class GradeTest {

    /** Every `TYPE_*` constant of [Grade], by name. A new one fails the count until it is classified. */
    private val types: Map<String, Int> = Grade::class.java.declaredFields
        .filter { Modifier.isStatic(it.modifiers) && it.name.startsWith("TYPE_") && it.type == Int::class.javaPrimitiveType }
        .associate { it.name.removePrefix("TYPE_") to it.getInt(null) }

    private fun grade(type: Int) = Grade(1, 1L, "5", type, 5f, 1f, 0, null, null, null, 1, 1L, 1L)

    private fun gradeFull(type: Int) = GradeFull(1, 1L, "5", type, 5f, 1f, 0, null, null, null, 1, 1L, 1L)

    private fun namesWhere(make: (Int) -> Grade, getter: (Grade) -> Boolean) =
        types.filterValues { getter(make(it)) }.keys

    @Test fun `isProposed is true for exactly the three proposed types`() {
        assertEquals(13, types.size)
        assertEquals(
            setOf("SEMESTER1_PROPOSED", "SEMESTER2_PROPOSED", "YEAR_PROPOSED"),
            namesWhere(::grade) { it.isProposed },
        )
    }

    @Test fun `isFinal is true for exactly the three final types`() {
        assertEquals(13, types.size)
        assertEquals(
            setOf("SEMESTER1_FINAL", "SEMESTER2_FINAL", "YEAR_FINAL"),
            namesWhere(::grade) { it.isFinal },
        )
    }

    @Test fun `isYearly is true for exactly the two year types`() {
        assertEquals(13, types.size)
        assertEquals(
            setOf("YEAR_PROPOSED", "YEAR_FINAL"),
            namesWhere(::grade) { it.isYearly },
        )
    }

    @Test fun `a GradeFull answers the same as a Grade of its type`() {
        assertEquals(13, types.size)
        for ((name, type) in types) {
            val g = grade(type)
            val f = gradeFull(type)
            assertEquals(g.isProposed, f.isProposed, "isProposed $name")
            assertEquals(g.isFinal, f.isFinal, "isFinal $name")
            assertEquals(g.isYearly, f.isYearly, "isYearly $name")
        }
        assertEquals(setOf("YEAR_PROPOSED", "YEAR_FINAL"), namesWhere(::gradeFull) { it.isYearly })
    }
}
