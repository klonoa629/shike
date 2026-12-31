package cn.aust.mytimetable.school

import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

data class SemesterDownload(
    val business: BusinessType,
    val semester: Semester,
    val courses: List<SchoolCourse>,
    val completedWeeks: Set<Int>,
) {
    fun validate() {
        if (completedWeeks != (1..semester.weekCount).toSet()) {
            throw SchoolFailure("未能获取完整学期，原有课表已保留，请重新同步。")
        }
        CourseRules.validate(courses, DateRange(semester.start, semester.end))
    }

    companion object {
        // 先收取已完成的周次，慢请求只占用自己的通道，最多同时读取两周。
        fun collectConcurrent(
            business: BusinessType,
            semester: Semester,
            fetch: (Int) -> WeekPreview,
            checkActive: () -> Unit = {},
            progress: (Int, Int) -> Unit = { _, _ -> },
        ): SemesterDownload {
            val readers = minOf(2, semester.weekCount)
            val pool = Executors.newFixedThreadPool(readers)
            val ready = ExecutorCompletionService<WeekPreview>(pool)
            val pending = mutableMapOf<Future<WeekPreview>, Int>()
            val courses = mutableListOf<SchoolCourse>()
            val completed = mutableSetOf<Int>()
            fun submit(number: Int) {
                checkActive()
                val task = ready.submit {
                    checkActive()
                    fetch(number).also { checkActive() }
                }
                pending[task] = number
            }
            try {
                for (number in 1..readers) submit(number)
                var next = readers + 1
                while (pending.isNotEmpty()) {
                    checkActive()
                    // 连接等待期间也响应退出登录和系统取消。
                    val task = ready.poll(250, TimeUnit.MILLISECONDS) ?: continue
                    val number = pending.remove(task)!!
                    val response = try { task.get() }
                    catch (e: ExecutionException) { throw (e.cause ?: e) }
                    checkActive()
                    validateWeek(response, business, semester, number)
                    courses.addAll(response.courses)
                    completed.add(number)
                    progress(completed.size, semester.weekCount)
                    if (next <= semester.weekCount) submit(next++)
                }
                checkActive()
                return finish(business, semester, courses, completed)
            } finally {
                pending.keys.forEach { it.cancel(true) }
                pool.shutdownNow()
            }
        }

        fun collect(
            business: BusinessType,
            semester: Semester,
            fetch: (Int) -> WeekPreview,
            checkActive: () -> Unit = {},
            progress: (Int, Int) -> Unit = { _, _ -> },
        ): SemesterDownload {
            val courses = mutableListOf<SchoolCourse>()
            val completed = mutableSetOf<Int>()
            for (week in 1..semester.weekCount) {
                checkActive()
                progress(week, semester.weekCount)
                val response = fetch(week)
                checkActive()
                validateWeek(response, business, semester, week)
                courses.addAll(response.courses)
                completed.add(week)
            }
            return finish(business, semester, courses, completed)
        }

        private fun validateWeek(response: WeekPreview, business: BusinessType, semester: Semester, week: Int) {
            if (response.business != business || response.semester != semester || response.week != week) {
                throw SchoolFailure("学校返回的课表与所选学期或周次不一致，请重新同步。")
            }
            CourseRules.validate(response.courses, semester.range(week))
        }

        private fun finish(business: BusinessType, semester: Semester, courses: MutableList<SchoolCourse>,
            completed: Set<Int>): SemesterDownload {
            courses.sortWith(compareBy({ it.date }, { it.start }))
            return SemesterDownload(business, semester, courses, completed).also { it.validate() }
        }
    }
}

/** One linearization point for logout and persistence; never hold the lock across network requests. */
class SessionEpoch {
    @Volatile private var value = 0L
    fun current(): Long = value
    @Synchronized fun invalidate(): Long = ++value
    fun check(ticket: Long) {
        if (ticket != value) throw SchoolFailure("操作已取消。")
    }
    @Synchronized fun <T> commit(ticket: Long, action: () -> T): T {
        check(ticket)
        return action()
    }
}
