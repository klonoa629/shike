package cn.aust.mytimetable.data

import cn.aust.mytimetable.school.*
import com.google.gson.JsonObject
import com.google.gson.JsonArray
import com.google.gson.JsonParser
import java.security.MessageDigest
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime

data class StoredSemester(val download: SemesterDownload, val successfulAt: Long, val effectiveCourses: List<SchoolCourse> = download.courses) {
    // 每次编辑或同步都会生成新的课表，周索引随这份课表一起失效。
    private val weeks by lazy {
        val term = download.semester
        val byWeek = effectiveCourses.groupBy { term.weekAt(it.date) }
        List(term.weekCount) { index ->
            WeekPreview(download.business, term, index + 1, byWeek[index + 1].orEmpty())
        }
    }

    fun week(number: Int): WeekPreview {
        require(number in 1..download.semester.weekCount)
        return weeks[number - 1]
    }
}

class LocalTimetableStore(private val dao: TimetableDao) {
    fun checkOwner(account: String) {
        verifiedOwner(account, dao.snapshots())
    }

    private fun verifiedOwner(account: String, rows: List<SnapshotRow>): String {
        val owner = ownerKey(account)
        if (account.isBlank() || rows.any { it.ownerKey != owner }) throw TimetableOwnerMismatch()
        return owner
    }

    fun backup(account: String, now: Long = System.currentTimeMillis()): TimetableBackup {
        var result: TimetableBackup? = null
        dao.atomic {
            val rows = dao.snapshots()
            if (rows.isEmpty()) throw SchoolFailure("还没有可备份的课表，请先同步学期。")
            verifiedOwner(account, rows)
            result = TimetableBackup(now, requireNotNull(dao.currentKey()), rows,
                rows.flatMap { dao.courses(it.id) }, dao.allChanges())
        }
        return result!!
    }

    // Used both on an isolated in-memory database for preview and on the real database after confirmation.
    // Validation and replacement form one transaction; any malformed row rolls everything back.
    fun restore(account: String, backup: TimetableBackup): BackupSummary {
        var summary: BackupSummary? = null
        try {
            dao.atomic {
                val owner = verifiedOwner(account, dao.snapshots())
                val rows = backup.snapshots
                require(rows.size in 1..100 && backup.createdAt > 0)
                if (rows.any { it.ownerKey != owner })
                    throw SchoolFailure("这份备份不属于当前账号，请登录导出备份时使用的账号。")
                val ids = rows.map { it.id }.toSet()
                require(ids.size == rows.size && backup.currentKey in ids)
                require(rows.all { it.id == semesterKey(it.businessId, it.semesterId) &&
                    it.businessId.isNotBlank() && it.semesterId.isNotBlank() && it.semesterLabel.isNotBlank() && it.successfulAt > 0 })
                require(backup.courses.all { it.snapshotId in ids && it.lessonId.isNotBlank() })
                val scopes = rows.associateBy { scope(it) }
                require(backup.changes.map { it.id }.toSet().size == backup.changes.size)
                backup.changes.forEach { change ->
                    require(change.id.isNotBlank() && change.scope in scopes)
                    require(!change.deleted || change.originalKey != null)
                    val row = scopes.getValue(change.scope)
                    CourseRules.validate(listOf(unpack(change)), DateRange(LocalDate.parse(row.startDate), LocalDate.parse(row.endDate)))
                }
                backup.changes.groupBy { it.scope }.values.forEach { changes ->
                    val originals = changes.mapNotNull { it.originalKey }
                    require(originals.distinct().size == originals.size)
                }
                dao.clearChanges(); dao.clearCourses(); dao.clearSnapshots(); dao.clearMeta()
                rows.forEach { dao.writeSnapshot(it) }
                dao.insertCourses(backup.courses)
                dao.putChanges(backup.changes)
                dao.writeCurrent(TimetableMeta(currentKey = backup.currentKey))
                val count = rows.sumOf { load(it.id)!!.effectiveCourses.size }
                summary = BackupSummary(backup.createdAt, rows.map { it.semesterLabel }, count)
            }
        } catch (e: SchoolFailure) { throw e }
        catch (_: Exception) { throw SchoolFailure("备份数据不完整或格式有误，原有课表已保留。") }
        return summary!!
    }

