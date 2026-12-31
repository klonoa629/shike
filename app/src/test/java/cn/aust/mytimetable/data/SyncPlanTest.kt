package cn.aust.mytimetable.data

import cn.aust.mytimetable.school.SchoolCourse
import cn.aust.mytimetable.school.SchoolFailure
import java.time.LocalDate
import java.time.LocalTime
import org.junit.Assert.*
import org.junit.Test

class SyncPlanTest {
    private val original = SchoolCourse("A", "实验", LocalDate.of(2026, 9, 7), LocalTime.of(8, 0),
        LocalTime.of(10, 0), listOf("甲"), listOf("101"))
    private val note = original.copy(localId = "edit", notes = "记得带电脑")

    private fun compare(mine: SchoolCourse, incoming: SchoolCourse) =
        planSync(mapOf("old" to original), mapOf("old" to incoming), mapOf("old" to SyncLocal("edit", mine, false)))

    @Test fun notesFollowChangesToAllUneditedFields() {
        val incoming = original.copy(name = "新课名", teachers = listOf("乙"), rooms = emptyList())
        val plan = compare(note, incoming)
        assertFalse(plan.needsReview)
        assertEquals(incoming.copy(localId = "edit", notes = note.notes), plan.updates.single().course)
    }

    @Test fun independentFieldsAndLocalTimeSurvive() {
        val manualTime = note.copy(date = note.date.plusDays(1), rooms = listOf("102"))
        val plan = compare(manualTime, original.copy(teachers = listOf("乙")))
        assertEquals(manualTime.copy(teachers = listOf("乙")), plan.updates.single().course)
        assertFalse(plan.needsReview)
    }

    @Test fun sameRoomChangeOnBothSidesIsNotAConflict() {
        val mine = note.copy(rooms = listOf("201"))
        val plan = compare(mine, original.copy(rooms = mine.rooms))
        assertFalse(plan.needsReview)
        assertTrue(plan.updates.isEmpty())
    }

    @Test fun conflictingRoomsKeepBothCandidatesAndSharedEdits() {
        val mine = note.copy(rooms = listOf("102"), name = "个人课名")
        val theirs = original.copy(teachers = listOf("乙"), rooms = listOf("103"))
        val conflict = compare(mine, theirs).conflicts.single()
        assertEquals(ConflictKind.DETAILS, conflict.kind)
        assertEquals(mine.copy(teachers = theirs.teachers), conflict.local.single().course)
        assertEquals(theirs, conflict.school.single())
        assertEquals(mine.copy(rooms = theirs.rooms, teachers = theirs.teachers), conflict.acceptingSchool(emptyMap()).single())
    }

    @Test fun simultaneousMovesRequireExplicitEvenWhenOnlyOneWasEdited() {
        val old = mapOf("a" to original, "b" to original.copy(date = original.date.plusDays(1)))
        val fresh = mapOf("c" to original.copy(date = original.date.plusDays(2)))
        val conflict = planSync(old, fresh, mapOf("a" to SyncLocal("edit", note, false))).conflicts.single()
        assertEquals(ConflictKind.GROUP, conflict.kind)
        assertThrows(SchoolFailure::class.java) { conflict.acceptingSchool(emptyMap()) }
        assertThrows(SchoolFailure::class.java) { conflict.acceptingSchool(mapOf("edit" to 1)) }
        assertEquals(note.notes, conflict.acceptingSchool(mapOf("edit" to 0)).single().notes)
    }

    @Test fun noNotesAreLostWhenTwoAreAssignedToOneNewClass() {
        val conflict = SyncConflict(ConflictKind.GROUP, listOf(
            SyncLocal("one", note, false), SyncLocal("two", note.copy(notes = "交报告"), false)
        ), listOf(original))
        val result = conflict.acceptingSchool(mapOf("one" to 0, "two" to 0)).single()
        assertEquals("记得带电脑\n交报告", result.notes)
    }

    @Test fun oneForOneMoveAdoptsTimeAndKeepsNote() {
        val later = original.copy(start = LocalTime.NOON, end = LocalTime.of(14, 0), rooms = listOf("102"))
        val plan = planSync(mapOf("old" to original), mapOf("next" to later),
            mapOf("old" to SyncLocal("edit", note, false)))
        val conflict = plan.conflicts.single()
        assertEquals(ConflictKind.MOVED, conflict.kind)
        assertEquals(later, conflict.school.single())
        assertEquals(later.copy(localId = "edit", notes = note.notes), conflict.acceptingSchool(emptyMap()).single())
        assertNull(plan.warning)
    }

    @Test fun deletionGuardHandlesSmallAndLargeTerms() {
        fun courses(count: Int) = (1..count).associate { it.toString() to original.copy(date = original.date.plusDays(it.toLong())) }
        fun warning(before: Int, after: Int) = planSync(courses(before), courses(after), emptyMap()).warning
        assertNull(warning(0, 0))
        assertEquals(1, warning(1, 0)!!.count)
        assertNull(warning(4, 2))
        assertEquals(3, warning(12, 9)!!.count)
        assertNull(warning(13, 10))
        assertNull(warning(100, 91))
        assertEquals(10, warning(100, 90)!!.count)
    }

    @Test fun unrelatedAdditionsDoNotHideRemovals() {
        val old = (1..10).associate { it.toString() to original.copy(date = original.date.plusDays(it.toLong())) }
        val changed = old.mapValues { it.value.copy(lessonId = "other", name = "新课程") }
        val warning = planSync(old, changed, emptyMap()).warning!!
        assertEquals(10, warning.before)
        assertEquals(10, warning.after)
        assertEquals(mapOf(original.name to 10), warning.removed)
    }
}
