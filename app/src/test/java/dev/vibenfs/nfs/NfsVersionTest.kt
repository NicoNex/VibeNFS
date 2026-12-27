package dev.vibenfs.nfs

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class NfsVersionTest {
    @Test
    fun foldersSavedWithThePlainV4ChoiceLoadAsAuto() {
        assertEquals(NfsVersion.AUTO, Json.decodeFromString<NfsVersion>("\"V4\""))
        assertEquals(NfsVersion.V4_1, Json.decodeFromString<NfsVersion>("\"V4_1\""))
        assertEquals("\"V4_2\"", Json.encodeToString(NfsVersion.V4_2))
    }
}