    fun save(account: String, download: SemesterDownload, successfulAt: Long, current: Boolean = true): StoredSemester {
        download.validate()
        var result: StoredSemester? = null
        dao.atomic {
            val prepared = prepare(account, download)
            // 在首次写入前拦截，前台可直接展示核对内容，后台则保留原课表。
            prepared.review?.let { throw SyncReviewRequired(it) }
            if (prepared.updates.isNotEmpty()) dao.putChanges(prepared.updates)
            result = writeSnapshot(prepared.owner, download, successfulAt, current)
        }
        return result!!
    }

    private fun writeSnapshot(owner: String, download: SemesterDownload, successfulAt: Long, current: Boolean): StoredSemester {
        require(successfulAt > 0)
        val semester = download.semester
        val row = SnapshotRow(id = semesterKey(download.business.id, semester.id), ownerKey = owner, businessId = download.business.id,
            businessName = download.business.name, semesterId = semester.id, semesterLabel = semester.label,
            startDate = semester.start.toString(), endDate = semester.end.toString(), weekStart = semester.weekStart.value,
            weekCount = semester.weekCount, occurrenceCount = download.courses.size, successfulAt = successfulAt)
        val courses = download.courses.map {
            CourseRow(it.lessonId, it.date.toString(), it.start.toSecondOfDay() / 60, it.end.toSecondOfDay() / 60,
                it.name, encode(it.teachers), encode(it.rooms), row.id)
        }
        val effective = merge(download, dao.changes(scope(row)))
        dao.replace(row, courses, current)
        return StoredSemester(download, successfulAt, effective)
    }

    fun load(key: String? = null): StoredSemester? {
        val (row, courses) = dao.readSnapshot(key) ?: return null
        val data = decodeDownload(row, courses)
        return StoredSemester(data, row.successfulAt, merge(data, dao.changes(scope(row))))
    }

    private fun decodeDownload(row: SnapshotRow, courses: List<CourseRow>): SemesterDownload {
        val semester = Semester(row.semesterId, row.semesterLabel, LocalDate.parse(row.startDate),
            LocalDate.parse(row.endDate), DayOfWeek.of(row.weekStart))
        check(row.weekCount == semester.weekCount && row.occurrenceCount == courses.size)
        val data = SemesterDownload(BusinessType(row.businessId, row.businessName), semester,
            courses.map { SchoolCourse(it.lessonId, it.name, LocalDate.parse(it.date),
                LocalTime.ofSecondOfDay(it.startMinute * 60L), LocalTime.ofSecondOfDay(it.endMinute * 60L),
                decode(it.teachersJson), decode(it.roomsJson)) }, (1..semester.weekCount).toSet())
        data.validate()
        return data
    }

    fun currentKey(): String? = dao.currentKey()
    // Only call after the school identifies this saved semester as current.
    fun recognizeCurrent(key: String): StoredSemester? {
        var result: StoredSemester? = null
        dao.atomic {
            result = load(key)
            if (result != null) dao.writeCurrent(TimetableMeta(currentKey = key))
        }
        return result
    }
    fun semesters(): List<SemesterChoice> = dao.snapshots().map { row ->
        SemesterChoice(BusinessType(row.businessId, row.businessName),
            Semester(row.semesterId, row.semesterLabel, LocalDate.parse(row.startDate), LocalDate.parse(row.endDate), DayOfWeek.of(row.weekStart)), true)
    }

