package cn.aust.mytimetable.data

import cn.aust.mytimetable.school.*
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import org.junit.Assert.*
import org.junit.Test

class StoredSemesterTest {
    private val term = Semester("1", "秋季", LocalDate.of(2026, 9, 2), LocalDate.of(2026, 9, 22), DayOfWeek.MONDAY)
    private fun course(day: String) = SchoolCourse("a", "测试课", LocalDate.parse(day), LocalTime.of(9, 0),
        LocalTime.of(10, 0), listOf("教师"), emptyList())
    private val courses = listOf("2026-09-02", "2026-09-06", "2026-09-07", "2026-09-22").map(::course)
    private val data = SemesterDownload(BusinessType("b", "测试"), term, courses, (1..term.weekCount).toSet())

    @Test fun partialWeeksEmptyWeeksAndBoundaryDaysRemainCorrect() {
        val stored = StoredSemester(data, 1)
        assertEquals(courses.take(2), stored.week(1).courses)
        assertEquals(courses.slice(2..2), stored.week(2).courses)
        assertTrue(stored.week(3).courses.isEmpty())
        assertEquals(courses.takeLast(1), stored.week(4).courses)
        assertThrows(IllegalArgumentException::class.java) { stored.week(0) }
        assertThrows(IllegalArgumentException::class.java) { stored.week(5) }
    }

    @Test fun switchingWeeksDoesNotRescanTheTermAndEditingRebuildsTheIndex() {
        var reads = 0
        val tracked = object : AbstractList<SchoolCourse>() {
            override val size = courses.size
            override fun get(index: Int): SchoolCourse {
                reads++
                return courses[index]
            }
        }
        val stored = StoredSemester(data, 1, tracked)
        repeat(30) { for (week in 1..term.weekCount) stored.week(week) }
        assertEquals(courses.size, reads)
        val moved = course("2026-09-18").copy(notes = "带报告", manual = true)
        val edited = stored.copy(effectiveCourses = courses.drop(1) + moved)
        assertEquals(listOf(moved), edited.week(3).courses)
        assertEquals(listOf(courses[1]), edited.week(1).courses)
        assertTrue(stored.week(3).courses.isEmpty())
    }
}
