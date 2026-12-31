package cn.aust.mytimetable.data

import cn.aust.mytimetable.school.SchoolCourse
import cn.aust.mytimetable.school.SchoolFailure
import cn.aust.mytimetable.school.SemesterDownload

data class SyncLocal(val id: String, val course: SchoolCourse, val deleted: Boolean)

enum class ConflictKind { DETAILS, MOVED, GROUP }

data class SyncConflict(
    val kind: ConflictKind,
    val local: List<SyncLocal>,
    val school: List<SchoolCourse>,
    val merged: SchoolCourse? = null,
) {
    val id: String get() = local.first().id
    val notesToPlace: List<SyncLocal> = if (kind == ConflictKind.GROUP)
        local.filter { !it.deleted && it.course.notes.isNotBlank() } else emptyList()

    fun acceptingSchool(targets: Map<String, Int>): List<SchoolCourse> {
        if (merged != null) return listOf(merged)
        if (notesToPlace.isEmpty()) return school
        val notes = notesToPlace.groupBy { item ->
            targets[item.id]?.takeIf { it in school.indices }
                ?: throw SchoolFailure("请选择每条备注对应的新课次。")
        }
        return school.mapIndexed { index, course ->
            val sources = notes[index] ?: return@mapIndexed course
            course.copy(localId = sources.first().id, notes = sources.joinToString("\n") { it.course.notes })
        }
    }
}

data class RemovalWarning(val before: Int, val after: Int, val removed: Map<String, Int>) {
    val count: Int get() = removed.values.sum()
}

// 保留所有学期的归属和版本信息，只对本次同步的课次与个人修改做逐条核对。
data class SyncBaseline(
    val currentKey: String?,
    val snapshots: List<SnapshotRow>,
    val courses: List<CourseRow>,
    val changes: List<LocalChangeRow>,
)

data class SyncReview(
    val download: SemesterDownload,
    val baseline: SyncBaseline,
    val conflicts: List<SyncConflict>,
    val warning: RemovalWarning?,
)

data class SyncChoices(
    val useSchool: Set<String> = emptySet(),
    val noteTargets: Map<String, Int> = emptyMap(),
    val acceptRemovals: Boolean = false,
) {
    fun ready(review: SyncReview): Boolean =
        (review.warning == null || acceptRemovals) && review.conflicts.all { conflict ->
            conflict.id !in useSchool || conflict.notesToPlace.all { noteTargets[it.id] in conflict.school.indices }
        }
}

class SyncReviewRequired(val review: SyncReview) : SchoolFailure("教务课表有变动，原课表已保留。请点同步核对。")
class TimetableOwnerMismatch : SchoolFailure("本机已保存其他账号的课表，请使用原学号登录。")

internal data class SyncPlan(
    val updates: List<SyncLocal> = emptyList(),
    val conflicts: List<SyncConflict> = emptyList(),
    val warning: RemovalWarning? = null,
) {
    val needsReview: Boolean get() = conflicts.isNotEmpty() || warning != null
}

// 同一教学任务的课次只换了日期时，按次数比较可避免把调课误判为大批删课。
internal fun removalWarning(old: Collection<SchoolCourse>, fresh: Collection<SchoolCourse>): RemovalWarning? {
    if (old.isEmpty()) return null
    val counts = fresh.groupingBy { it.lessonId }.eachCount()
    val removed = mutableMapOf<String, Int>()
    for ((lesson, courses) in old.groupBy { it.lessonId }) {
        val lost = courses.size - (counts[lesson] ?: 0)
        if (lost > 0) {
            val name = courses.first().name
            removed[name] = (removed[name] ?: 0) + lost
        }
    }
    val count = removed.values.sum()
    return if (fresh.isEmpty() || count >= 10 || (count >= 3 && count * 4 >= old.size))
        RemovalWarning(old.size, fresh.size, removed) else null
}

// 旧版保存了整节课。对比上次教务原值，才能区分个人改动和当时一并保存的教室、教师。
private fun mergeFields(old: SchoolCourse, mine: SchoolCourse, fresh: SchoolCourse, preferSchool: Boolean): SchoolCourse {
    fun <T> choose(base: T, local: T, incoming: T): T =
        if (local == base || preferSchool && incoming != base) incoming else local
    return mine.copy(
        name = choose(old.name, mine.name, fresh.name),
        teachers = choose(old.teachers, mine.teachers, fresh.teachers),
        rooms = choose(old.rooms, mine.rooms, fresh.rooms),
    )
}

internal fun planSync(
    old: Map<String, SchoolCourse>,
    fresh: Map<String, SchoolCourse>,
    edits: Map<String, SyncLocal>,
): SyncPlan {
    val updates = mutableListOf<SyncLocal>()
    val conflicts = mutableListOf<SyncConflict>()
    val missing = mutableMapOf<String, MutableList<SyncLocal>>()
    for ((key, edit) in edits) {
        val base = old.getValue(key)
        val incoming = fresh[key]
        if (incoming == null) {
            missing.getOrPut(base.lessonId) { mutableListOf() }.add(edit)
        } else if (!edit.deleted) {
            val mine = mergeFields(base, edit.course, incoming, preferSchool = false)
            val theirs = mergeFields(base, edit.course, incoming, preferSchool = true)
            if (mine != theirs) {
                conflicts.add(SyncConflict(ConflictKind.DETAILS, listOf(edit.copy(course = mine)), listOf(incoming), theirs))
            } else if (mine != edit.course) {
                updates.add(edit.copy(course = mine))
            }
        }
    }
    if (missing.isNotEmpty()) {
        val removed = old.filterKeys { it !in fresh }.values.groupBy { it.lessonId }
        val added = fresh.filterKeys { it !in old }.values.groupBy { it.lessonId }
        for ((lesson, local) in missing) {
            val candidates = added[lesson].orEmpty()
            val previous = removed.getValue(lesson)
            // 未编辑过的课次也可能同时移动，仅凭编辑条数无法判断一一对应。
            if (previous.size == 1 && candidates.size == 1) {
                val edit = local.single()
                val target = candidates.single()
                val adopted = if (edit.deleted) target else {
                    mergeFields(previous.single(), edit.course, target, preferSchool = true)
                        .copy(date = target.date, start = target.start, end = target.end)
                }
                conflicts.add(SyncConflict(ConflictKind.MOVED, local, candidates, adopted))
            } else {
                conflicts.add(SyncConflict(ConflictKind.GROUP, local, candidates))
            }
        }
    }
    return SyncPlan(updates, conflicts, removalWarning(old.values, fresh.values))
}