    // All callers use one process-owned worker; transaction also protects validation + writes.
    fun edit(expected: Semester, additions: List<SchoolCourse>, original: SchoolCourse? = null,
        delete: Boolean = false): StoredSemester {
        var result: StoredSemester? = null
        dao.atomic {
            val before = load() ?: throw SchoolFailure("请先同步学期。")
            if (before.download.semester != expected) throw SchoolFailure("学期已变化，请重新打开编辑页。")
            val row = dao.snapshot()!!
            val scope = scope(row)
            if (original != null && original !in before.effectiveCourses) throw SchoolFailure("这次课程已变化，请重新打开。")
            if (original == null && (delete || additions.isEmpty())) throw SchoolFailure("请添加上课安排。")
            if (original != null && !delete && additions.size != 1) throw SchoolFailure("只能修改这一次上课。")
            if (delete) {
                if (original!!.manual) dao.removeChange(original.localId!!)
                else {
                    val id = original.localId ?: java.util.UUID.randomUUID().toString()
                    val key = original.localId?.let { dao.changes(scope).single { r -> r.id == it }.originalKey } ?: key(original)
                    dao.putChanges(listOf(LocalChangeRow(id, scope, key, true, payload(original))))
                }
            } else {
                val changes = additions.map { course ->
                    val id = original?.localId ?: course.localId ?: java.util.UUID.randomUUID().toString()
                    val originalKey = if (original == null || original.manual) null else
                        original.localId?.let { dao.changes(scope).single { r -> r.id == it }.originalKey } ?: key(original)
                    val updated = course.copy(localId = id, manual = original?.manual ?: true,
                        lessonId = original?.lessonId ?: course.lessonId)
                    LocalChangeRow(id, scope, originalKey, false, payload(updated))
                }
                dao.putChanges(changes)
            }
            // Any invalid merged schedule throws and rolls the entire batch back.
            result = load()
        }
        return result!!
    }

    fun previewSync(account: String, download: SemesterDownload): SyncReview? {
        download.validate()
        var review: SyncReview? = null
        dao.atomic { review = prepare(account, download).review }
        return review
    }

    private class PreparedSync(val owner: String, val updates: List<LocalChangeRow> = emptyList(),
        val review: SyncReview? = null)

    private fun prepare(account: String, download: SemesterDownload): PreparedSync {
        val snapshots = dao.snapshots()
        val owner = verifiedOwner(account, snapshots)
        val id = semesterKey(download.business.id, download.semester.id)
        val row = snapshots.singleOrNull { it.id == id } ?: return PreparedSync(owner)
        val courses = dao.courses(id)
        val previous = decodeDownload(row, courses)
        val changes = dao.changes(scope(row)).sortedBy { it.id }
        if (changes.isNotEmpty()) merge(previous, changes)
        val edits = changes.filter { it.originalKey != null }
            .associate { it.originalKey!! to SyncLocal(it.id, unpack(it), it.deleted) }
        // 只有手动添加的课时，无需为两个学期快照中的每个课次生成匹配键。
        val plan = if (edits.isEmpty()) {
            SyncPlan(warning = removalWarning(previous.courses, download.courses))
        } else {
            planSync(previous.courses.associateBy(::key), download.courses.associateBy(::key), edits)
        }
        val review = if (plan.needsReview) {
            val baseline = SyncBaseline(dao.currentKey(), snapshots, courses, changes)
            SyncReview(download, baseline, plan.conflicts, plan.warning)
        } else null
        val updates = if (plan.updates.isEmpty()) emptyList() else {
            val byId = changes.associateBy { it.id }
            plan.updates.map { byId.getValue(it.id).copy(payload = payload(it.course)) }
        }
        return PreparedSync(owner, updates, review)
    }

    fun resolveSync(account: String, review: SyncReview, choices: SyncChoices, now: Long): StoredSemester {
        var result: StoredSemester? = null
        dao.atomic {
            val download = review.download
            download.validate()
            val prepared = prepare(account, download)
            if (prepared.review != review)
                throw SchoolFailure("课表已发生变化，请取消后重新同步。原有安排已保留。")
            if (!choices.ready(review)) throw SchoolFailure("请先核对减少的课程和备注去向。")
            require(choices.useSchool.all { id -> review.conflicts.any { it.id == id } })
            val row = review.baseline.snapshots.single { it.id == semesterKey(download.business.id, download.semester.id) }
            if (prepared.updates.isNotEmpty()) dao.putChanges(prepared.updates)
            val changes = review.baseline.changes.associateBy { it.id }
            for (conflict in review.conflicts) {
                resolveConflict(scope(row), conflict, choices, changes)
            }
            result = writeSnapshot(prepared.owner, download, now, current = true)
        }
        return result!!
    }

