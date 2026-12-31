package cn.aust.mytimetable

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import cn.aust.mytimetable.data.ConflictKind
import cn.aust.mytimetable.data.RemovalWarning
import cn.aust.mytimetable.data.SyncChoices
import cn.aust.mytimetable.data.SyncConflict
import cn.aust.mytimetable.data.SyncReview
import cn.aust.mytimetable.school.SchoolCourse

@Composable
internal fun SyncReviewPage(review: SyncReview, busy: Boolean, cancel: () -> Unit, confirm: (SyncChoices) -> Unit) {
    var choices by remember(review) { mutableStateOf(SyncChoices()) }
    BackHandler { if (!busy) cancel() }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth().height(52.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                HeaderButton("取消", enabled = !busy, onClick = cancel)
                Text("核对课表变动", style = MaterialTheme.typography.titleMedium)
                HeaderButton(if (busy) "稍候" else "确认", enabled = !busy && choices.ready(review)) { confirm(choices) }
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                review.warning?.let { warning ->
                    RemovalCard(warning, choices.acceptRemovals, !busy) {
                        choices = choices.copy(acceptRemovals = it)
                    }
                }
                review.conflicts.forEach { conflict ->
                    ConflictCard(conflict, choices, !busy) { choices = it }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun RemovalCard(warning: RemovalWarning, checked: Boolean, enabled: Boolean, onCheck: (Boolean) -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (warning.after == 0) "本学期教务课表变为空白" else "教务课表移除了 ${warning.count} 次课",
                style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
            Text("同步前 ${warning.before} 次，学校现有 ${warning.after} 次。手动添加的课保留。")
            warning.removed.forEach { (name, count) ->
                Text("$name · 减少 $count 次", style = MaterialTheme.typography.bodySmall)
            }
            Text("若学校正在维护，请取消并稍后再试。", style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = onCheck),
                verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked, onCheckedChange = null, enabled = enabled)
                Text("我已核对，确认更新教务课表", Modifier.padding(start = 8.dp))
            }
        }
    }
}

@Composable
private fun ConflictCard(conflict: SyncConflict, choices: SyncChoices, enabled: Boolean, update: (SyncChoices) -> Unit) {
    val adopt = conflict.id in choices.useSchool
    val name = conflict.local.first().course.name
    val needsCourse = conflict.school.isEmpty() && conflict.notesToPlace.isNotEmpty()
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(name, style = MaterialTheme.typography.titleMedium)
            if (conflict.kind == ConflictKind.DETAILS) {
                Text("同一项信息有不同修改，请核对。", style = MaterialTheme.typography.bodySmall)
            } else if (conflict.kind == ConflictKind.GROUP && conflict.school.isNotEmpty()) {
                Text("课次无法一一对应。保留我的安排会隐藏下方所有新课次。", style = MaterialTheme.typography.bodySmall)
            }
            ChoiceRow("保留我的安排", !adopt, enabled) {
                update(choices.copy(useSchool = choices.useSchool - conflict.id))
            }
            conflict.local.forEach { local ->
                CourseComparison(local.course, if (local.deleted) "已删除，不再上课" else null)
            }
            HorizontalDivider()
            if (needsCourse) {
                Text("学校已移除这次课。为保留备注，将转为手动安排。", style = MaterialTheme.typography.bodySmall)
            } else {
                ChoiceRow("采用学校新安排", adopt, enabled) {
                    update(choices.copy(useSchool = choices.useSchool + conflict.id))
                }
                if (conflict.school.isEmpty()) Text("学校已移除对应课程。", style = MaterialTheme.typography.bodySmall)
                conflict.school.forEach { course ->
                    CourseComparison(course, course.name.takeIf { it != name })
                }
                conflict.merged?.let { merged ->
                    val original = conflict.school.single()
                    if (merged.copy(localId = null, notes = "") != original) {
                        Text("采用后保留你的其他修改", style = MaterialTheme.typography.labelLarge)
                        CourseComparison(merged, merged.name.takeIf { it != name })
                    } else if (merged.notes.isNotBlank()) {
                        Text("采用后保留备注", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary)
                    }
                }
                if (adopt) conflict.notesToPlace.forEach { source ->
                    Text("为 ${source.course.date} ${source.course.start} 的备注选择新课次", style = MaterialTheme.typography.labelLarge)
                    Text(source.course.notes, style = MaterialTheme.typography.bodySmall)
                    conflict.school.forEachIndexed { index, target ->
                        ChoiceRow("${target.date}  ${target.start}—${target.end}",
                            choices.noteTargets[source.id] == index, enabled) {
                            update(choices.copy(noteTargets = choices.noteTargets + (source.id to index)))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChoiceRow(label: String, selected: Boolean, enabled: Boolean, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = choose),
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick = null, enabled = enabled)
        Text(label, Modifier.padding(start = 8.dp))
    }
}

@Composable
private fun CourseComparison(course: SchoolCourse, extra: String? = null) {
    Column(Modifier.fillMaxWidth().padding(start = 12.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text("${course.date}  周${"一二三四五六日"[course.date.dayOfWeek.value - 1]}  ${course.start}—${course.end}")
        Text(course.rooms.joinToString("、").ifBlank { "地点未填写" }, style = MaterialTheme.typography.bodySmall)
        Text(course.teachers.joinToString("、"), style = MaterialTheme.typography.bodySmall)
        if (course.notes.isNotBlank()) Text(course.notes, style = MaterialTheme.typography.bodySmall)
        extra?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}
