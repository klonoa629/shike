package cn.aust.mytimetable.school

import cn.aust.mytimetable.data.*
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream

class BackupCodecTest {
    private val snapshot = SnapshotRow("1:bs", "account-hash", "b", "本科", "s", "测试学期",
        "2026-09-01", "2026-12-31", 1, 18, 0, 1000)
    private val backup = TimetableBackup(2000, snapshot.id, listOf(snapshot), emptyList(), emptyList())

    @Test fun versionedFileRoundTripsWithoutCredentials() {
        val bytes = BackupCodec.encode(backup)
        assertEquals(backup, BackupCodec.decode(ByteArrayInputStream(bytes)))
        val text = bytes.toString(Charsets.UTF_8)
        listOf("password", "token", "secret", "identity").forEach { assertFalse(text.contains(it)) }
    }

    @Test fun damagedUnsupportedAndUnrelatedFilesAreRejected() {
        val file = BackupCodec.encode(backup).toString(Charsets.UTF_8)
        listOf(file.take(file.length / 2), file.replace("account-hash", "changed-hash"),
            file.replace("\"version\":1", "\"version\":2"), "{}", "not a backup").forEach { text ->
            assertThrows(SchoolFailure::class.java) { BackupCodec.decode(ByteArrayInputStream(text.toByteArray())) }
        }
    }

    @Test fun versionOneKeepsTheOriginalFieldNamesAndNestedTypes() {
        val row = CourseRow("c", "2026-09-01", 480, 540, "课程设计", """["甲"]""", """["实验室"]""", snapshot.id)
        val change = LocalChangeRow("edit", "scope", "source", false, """{"notes":"保留\n多行备注"}""")
        val original = backup.copy(snapshots = listOf(snapshot.copy(occurrenceCount = 1)),
            courses = listOf(row), changes = listOf(change))
        val bytes = BackupCodec.encode(original)
        val envelope = JsonParser.parseString(bytes.toString(Charsets.UTF_8)).asJsonObject
        val data = JsonParser.parseString(envelope["payload"].asString).asJsonObject
        assertEquals(setOf("createdAt", "currentKey", "snapshots", "courses", "changes"), data.keySet())
        assertEquals(setOf("id", "ownerKey", "businessId", "businessName", "semesterId", "semesterLabel",
            "startDate", "endDate", "weekStart", "weekCount", "occurrenceCount", "successfulAt"),
            data.getAsJsonArray("snapshots").single().asJsonObject.keySet())
        assertEquals(setOf("lessonId", "date", "startMinute", "endMinute", "name", "teachersJson", "roomsJson", "snapshotId"),
            data.getAsJsonArray("courses").single().asJsonObject.keySet())
        assertEquals(setOf("id", "scope", "originalKey", "deleted", "payload"),
            data.getAsJsonArray("changes").single().asJsonObject.keySet())
        val decoded = BackupCodec.decode(bytes.inputStream())
        assertEquals(snapshot.id, decoded.snapshots.single().id)
        assertEquals(row.roomsJson, decoded.courses.single().roomsJson)
        assertEquals(change.payload, decoded.changes.single().payload)
        assertEquals(original, decoded)
    }

    @Test fun oversizedFileStopsAtLimit() {
        val input = object : java.io.InputStream() {
            var readCount = 0
            override fun read(): Int { readCount++; return 65 }
        }
        assertThrows(SchoolFailure::class.java) { BackupCodec.decode(input) }
        assertEquals(BackupCodec.MAX_BYTES + 1, input.readCount)
    }
}