    private fun resolveConflict(scope: String, conflict: SyncConflict, choices: SyncChoices,
        changes: Map<String, LocalChangeRow>) {
        val adopt = conflict.id in choices.useSchool
        if (adopt) {
            val selected = conflict.acceptingSchool(choices.noteTargets)
            conflict.local.forEach { dao.removeChange(it.id) }
            dao.putChanges(selected.mapIndexedNotNull { index, course ->
                val id = course.localId ?: return@mapIndexedNotNull null
                val original = conflict.school[index]
                if (course.copy(localId = null) == original) null
                else LocalChangeRow(id, scope, key(original), false, payload(course))
            })
        } else if (conflict.kind == ConflictKind.DETAILS) {
            val local = conflict.local.single()
            dao.putChanges(listOf(changes.getValue(local.id).copy(payload = payload(local.course))))
        } else {
            for (local in conflict.local) {
                if (local.deleted) dao.removeChange(local.id)
                else dao.putChanges(listOf(changes.getValue(local.id).copy(originalKey = null)))
            }
            dao.putChanges(conflict.school.map { course ->
                LocalChangeRow(java.util.UUID.randomUUID().toString(), scope, key(course), true, payload(course))
            })
        }
    }

    private fun scope(row: SnapshotRow) = encode(listOf(row.ownerKey, row.businessId, row.semesterId))
    private fun key(c: SchoolCourse) = encode(listOf(c.lessonId, c.date.toString(), c.start.toString(), c.end.toString()))
    private fun merge(data: SemesterDownload, changes: List<LocalChangeRow>): List<SchoolCourse> {
        if (changes.isEmpty()) return data.courses.sortedWith(compareBy({ it.date }, { it.start }))
        val replaced = changes.mapNotNullTo(mutableSetOf()) { it.originalKey }
        val remaining = if (replaced.isEmpty()) data.courses else data.courses.filterNot { replaced.remove(key(it)) }
        if (replaced.isNotEmpty()) {
            throw SchoolFailure("学校调整了你编辑过的课程，本次同步未覆盖本地安排。请核对学校的调课信息，本地修改已保留。")
        }
        val effective = remaining + changes.filterNot { it.deleted }.map { unpack(it) }
        CourseRules.validate(effective, DateRange(data.semester.start, data.semester.end))
        return effective.sortedWith(compareBy({ it.date }, { it.start }))
    }

    private fun payload(c: SchoolCourse) = JsonObject().apply {
        addProperty("lesson", c.lessonId); addProperty("name", c.name); addProperty("date", c.date.toString())
        addProperty("start", c.start.toString()); addProperty("end", c.end.toString()); addProperty("notes", c.notes)
        add("teachers", JsonParser.parseString(encode(c.teachers))); add("rooms", JsonParser.parseString(encode(c.rooms)))
    }.toString()
    private fun unpack(row: LocalChangeRow): SchoolCourse {
        val j = JsonParser.parseString(row.payload).asJsonObject
        return SchoolCourse(j["lesson"].asString, j["name"].asString, LocalDate.parse(j["date"].asString),
            LocalTime.parse(j["start"].asString), LocalTime.parse(j["end"].asString),
            j["teachers"].asJsonArray.map { it.asString }, j["rooms"].asJsonArray.map { it.asString },
            row.id, j["notes"].asString, row.originalKey == null)
    }

    private fun encode(values: List<String>) = JsonArray().apply { values.forEach { add(it) } }.toString()
    private fun decode(value: String) = JsonParser.parseString(value).asJsonArray.map { it.asString }
    private fun ownerKey(account: String) = MessageDigest.getInstance("SHA-256")
        .digest(account.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
}
