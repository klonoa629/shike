package cn.aust.mytimetable.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.aust.mytimetable.school.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class TimetableDatabaseTest {
    private lateinit var db: TimetableDatabase
    private lateinit var store: LocalTimetableStore
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val semester = Semester("test", "测试学期", LocalDate.parse("2026-08-31"),
        LocalDate.parse("2027-01-17"), DayOfWeek.MONDAY)
    private val course = SchoolCourse("test", "测试课", semester.start, LocalTime.of(8, 0),
        LocalTime.of(9, 0), listOf("测试教师甲", "测试教师乙"), emptyList())
    private fun download(courses: List<SchoolCourse> = listOf(course)) = SemesterDownload(
        BusinessType("test", "测试业务"), semester, courses, (1..20).toSet())

    @Before fun create() {
        db = Room.inMemoryDatabaseBuilder(context, TimetableDatabase::class.java).build()
        store = LocalTimetableStore(db.timetable())
    }
    @After fun close() { db.close() }

    @Test fun signedOutSessionHidesDataAndSameAccountRecoversItsScheduleOffline() {
        store.save("test-account", download().copy(semester = semester.copy(id = "previous")), 500)
        store.save("test-account", download(), 1000)
        store.edit(semester, listOf(course.copy(notes = "实验报告")), course)
        val before = store.backup("test-account", 2000)

        val signedOut = store.openSession(null) { error("退出后不应计算课表周次") }
        assertFalse(signedOut.signedIn)
        assertNull(signedOut.stored)
        assertNull(signedOut.preview)
        assertNull(signedOut.currentKey)
        assertNull(signedOut.currentSuccessfulAt)
        assertTrue(signedOut.semesters.isEmpty())
        assertThrows(TimetableOwnerMismatch::class.java) {
            store.openSession("another-account") { error("其他账号不应读取课表") }
        }

        val restored = store.openSession("test-account") { 1 }
        assertTrue(restored.signedIn)
        assertFalse(restored.busy)
        assertEquals(2, restored.semesters.size)
        assertEquals(before.currentKey, restored.currentKey)
        assertEquals(1000L, restored.currentSuccessfulAt)
        assertEquals("实验报告", restored.preview!!.courses.single().notes)
        assertEquals(before, store.backup("test-account", 2000))
    }

    @Test fun previousAccountInAnySemesterBlocksSessionBeforeReadingCourses() {
        store.save("test-account", download(), 1000)
        val current = db.timetable().snapshot()!!
        db.timetable().writeSnapshot(current.copy(id = "another-term", ownerKey = "unrelated-owner"))
        assertThrows(TimetableOwnerMismatch::class.java) {
            store.openSession("test-account") { error("归属核对必须早于读取课表") }
        }
        assertEquals(2, db.timetable().snapshots().size)
        assertEquals(current, db.timetable().snapshot())
    }

    @Test fun unreadableSemesterDoesNotExposePartialDataOrReplaceIt() {
        store.save("test-account", download(), 1000)
        val invalid = db.timetable().snapshot()!!.copy(occurrenceCount = 2)
        db.timetable().writeSnapshot(invalid)
        val restored = store.openSession("test-account") { 1 }
        assertTrue(restored.signedIn)
        assertTrue(restored.storageProblem)
        assertNull(restored.preview)
        assertNull(restored.stored)
        assertTrue(restored.semesters.isEmpty())
        assertEquals(invalid, db.timetable().snapshot())
        assertEquals(1, db.timetable().courses(invalid.id).size)
    }

    @Test fun backupRestoresAllSemestersNotesAndDeletionRecords() {
        store.save("test-account", download(), 1000)
        store.edit(semester, emptyList(), course, delete = true)
        val manual = course.copy(lessonId = "manual", date = course.date.plusDays(1), notes = "实验改到这里")
        store.edit(semester, listOf(manual))
        val oldKey = store.currentKey()!!
        val next = semester.copy(id = "next", label = "下一学期")
        store.save("test-account", download().copy(semester = next), 1500)
        val nextCourse = store.load()!!.effectiveCourses.single()
        store.edit(next, listOf(nextCourse.copy(notes = "带电脑")), nextCourse)
        val before = store.backup("test-account", 2000)
        val encoded = BackupCodec.encode(before)
        val decoded = BackupCodec.decode(java.io.ByteArrayInputStream(encoded))
        // Replacing a newer local edit exercises actual restoration rather than an unchanged round trip.
        store.edit(next, listOf(manual.copy(date = manual.date.plusDays(1))))
        val summary = store.restore("test-account", decoded)
        assertEquals(2, summary.semesters.size)
        assertEquals(2, summary.courses)
        assertEquals(before, store.backup("test-account", 2000))
        assertEquals("实验改到这里", store.load(oldKey)!!.effectiveCourses.single().notes)
        assertEquals("带电脑", store.load()!!.effectiveCourses.single().notes)
        // A later school sync must still honor the restored deletion tombstone and manual course.
        store.save("test-account", download(), 3000, current = false)
        assertEquals("manual", store.load(oldKey)!!.effectiveCourses.single().lessonId)
    }

    @Test fun invalidBackupRollsBackEvenAfterReplacementHasStarted() {
        store.save("test-account", download(), 1000)
        val before = store.backup("test-account", 2000)
        val invalid = before.copy(courses = before.courses.map { it.copy(endMinute = 8 * 60 + 30) })
        assertThrows(SchoolFailure::class.java) { store.restore("test-account", invalid) }
        assertEquals(before, store.backup("test-account", 2000))
        assertThrows(SchoolFailure::class.java) {
            store.restore("test-account", before.copy(courses = before.courses + before.courses))
        }
        assertEquals(before, store.backup("test-account", 2000))
    }

    @Test fun wrongAccountOrOrphanChangesNeverReplaceData() {
        store.save("test-account", download(), 1000)
        val before = store.backup("test-account", 2000)
        assertThrows(SchoolFailure::class.java) { store.restore("another-account", before) }
        assertThrows(SchoolFailure::class.java) {
            store.restore("test-account", before.copy(changes = listOf(LocalChangeRow("orphan", "missing", null, false, "{}"))))
        }
        assertEquals(before, store.backup("test-account", 2000))
    }

    @Test fun previewInIsolatedDatabaseDoesNotChangeLiveCourses() {
        store.save("test-account", download(), 1000)
        val backup = store.backup("test-account", 2000)
        store.edit(semester, listOf(course.copy(date = course.date.plusDays(1), notes = "新安排")))
        val before = store.backup("test-account", 3000)
        val staging = Room.inMemoryDatabaseBuilder(context, TimetableDatabase::class.java).build()
        try {
            assertEquals(1, LocalTimetableStore(staging.timetable()).restore("test-account", backup).courses)
        } finally { staging.close() }
        assertEquals(before, store.backup("test-account", 3000))
    }

    @Test fun allWeeksAndSuccessfulTimeRoundTripWithoutNetwork() {
        store.save("test-account", download(), 1000)
        val restored = store.load()!!
        assertEquals(1000L, restored.successfulAt)
        assertEquals(listOf(course), restored.week(1).courses)
        assertTrue(restored.week(20).courses.isEmpty())
        assertEquals(20, restored.download.completedWeeks.size)
    }

    @Test fun insertionFailureRollsBackDeletedRowsAndTimestamp() {
        store.save("test-account", download(), 1000)
        val before = db.timetable().readSnapshot()!!
        // Force a real SQLite constraint failure after DELETE inside the transaction.
        try {
            db.timetable().replace(before.first.copy(successfulAt = 2000), before.second + before.second)
            fail("重复主键应该失败")
        } catch (_: android.database.sqlite.SQLiteConstraintException) {
            // 主键冲突应回滚上面的删除，继续核对原始记录。
        }
        assertEquals(before, db.timetable().readSnapshot())
        assertEquals(1000L, store.load()!!.successfulAt)
    }

    @Test fun incompleteOrConflictingCandidateLeavesOldSemesterUntouched() {
        store.save("test-account", download(), 1000)
        val before = store.load()
        assertThrows(SchoolFailure::class.java) {
            store.save("test-account", download().copy(completedWeeks = setOf(1)), 2000)
        }
        assertThrows(SchoolFailure::class.java) {
            store.save("test-account", download(listOf(course, course)), 2000)
        }
        assertEquals(before, store.load())
    }

    @Test fun differentAccountCannotOverwriteExistingTimetable() {
        store.save("test-account", download(), 1000)
        assertThrows(SchoolFailure::class.java) { store.save("another-account", download(emptyList()), 2000) }
        assertEquals(listOf(course), store.load()!!.download.courses)
    }

    @Test fun emptySemesterRequiresExplicitApprovalAndPreservesPersonalCourses() {
        store.save("test-account", download(), 1000)
        val added = manual()
        store.edit(semester, added)
        val before = store.backup("test-account", 1)
        val incoming = download(emptyList())
        assertThrows(SyncReviewRequired::class.java) { store.save("test-account", incoming, 2000) }
        val review = store.previewSync("test-account", incoming)!!
        assertEquals(0, review.warning!!.after)
        assertThrows(SchoolFailure::class.java) { store.resolveSync("test-account", review, SyncChoices(), 2000) }
        assertEquals(before, store.backup("test-account", 1))
        store.resolveSync("test-account", review, SyncChoices(acceptRemovals = true), 2000)
        val restored = store.load()!!
        assertTrue(restored.download.courses.isEmpty())
        assertEquals(added, restored.effectiveCourses)
        assertEquals(2000L, restored.successfulAt)
        assertEquals(20, restored.download.completedWeeks.size)
    }

    @Test fun diskDatabaseSurvivesCloseAndReopen() {
        // Isolated test database only; never open/delete the user's timetable.db.
        val name = "timetable-test-${UUID.randomUUID()}.db"
        try {
            val first = Room.databaseBuilder(context, TimetableDatabase::class.java, name).build()
            try {
                LocalTimetableStore(first.timetable()).save("test-account", download(), 3000)
            } finally { first.close() }
            val reopened = Room.databaseBuilder(context, TimetableDatabase::class.java, name).build()
            try {
                val restored = LocalTimetableStore(reopened.timetable()).load()!!
                assertEquals(listOf(course), restored.week(1).courses)
                assertEquals(3000L, restored.successfulAt)
            } finally { reopened.close() }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private fun manual() = ManualSchedule.expand(semester, "实验", "老师", "带电脑", listOf(
        ScheduleSlot(setOf(7, 8), DayOfWeek.SATURDAY, LocalTime.of(18, 30), LocalTime.of(21, 30))))

    @Test fun batchEditMoveAndDeleteOnlyAffectOneOccurrence() {
        store.save("test-account", download(), 1000)
        val added = manual()
        store.edit(semester, added)
        val moved = added[1].copy(date = added[1].date.plusDays(1), notes = "改到周日")
        store.edit(semester, listOf(moved), added[1])
        assertEquals(listOf(added[0]), store.load()!!.week(7).courses)
        assertEquals(listOf(moved), store.load()!!.week(8).courses)
        store.edit(semester, emptyList(), moved, delete = true)
        assertTrue(store.load()!!.week(8).courses.isEmpty())
        assertEquals(listOf(added[0]), store.load()!!.week(7).courses)
        assertEquals(1000L, store.load()!!.successfulAt)
    }

    @Test fun rejectedBatchAndRejectedEditRollBackEveryRow() {
        store.save("test-account", download(), 1000)
        val added = manual()
        val before = store.load()
        val conflict = added[0].copy(localId = "conflict", date = course.date, start = course.start, end = course.end)
        assertThrows(SchoolFailure::class.java) { store.edit(semester, added + conflict) }
        assertEquals(before, store.load())
        store.edit(semester, added)
        val saved = store.load()
        assertThrows(SchoolFailure::class.java) { store.edit(semester, listOf(conflict), added[0]) }
        assertEquals(saved, store.load())
    }

    @Test fun syncPreservesManualCoursesAndSingleSchoolOverride() {
        store.save("test-account", download(), 1000)
        store.edit(semester, manual())
        store.edit(semester, listOf(course.copy(notes = "老师临时通知", start = LocalTime.of(10, 0), end = LocalTime.of(11, 0))), course)
        val before = store.load()!!.effectiveCourses
        store.save("test-account", download(), 2000)
        assertEquals(before, store.load()!!.effectiveCourses)
        assertEquals(2000L, store.load()!!.successfulAt)
        assertEquals(listOf(course), store.load()!!.download.courses)
    }

    @Test fun conflictingOrAmbiguouslyRescheduledSchoolSyncPreservesEverything() {
        store.save("test-account", download(), 1000)
        val added = manual()
        store.edit(semester, added)
        val before = store.load()
        assertThrows(SchoolFailure::class.java) { store.save("test-account", download(listOf(course, added[0].copy(manual = false, localId = null))), 2000) }
        assertEquals(before, store.load())
        store.edit(semester, listOf(course.copy(notes = "备注")), course)
        val edited = store.load()
        assertThrows(SchoolFailure::class.java) { store.save("test-account", download(listOf(course.copy(date = course.date.plusDays(1)))), 3000) }
        assertEquals(edited, store.load())
    }

    @Test fun reviewIsReadOnlyAndKeepingLocalPreservesRoomsNotesAndFutureSync() {
        store.save("test-account", download(), 1000)
        store.edit(semester, manual())
        store.edit(semester, listOf(course.copy(notes = "保留备注", rooms = listOf("实验室"))), course)
        val before = store.backup("test-account", 1)
        val changed = download(listOf(course.copy(date = course.date.plusDays(1))))
        val review = store.previewSync("test-account", changed)!!
        assertEquals(before, store.backup("test-account", 1))
        assertEquals(1, review.conflicts.size)
        assertEquals(changed.courses, review.conflicts.single().school)
        val saved = store.resolveSync("test-account", review, SyncChoices(), 2000)
        assertEquals(3, saved.effectiveCourses.size)
        assertTrue(saved.effectiveCourses.any { it.notes == "保留备注" && it.rooms == listOf("实验室") })
        assertFalse(saved.effectiveCourses.any { it.date == course.date.plusDays(1) })
        assertEquals(saved.effectiveCourses, store.save("test-account", changed, 3000).effectiveCourses)
        val backup = store.backup("test-account", 4000)
        store.restore("test-account", backup)
        assertEquals(saved.effectiveCourses, store.load()!!.effectiveCourses)
    }

    @Test fun choosingSchoolOnlyReplacesConflictedLocalChanges() {
        store.save("test-account", download(), 1000)
        val added = manual()
        store.edit(semester, added)
        store.edit(semester, listOf(course.copy(notes = "旧备注")), course)
        val changed = download(listOf(course.copy(date = course.date.plusDays(1), rooms = listOf("新教室"))))
        val review = store.previewSync("test-account", changed)!!
        val saved = store.resolveSync("test-account", review, SyncChoices(setOf(review.conflicts.single().id)), 2000)
        val adopted = saved.effectiveCourses.single { !it.manual }
        assertEquals("旧备注", adopted.notes)
        assertEquals(changed.courses.single(), adopted.copy(notes = "", localId = null))
        assertEquals(added, saved.effectiveCourses.filter { it.manual })
        assertEquals(saved, store.load())
        assertNull(store.previewSync("test-account", changed))
        assertEquals(saved.effectiveCourses, store.save("test-account", changed, 3000).effectiveCourses)
    }

    @Test fun staleReviewCannotOverwriteLaterEdits() {
        store.save("test-account", download(), 1000)
        store.edit(semester, listOf(course.copy(notes = "备注")), course)
        val review = store.previewSync("test-account", download(emptyList()))!!
        store.edit(semester, manual())
        val before = store.backup("test-account", 1)
        assertThrows(SchoolFailure::class.java) {
            store.resolveSync("test-account", review, SyncChoices(acceptRemovals = true), 2000)
        }
        assertEquals(before, store.backup("test-account", 1))
    }

    @Test fun reviewingOneTermDoesNotReadCourseListsForOtherTerms() {
        val courseReads = java.util.concurrent.atomic.AtomicInteger()
        val isolated = Room.inMemoryDatabaseBuilder(context, TimetableDatabase::class.java)
            .setQueryCallback({ sql, _ ->
                if (sql.contains("FROM school_courses", ignoreCase = true)) courseReads.incrementAndGet()
            }, java.util.concurrent.Executor { it.run() })
            .build()
        try {
            val local = LocalTimetableStore(isolated.timetable())
            repeat(7) { index ->
                local.save("test-account", download().copy(semester = semester.copy(id = "term-$index")), 1000)
            }
            local.save("test-account", download(), 2000)
            local.edit(semester, listOf(course.copy(notes = "保留")), course)
            val before = local.backup("test-account", 1)
            courseReads.set(0)
            val review = local.previewSync("test-account", download(emptyList()))!!
            assertEquals(1, courseReads.getAndSet(0))
            val blocked = assertThrows(SyncReviewRequired::class.java) {
                local.save("test-account", download(emptyList()), 2500)
            }
            assertEquals(1, courseReads.get())
            assertEquals(review, blocked.review)
            assertEquals(before, local.backup("test-account", 1))
            assertEquals(1, review.conflicts.size)
            local.recognizeCurrent(semesterKey("test", "term-1"))
            val changed = local.backup("test-account", 1)
            assertThrows(SchoolFailure::class.java) {
                local.resolveSync("test-account", review, SyncChoices(acceptRemovals = true), 3000)
            }
            assertEquals(changed, local.backup("test-account", 1))
        } finally { isolated.close() }
    }

    @Test fun reviewFromBlockedSaveCanBeConfirmedWithoutOverwritingHistory() {
        val priorTerm = semester.copy(id = "prior")
        val prior = store.save("test-account", download().copy(semester = priorTerm), 1000)
        val priorKey = store.currentKey()!!
        store.save("test-account", download(), 2000)
        store.edit(semester, listOf(course.copy(notes = "带实验报告")), course)
        val next = course.copy(date = course.date.plusWeeks(1), rooms = listOf("新教室"))
        val before = store.backup("test-account", 1)
        val review = assertThrows(SyncReviewRequired::class.java) {
            store.save("test-account", download(listOf(next)), 3000)
        }.review
        assertEquals(before, store.backup("test-account", 1))
        val result = store.resolveSync("test-account", review, SyncChoices(setOf(review.conflicts.single().id)), 3000)
        assertEquals("带实验报告", result.week(2).courses.single().notes)
        assertEquals(next.rooms, result.week(2).courses.single().rooms)
        assertTrue(result.week(1).courses.isEmpty())
        assertEquals(prior, store.load(priorKey))
    }

    @Test fun conflictResolutionRollsBackAllChangesOnOverlap() {
        store.save("test-account", download(), 1000)
        store.edit(semester, listOf(course.copy(notes = "备注")), course)
        val replacement = course.copy(date = course.date.plusDays(1))
        val other = course.copy(lessonId = "other", name = "另一门课")
        val review = store.previewSync("test-account", download(listOf(replacement, other)))!!
        val before = store.backup("test-account", 1)
        assertThrows(SchoolFailure::class.java) { store.resolveSync("test-account", review, SyncChoices(), 2000) }
        assertEquals(before, store.backup("test-account", 1))
        val choices = SyncChoices(setOf(review.conflicts.single().id))
        assertEquals(2, store.resolveSync("test-account", review, choices, 2000).effectiveCourses.size)
    }

    @Test fun keepingDeletedOccurrenceSuppressesSchoolReplacement() {
        store.save("test-account", download(), 1000)
        store.edit(semester, emptyList(), course, delete = true)
        val changed = download(listOf(course.copy(date = course.date.plusDays(1))))
        val review = store.previewSync("test-account", changed)!!
        assertTrue(review.conflicts.single().local.single().deleted)
        assertTrue(store.resolveSync("test-account", review, SyncChoices(), 2000).effectiveCourses.isEmpty())
        assertTrue(store.save("test-account", changed, 3000).effectiveCourses.isEmpty())
    }

    @Test fun freshInstallAndUnchangedSyncNeedNoReview() {
        assertNull(store.previewSync("test-account", download()))
        store.save("test-account", download(), 1000)
        store.edit(semester, listOf(course.copy(notes = "备注")), course)
        assertNull(store.previewSync("test-account", download()))
    }

    @Test fun previousBackupKeepsNotesAcrossRoomAndTeacherUpdates() {
        val old = course.copy(rooms = listOf("原教室"))
        store.save("test-account", download(listOf(old)), 1000)
        store.edit(semester, listOf(old.copy(notes = "带电脑")), old)
        val backup = store.backup("test-account")
        val legacy = backup.changes.single().copy(payload = """{"lesson":"test","name":"测试课","date":"2026-08-31","start":"08:00","end":"09:00","notes":"带电脑","teachers":["测试教师甲","测试教师乙"],"rooms":["原教室"]}""")
        store.restore("test-account", backup.copy(changes = listOf(legacy)))
        val moved = old.copy(rooms = listOf("新教室"), teachers = listOf("新教师"))
        val incoming = download(listOf(moved))
        assertNull(store.previewSync("test-account", incoming))
        val saved = store.save("test-account", incoming, 2000)
        assertEquals(moved.copy(notes = "带电脑", localId = legacy.id), saved.effectiveCourses.single())
        val bytes = BackupCodec.encode(store.backup("test-account"))
        store.restore("test-account", BackupCodec.decode(bytes.inputStream()))
        assertEquals(saved, store.load())
        val later = moved.copy(rooms = listOf("第三间教室"))
        val refreshed = store.save("test-account", download(listOf(later)), 3000)
        assertEquals(later.copy(notes = "带电脑", localId = legacy.id), refreshed.effectiveCourses.single())
    }

    @Test fun sameFieldConflictCannotBeBypassedAndBothChoicesRetainNotes() {
        store.save("test-account", download(), 1000)
        store.edit(semester, listOf(course.copy(notes = "报告", rooms = listOf("甲"))), course)
        val original = store.backup("test-account", 1)
        val remote = course.copy(rooms = listOf("乙"), teachers = listOf("教师丙"))
        val incoming = download(listOf(remote))
        for (adopt in listOf(false, true)) {
            store.restore("test-account", original)
            assertThrows(SyncReviewRequired::class.java) { store.save("test-account", incoming, 2000) }
            val review = store.previewSync("test-account", incoming)!!
            assertEquals(original, store.backup("test-account", 1))
            val id = review.conflicts.single().id
            val choice = SyncChoices(if (adopt) setOf(id) else emptySet())
            val result = store.resolveSync("test-account", review, choice, 2000)
            val displayed = result.effectiveCourses.single()
            assertEquals("报告", displayed.notes)
            assertEquals(listOf(if (adopt) "乙" else "甲"), displayed.rooms)
            assertEquals(remote.teachers, displayed.teachers)
            assertEquals(result, store.load())
            assertNull(store.previewSync("test-account", incoming))
        }
    }

    @Test fun resolvingRoomConflictDoesNotChangePrivatelyMovedTimeOrSourceKey() {
        store.save("test-account", download(), 1000)
        val mine = course.copy(rooms = listOf("个人教室"), date = course.date.plusDays(1), notes = "分组验收")
        store.edit(semester, listOf(mine), course)
        val originalKey = store.backup("test-account").changes.single().originalKey
        val incoming = download(listOf(course.copy(rooms = listOf("学校新教室"))))
        val review = store.previewSync("test-account", incoming)!!
        val choices = SyncChoices(setOf(review.conflicts.single().id))
        val saved = store.resolveSync("test-account", review, choices, 2000)
        assertEquals(mine.copy(rooms = listOf("学校新教室")), saved.effectiveCourses.single().copy(localId = null))
        assertEquals(originalKey, store.backup("test-account").changes.single().originalKey)
        assertEquals(saved, store.load())
        assertNull(store.previewSync("test-account", incoming))
        val again = store.save("test-account", download(listOf(course.copy(rooms = listOf("教室三")))), 3000)
        assertEquals(mine.copy(rooms = listOf("教室三")), again.effectiveCourses.single().copy(localId = null))
    }

    @Test fun acceptingNewTimeKeepsIndependentLocationAndRebindsNoteForNextSync() {
        store.save("test-account", download(), 1000)
        store.edit(semester, listOf(course.copy(notes = "带设备", rooms = listOf("实验室"))), course)
        val next = course.copy(date = course.date.plusDays(1))
        val review = store.previewSync("test-account", download(listOf(next)))!!
        val choices = SyncChoices(setOf(review.conflicts.single().id))
        val result = store.resolveSync("test-account", review, choices, 2000)
        assertEquals(next.copy(notes = "带设备", rooms = listOf("实验室")), result.effectiveCourses.single().copy(localId = null))
        assertEquals(result, store.load())
        val updated = next.copy(teachers = listOf("新教师"))
        val again = store.save("test-account", download(listOf(updated)), 3000)
        assertEquals(updated.copy(notes = "带设备", rooms = listOf("实验室")), again.effectiveCourses.single().copy(localId = null))
    }

    @Test fun adoptingUnannotatedSchoolMoveLeavesNoRedundantOverride() {
        store.save("test-account", download(), 1000)
        store.edit(semester, listOf(course.copy(rooms = listOf("临时教室"))), course)
        val incoming = download(listOf(course.copy(date = course.date.plusDays(1), rooms = listOf("正式教室"))))
        val review = store.previewSync("test-account", incoming)!!
        val choices = SyncChoices(setOf(review.conflicts.single().id))
        val saved = store.resolveSync("test-account", review, choices, 2000)
        assertEquals(incoming.courses, saved.effectiveCourses)
        assertTrue(store.backup("test-account").changes.isEmpty())
    }

    @Test fun multipleMovesRequireASelectionForEachNoteAndPersistAcrossSync() {
        val next = course.copy(date = course.date.plusDays(1))
        store.save("test-account", download(listOf(course, next)), 1000)
        store.edit(semester, listOf(course.copy(notes = "第一条")), course)
        store.edit(semester, listOf(next.copy(notes = "第二条")), next)
        val before = store.backup("test-account", 1)
        val incoming = download(listOf(course.copy(date = course.date.plusDays(2)), next.copy(date = next.date.plusDays(2))))
        val review = store.previewSync("test-account", incoming)!!
        val conflict = review.conflicts.single()
        val incomplete = SyncChoices(setOf(conflict.id))
        assertFalse(incomplete.ready(review))
        assertThrows(SchoolFailure::class.java) { store.resolveSync("test-account", review, incomplete, 2000) }
        assertEquals(before, store.backup("test-account", 1))
        val targets = conflict.local.associate { it.id to if (it.course.date == course.date) 1 else 0 }
        val choice = incomplete.copy(noteTargets = targets)
        assertTrue(choice.ready(review))
        val result = store.resolveSync("test-account", review, choice, 2000)
        assertEquals(listOf("第二条", "第一条"), result.effectiveCourses.map { it.notes })
        assertEquals(result.effectiveCourses, store.save("test-account", incoming, 3000).effectiveCourses)
        assertEquals(2, store.backup("test-account").changes.size)
    }

    @Test fun removedCourseWithNotesIsPreservedAsManual() {
        store.save("test-account", download(), 1000)
        store.edit(semester, listOf(course.copy(notes = "课程设计验收")), course)
        val incoming = download(emptyList())
        val review = store.previewSync("test-account", incoming)!!
        val drop = SyncChoices(setOf(review.conflicts.single().id), acceptRemovals = true)
        assertFalse(drop.ready(review))
        assertThrows(SchoolFailure::class.java) { store.resolveSync("test-account", review, drop, 2000) }
        val kept = store.resolveSync("test-account", review, SyncChoices(acceptRemovals = true), 2000)
        assertTrue(kept.effectiveCourses.single().manual)
        assertEquals("课程设计验收", store.save("test-account", incoming, 3000).effectiveCourses.single().notes)
    }

    @Test fun newEmptyTermNeverClearsPreviousTerms() {
        store.save("test-account", download(), 1000)
        store.edit(semester, manual())
        val before = store.load()
        val key = store.currentKey()!!
        val incoming = download(emptyList()).copy(semester = semester.copy(id = "new"))
        assertNull(store.previewSync("test-account", incoming))
        assertTrue(store.save("test-account", incoming, 2000).effectiveCourses.isEmpty())
        assertEquals(before, store.load(key))
    }

    @Test fun massRemovalBlocksDirectSaveAndStaleConfirmation() {
        val courses = (0..11).map { course.copy(date = course.date.plusDays(it.toLong())) }
        store.save("test-account", download(courses), 1000)
        val incoming = download(courses.drop(3))
        val review = store.previewSync("test-account", incoming)!!
        assertEquals(3, review.warning!!.count)
        assertTrue(review.conflicts.isEmpty())
        assertThrows(SyncReviewRequired::class.java) { store.save("test-account", incoming, 2000) }
        assertEquals(1000L, store.load()!!.successfulAt)
        store.edit(semester, manual())
        val baseline = store.backup("test-account", 1)
        assertThrows(SchoolFailure::class.java) {
            store.resolveSync("test-account", review, SyncChoices(acceptRemovals = true), 2000)
        }
        assertEquals(baseline, store.backup("test-account", 1))
    }

    @Test fun failedMergeRollsBackFieldUpdatesAndAllPersonalData() {
        store.save("test-account", download(), 1000)
        store.edit(semester, listOf(course.copy(notes = "带电脑")), course)
        val extra = manual()
        store.edit(semester, extra)
        val before = store.backup("test-account", 1)
        val overlap = extra.first().copy(lessonId = "other", manual = false, localId = null, notes = "")
        val incoming = download(listOf(course.copy(rooms = listOf("变更")), overlap))
        assertThrows(SchoolFailure::class.java) { store.save("test-account", incoming, 2000) }
        assertEquals(before, store.backup("test-account", 1))
    }

    @Test fun differentAccountCannotPreviewOrImportItsOwnBackupOverExistingData() {
        store.checkOwner("test-account")
        store.save("test-account", download(), 1000)
        store.edit(semester, manual())
        val before = store.backup("test-account", 1)
        val staging = Room.inMemoryDatabaseBuilder(context, TimetableDatabase::class.java).build()
        try {
            val other = LocalTimetableStore(staging.timetable())
            other.save("other", download(), 2000)
            val foreign = other.backup("other")
            assertThrows(TimetableOwnerMismatch::class.java) { store.checkOwner("other") }
            assertThrows(TimetableOwnerMismatch::class.java) { store.previewSync("other", download()) }
            assertThrows(TimetableOwnerMismatch::class.java) { store.restore("other", foreign) }
            assertEquals(before, store.backup("test-account", 1))
        } finally { staging.close() }
    }

    @Test fun deletedSchoolOccurrenceStaysDeletedOnSync() {
        store.save("test-account", download(), 1000)
        store.edit(semester, emptyList(), course, delete = true)
        assertTrue(store.load()!!.effectiveCourses.isEmpty())
        store.save("test-account", download(), 2000)
        assertTrue(store.load()!!.effectiveCourses.isEmpty())
    }

    @Test fun migrationFromVersionOnePreservesSchoolDataAndAllowsLocalEdits() {
        val name = "migration-test-${UUID.randomUUID()}.db"
        val path = context.getDatabasePath(name)
        path.parentFile!!.mkdirs()
        try {
            android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(path, null).use { old ->
                old.execSQL("CREATE TABLE IF NOT EXISTS `school_snapshot` (`id` INTEGER NOT NULL, `ownerKey` TEXT NOT NULL, `businessId` TEXT NOT NULL, `businessName` TEXT NOT NULL, `semesterId` TEXT NOT NULL, `semesterLabel` TEXT NOT NULL, `startDate` TEXT NOT NULL, `endDate` TEXT NOT NULL, `weekStart` INTEGER NOT NULL, `weekCount` INTEGER NOT NULL, `occurrenceCount` INTEGER NOT NULL, `successfulAt` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                old.execSQL("CREATE TABLE IF NOT EXISTS `school_courses` (`lessonId` TEXT NOT NULL, `date` TEXT NOT NULL, `startMinute` INTEGER NOT NULL, `endMinute` INTEGER NOT NULL, `name` TEXT NOT NULL, `teachersJson` TEXT NOT NULL, `roomsJson` TEXT NOT NULL, PRIMARY KEY(`lessonId`, `date`, `startMinute`, `endMinute`))")
                old.execSQL("INSERT INTO school_snapshot VALUES (1, 'owner', 'test', '测试业务', 'test', '测试学期', '2026-08-31', '2027-01-17', 1, 20, 1, 1234)")
                old.execSQL("INSERT INTO school_courses VALUES ('test', '2026-08-31', 480, 540, '测试课', '[\"测试教师甲\",\"测试教师乙\"]', '[]')")
                old.version = 1
            }
            val migrated = Room.databaseBuilder(context, TimetableDatabase::class.java, name)
                .addMigrations(TimetableDatabase.MIGRATION_1_2, TimetableDatabase.MIGRATION_2_3).build()
            try {
                val local = LocalTimetableStore(migrated.timetable())
                assertEquals(listOf(course), local.load()!!.effectiveCourses)
                assertEquals(1234L, local.load()!!.successfulAt)
                local.edit(semester, manual())
                assertEquals(3, local.load()!!.effectiveCourses.size)
            } finally { migrated.close() }
        } finally { context.deleteDatabase(name) }
    }
    @Test fun newSemesterPreservesOldCoursesManualNotesAndDeletes() {
        store.save("test-account", download(), 1000)
        store.edit(semester, manual())
        store.edit(semester, emptyList(), course, delete = true)
        val old = store.load()!!
        val next = semester.copy(id = "next", start = semester.start.plusYears(1), end = semester.end.plusYears(1))
        val nextCourse = course.copy(date = next.start)
        val nextDownload = SemesterDownload(download().business, next, listOf(nextCourse), (1..next.weekCount).toSet())
        store.save("test-account", nextDownload, 2000)
        assertEquals("next", store.load()!!.download.semester.id)
        assertEquals(old, store.load(semesterKey("test", "test")))
        assertEquals(2, store.semesters().size)
        assertEquals(manual().map { it.date }, store.load(semesterKey("test", "test"))!!.effectiveCourses.map { it.date })
        assertTrue(store.load(semesterKey("test", "test"))!!.effectiveCourses.all { it.notes == "带电脑" })
    }

    @Test fun importingHistoryDoesNotChangeCurrentOrCurrentSyncTime() {
        store.save("test-account", download(), 1000)
        val current = store.load()
        val old = semester.copy(id = "history", start = semester.start.minusYears(1), end = semester.end.minusYears(1))
        val data = SemesterDownload(download().business, old, listOf(course.copy(date = old.start)), (1..old.weekCount).toSet())
        store.save("test-account", data, 2000, current = false)
        assertEquals(current, store.load())
        assertEquals(semesterKey("test", "test"), store.currentKey())
        assertEquals("history", store.load(semesterKey("test", "history"))!!.download.semester.id)
        assertThrows(SchoolFailure::class.java) { store.save("test-account", data.copy(completedWeeks = emptySet()), 3000, current = false) }
        assertEquals(2000L, store.load(semesterKey("test", "history"))!!.successfulAt)
        assertEquals(current, store.load())
    }

    @Test fun migrationFromVersionTwoPreservesPersonalChanges() {
        val name = "migration-test-${UUID.randomUUID()}.db"
        val path = context.getDatabasePath(name)
        path.parentFile!!.mkdirs()
        try {
            android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(path, null).use { old ->
                old.execSQL("CREATE TABLE IF NOT EXISTS `school_snapshot` (`id` INTEGER NOT NULL, `ownerKey` TEXT NOT NULL, `businessId` TEXT NOT NULL, `businessName` TEXT NOT NULL, `semesterId` TEXT NOT NULL, `semesterLabel` TEXT NOT NULL, `startDate` TEXT NOT NULL, `endDate` TEXT NOT NULL, `weekStart` INTEGER NOT NULL, `weekCount` INTEGER NOT NULL, `occurrenceCount` INTEGER NOT NULL, `successfulAt` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                old.execSQL("CREATE TABLE IF NOT EXISTS `school_courses` (`lessonId` TEXT NOT NULL, `date` TEXT NOT NULL, `startMinute` INTEGER NOT NULL, `endMinute` INTEGER NOT NULL, `name` TEXT NOT NULL, `teachersJson` TEXT NOT NULL, `roomsJson` TEXT NOT NULL, PRIMARY KEY(`lessonId`, `date`, `startMinute`, `endMinute`))")
                old.execSQL("INSERT INTO school_snapshot VALUES (1, 'owner', 'test', '测试业务', 'test', '测试学期', '2026-08-31', '2027-01-17', 1, 20, 1, 1234)")
                old.execSQL("INSERT INTO school_courses VALUES ('test', '2026-08-31', 480, 540, '测试课', '[\"测试教师甲\",\"测试教师乙\"]', '[]')")
                old.execSQL("CREATE TABLE local_changes (id TEXT NOT NULL PRIMARY KEY, scope TEXT NOT NULL, originalKey TEXT, deleted INTEGER NOT NULL, payload TEXT NOT NULL)")
                old.execSQL("INSERT INTO local_changes VALUES (?, ?, NULL, 0, ?)", arrayOf("manual-v2", "[\"owner\",\"test\",\"test\"]", """{"lesson":"manual","name":"原有实验课","date":"2026-09-01","start":"10:00","end":"11:00","notes":"原有备注","teachers":["老师"],"rooms":[]}"""))
                old.version = 2
            }
            val migrated = Room.databaseBuilder(context, TimetableDatabase::class.java, name)
                .addMigrations(TimetableDatabase.MIGRATION_1_2, TimetableDatabase.MIGRATION_2_3).build()
            try {
                val local = LocalTimetableStore(migrated.timetable())
                assertTrue(local.load()!!.effectiveCourses.contains(course))
                assertEquals("原有备注", local.load()!!.effectiveCourses.single { it.localId == "manual-v2" }.notes)
                assertEquals(1234L, local.load()!!.successfulAt)
                local.edit(semester, manual())
                assertEquals(4, local.load()!!.effectiveCourses.size)
            } finally { migrated.close() }
        } finally { context.deleteDatabase(name) }
    }
    @Test fun previouslySavedUpcomingSemesterCanBecomeCurrentWithoutLosingEitherSemester() {
        store.save("test-account", download(), 1000)
        store.edit(semester, manual())
        val original = store.load()
        val next = semester.copy(id = "upcoming", start = semester.start.plusYears(1), end = semester.end.plusYears(1))
        val data = SemesterDownload(download().business, next, listOf(course.copy(date = next.start)), (1..next.weekCount).toSet())
        val upcoming = store.save("test-account", data, 2000, current = false)
        assertEquals(original, store.load())
        assertEquals(upcoming, store.recognizeCurrent(semesterKey("test", "upcoming")))
        assertEquals(upcoming, store.load())
        assertEquals(original, store.load(semesterKey("test", "test")))
        assertNull(store.recognizeCurrent("not-downloaded"))
        assertEquals(upcoming, store.load())
        store.edit(next, listOf(course.copy(date = next.start, notes = "新学期备注")), upcoming.effectiveCourses.single())
        assertEquals("新学期备注", store.load()!!.effectiveCourses.single().notes)
        assertEquals(original, store.load(semesterKey("test", "test")))
    }

}
