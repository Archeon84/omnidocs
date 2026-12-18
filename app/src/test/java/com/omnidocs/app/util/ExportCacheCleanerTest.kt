package com.omnidocs.app.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExportCacheCleanerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun pruneDir_deletesStaleFilesAndKeepsRecentOnes() {
        val dir = tempFolder.newFolder("exports")
        val stale = java.io.File(dir, "old_export.md").apply { writeText("old") }
        val fresh = java.io.File(dir, "new_export.md").apply { writeText("new") }

        val now = 1_700_000_000_000L
        stale.setLastModified(now - ExportCacheCleaner.DEFAULT_MAX_AGE_MS - 1_000L)
        fresh.setLastModified(now - 10_000L)

        ExportCacheCleaner.pruneDir(dir, ExportCacheCleaner.DEFAULT_MAX_AGE_MS, now)

        assertFalse("Stale export file should be deleted", stale.exists())
        assertTrue("Recent export file should be kept", fresh.exists())
    }
}
