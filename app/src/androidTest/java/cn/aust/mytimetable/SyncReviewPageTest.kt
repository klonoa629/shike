package cn.aust.mytimetable

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import cn.aust.mytimetable.data.*
import cn.aust.mytimetable.school.*
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class SyncReviewPageTest {
    @get:Rule val compose = createComposeRule()
    private val day = LocalDate.of(2026, 9, 7)
    private val semester = Semester("s", "测试学期", day, day.plusDays(6), DayOfWeek.MONDAY)
    private val course = SchoolCourse("lesson", "课程设计", day, LocalTime.of(8, 0), LocalTime.of(9, 0),
        listOf("教师"), listOf("101"))
    private val edit = SyncLocal("edit", course.copy(localId = "edit", notes = "带电脑"), false)
    private val backup = TimetableBackup(1, "test", emptyList(), emptyList(), emptyList())
    private var saved: SyncChoices? = null
    private var cancelled = false

    private fun show(conflicts: List<SyncConflict> = emptyList(), warning: RemovalWarning? = null) {
        val download = SemesterDownload(BusinessType("b", "测试"), semester, conflicts.flatMap { it.school }, setOf(1))
        val review = SyncReview(download, backup, conflicts, warning)
        compose.setContent {
            TimetableTheme {
                SyncReviewPage(review, false, { cancelled = true }, { saved = it })
            }
        }
    }

    @Test fun emptyScheduleRequiresExplicitAcknowledgement() {
        show(warning = RemovalWarning(12, 0, mapOf("课程设计" to 12)))
        compose.onNodeWithText("本学期教务课表变为空白").assertIsDisplayed()
        compose.onNodeWithText("确认").assertIsNotEnabled()
        compose.onNodeWithText("我已核对，确认更新教务课表").performClick()
        compose.onNodeWithText("确认").assertIsEnabled().performClick()
        compose.runOnIdle { assertTrue(saved!!.acceptRemovals) }
    }

    @Test fun ambiguousMoveRequiresExplicitNoteTarget() {
        val targets = listOf(course.copy(date = day.plusDays(1)), course.copy(date = day.plusDays(2)))
        show(listOf(SyncConflict(ConflictKind.GROUP, listOf(edit), targets)))
        compose.onNodeWithText("保留我的安排").assertIsSelected()
        compose.onNodeWithText("采用学校新安排").performScrollTo().performClick()
        compose.onNodeWithText("确认").assertIsNotEnabled()
        compose.onNodeWithText("2026-09-09  08:00—09:00").performScrollTo().performClick()
        compose.onNodeWithText("确认").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(setOf("edit"), saved!!.useSchool)
            assertEquals(mapOf("edit" to 1), saved!!.noteTargets)
        }
    }

    @Test fun cancelNeverAppliesThePreview() {
        val next = course.copy(rooms = listOf("202"), date = day.plusDays(1))
        show(listOf(SyncConflict(ConflictKind.MOVED, listOf(edit), listOf(next),
            next.copy(localId = "edit", notes = "带电脑"))))
        compose.onNodeWithText("采用学校新安排").performScrollTo().performClick()
        compose.onNodeWithText("采用后保留备注").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("取消").performClick()
        compose.runOnIdle {
            assertTrue(cancelled)
            assertNull(saved)
        }
    }
}
