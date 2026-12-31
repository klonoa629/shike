package cn.aust.mytimetable

import cn.aust.mytimetable.school.ManualSchedule
import cn.aust.mytimetable.school.ScheduleSlot
import cn.aust.mytimetable.school.SchoolCourse
import cn.aust.mytimetable.school.Semester
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import kotlin.math.pow
import org.junit.Assert.*
import org.junit.Test

class CourseColorsTest {
    private val semester = Semester("1", "秋季", LocalDate.of(2026, 8, 31), LocalDate.of(2027, 1, 17), DayOfWeek.MONDAY)
    private val course = SchoolCourse("school", "编译原理", semester.start, LocalTime.of(8, 0),
        LocalTime.of(10, 0), listOf("教师甲"), listOf("101"))

    @Test fun extraSessionsAndEditsKeepTheSchoolColorAcrossWeeks() {
        val original = listOf(course, course.copy(lessonId = "other", name = "操作系统"))
        val saved = courseColorIndices(original, emptyMap<String, Int>())
        fun extra(week: Int) = ManualSchedule.expand(semester, course.name, "教师乙", "补课",
            listOf(ScheduleSlot(setOf(week), DayOfWeek.FRIDAY, course.start, course.end, "202"))).single()
        val first = extra(4)
        val second = extra(7)
        assertNotEquals(first.lessonId, second.lessonId)
        val edited = course.copy(date = semester.start.plusDays(1), rooms = listOf("301"), notes = "调课")
        assertEquals(saved, courseColorIndices(listOf(second, edited, first, original.last()), saved))
        assertEquals(saved[course.name], courseColorIndices(listOf(second), saved)[course.name])
    }

    @Test fun renamingOneSessionUsesTheExistingNameAndKeepsOtherAssignments() {
        val initial = listOf(course, course.copy(name = "课程设计"))
        val saved = courseColorIndices(initial, emptyMap<String, Int>())
        assertNotEquals(saved[course.name], saved["课程设计"])
        val next = courseColorIndices(initial + course.copy(name = " 课程设计 ") + course.copy(name = "Linux"), saved)
        assertEquals(3, next.values.distinct().size)
        assertEquals(saved, next.filterKeys { it != "Linux" })
    }

    @Test fun distinctNamesUseAllColorsBeforeReuseEvenWithMatchingStringHashes() {
        val names = listOf("Aa", "BB") + (3..coursePalette.size).map { "课程$it" }
        val courses = names.map { course.copy(name = it) }
        val saved = courseColorIndices(courses, emptyMap<String, Int>())
        assertEquals(names.size, saved.values.toSet().size)
        assertEquals(saved, courseColorIndices(courses.reversed(), emptyMap<String, Int>()))
        val extended = courseColorIndices(courses + course.copy(name = "新课程"), saved)
        assertEquals(saved, extended.filterKeys { it in names })
        assertTrue(extended.getValue("新课程") in coursePalette.indices)
    }

    @Test fun bothThemesKeepDistinctFillsAndReadableSmallText() {
        fun luminance(color: Long): Double {
            fun channel(bits: Int): Double {
                val level = ((color shr bits) and 255) / 255.0
                return if (level <= 0.04045) level / 12.92 else ((level + 0.055) / 1.055).pow(2.4)
            }
            return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
        }
        assertEquals(coursePalette.size, coursePalette.map { it.light }.distinct().size)
        assertEquals(coursePalette.size, coursePalette.map { it.dark }.distinct().size)
        for (card in coursePalette) {
            assertTrue((luminance(card.light) + 0.05) / (luminance(0xFF202B34) + 0.05) >= 4.5)
            assertTrue((luminance(0xFFE2E8ED) + 0.05) / (luminance(card.dark) + 0.05) >= 4.5)
        }
    }
}
