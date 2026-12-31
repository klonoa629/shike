package cn.aust.mytimetable

import cn.aust.mytimetable.school.SchoolCourse

internal data class CourseColor(val light: Long, val dark: Long)

// 前几组优先拉开色相，切换主题时保留同一色系。
internal val coursePalette = listOf(
    CourseColor(0xFF91C4FF, 0xFF174E8C),
    CourseColor(0xFFFFD18D, 0xFF684002),
    CourseColor(0xFFC9A6FF, 0xFF603496),
    CourseColor(0xFF77E6BA, 0xFF126652),
    CourseColor(0xFFFF9EAA, 0xFF902342),
    CourseColor(0xFFACE8FA, 0xFF1A485A),
    CourseColor(0xFFF8B0E9, 0xFF772668),
    CourseColor(0xFFC8EA7A, 0xFF4D6312),
    CourseColor(0xFFFFA673, 0xFF943D11),
    CourseColor(0xFF9CA6F9, 0xFF303184),
    CourseColor(0xFF65D2D9, 0xFF006775),
    CourseColor(0xFFFFED87, 0xFF72600C),
    CourseColor(0xFFD9AD94, 0xFF633D33),
    CourseColor(0xFF9CDA8A, 0xFF1F4A21),
    CourseColor(0xFFE3C9FD, 0xFF55345D),
    CourseColor(0xFFB7C6D4, 0xFF485A77),
)

internal fun courseColorIndices(
    courses: List<SchoolCourse>,
    saved: Map<String, *>,
): Map<String, Int> {
    val counts = courses.groupingBy { it.name.trim() }.eachCount()
    val assigned = mutableMapOf<String, Int>()
    val usage = IntArray(coursePalette.size)
    val previousUsage = IntArray(coursePalette.size)
    for (index in saved.values) {
        if (index is Int && index in coursePalette.indices) previousUsage[index]++
    }
    // 先保留已有配色，避免补课、调课或同步改变其他课程的颜色。
    for (name in counts.keys) {
        val index = saved[name] as? Int ?: continue
        if (index in coursePalette.indices) {
            assigned[name] = index
            usage[index]++
        }
    }
    val newNames = counts.keys.filterNot { it in assigned }
        .sortedWith(compareByDescending<String> { counts.getValue(it) }.thenBy { it })
    for (name in newNames) {
        // 本学期用量相同时，优先留出其他学期和暂时移除的课程用过的颜色。
        val index = usage.indices.minWith(compareBy<Int> { usage[it] }.thenBy { previousUsage[it] })
        assigned[name] = index
        usage[index]++
    }
    return assigned
}
