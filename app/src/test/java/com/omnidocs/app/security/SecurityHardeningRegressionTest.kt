package com.omnidocs.app.security

import com.omnidocs.app.MainActivity
import com.omnidocs.app.agent.DefaultPolicyGuard
import com.omnidocs.app.agent.ModelPolicy
import com.omnidocs.app.agent.PolicyDecision
import com.omnidocs.app.agent.PrivacyMode
import com.omnidocs.app.ai.ModelDownloadManager
import com.omnidocs.app.ai.ModelPreferences
import com.omnidocs.app.calendar.CalendarExportService
import com.omnidocs.app.data.backup.LocalBackupService
import com.omnidocs.app.data.local.entity.ActionItemEntity
import com.omnidocs.app.study.Flashcard
import com.omnidocs.app.study.StudyCardType
import com.omnidocs.app.study.StudyDeck
import com.omnidocs.app.study.StudyExportService
import com.omnidocs.app.ui.screens.editor.shouldBlockWebViewResourceRequest
import com.omnidocs.app.util.HtmlSanitizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock

/**
 * Regression tests for security hardening fixes across WebView FileProvider scoping,
 * HtmlSanitizer CSS/DOM-clobbering defenses, backup attachment URI sanitization,
 * deep-link validation, and model checksum enforcement.
 */
class SecurityHardeningRegressionTest {

    @Test
    fun `WebView resource filter allows only app FileProvider attachments and blocks exports or traversal`() {
        val selfAuthority = "com.omnidocs.app.fileprovider"

        // Allowed: embedded note attachment under /attachments/
        assertFalse(
            shouldBlockWebViewResourceRequest("content", selfAuthority, selfAuthority, "/attachments/img_123.png")
        )

        // Blocked: workspace exports, shared notes, traversal, foreign authority, network/file schemes
        assertTrue(
            shouldBlockWebViewResourceRequest("content", selfAuthority, selfAuthority, "/exports/workspace.zip")
        )
        assertTrue(
            shouldBlockWebViewResourceRequest("content", selfAuthority, selfAuthority, "/shared_notes/note.pdf")
        )
        assertTrue(
            shouldBlockWebViewResourceRequest("content", selfAuthority, selfAuthority, "/attachments/../exports/workspace.zip")
        )
        assertTrue(
            shouldBlockWebViewResourceRequest("content", "com.evil.provider", selfAuthority, "/attachments/img.png")
        )
        assertTrue(
            shouldBlockWebViewResourceRequest("file", null, selfAuthority, "/data/data/com.omnidocs.app/databases/notes_database")
        )
        assertTrue(
            shouldBlockWebViewResourceRequest("https", "example.com", selfAuthority, "/tracker.png")
        )
    }

    @Test
    fun `HtmlSanitizer strips DOM-clobbering id, contenteditable, and dangerous CSS while keeping safe styles`() {
        val raw = """<div id="editor" contenteditable="false"><p style="position:fixed; z-index:9999; color: red; text-align: center; background-image: url(https://evil.test/x)">Hello</p></div>"""
        val sanitized = HtmlSanitizer.sanitize(raw)

        assertFalse("DOM-clobbering id must be stripped", sanitized.contains("id=\"editor\""))
        assertFalse("contenteditable must be stripped", sanitized.contains("contenteditable"))
        assertFalse("position:fixed must be stripped", sanitized.contains("position", ignoreCase = true))
        assertFalse("z-index must be stripped", sanitized.contains("z-index", ignoreCase = true))
        assertFalse("url() CSS must be stripped", sanitized.contains("url(", ignoreCase = true))
        assertTrue("Safe color style should be preserved", sanitized.contains("color: red"))
        assertTrue("Safe text-align style should be preserved", sanitized.contains("text-align: center"))
    }

    @Test
    fun `LocalBackupService sanitizes restored attachment URIs and drops unsafe entries`() {
        val rawAttachments = """[
            {"id":"1","uri":"content://com.omnidocs.app.fileprovider/attachments/ok.png"},
            {"id":"2","uri":"file:///data/data/com.omnidocs.app/databases/notes_database"},
            {"id":"3","uri":"https://evil.example/exfil.png"},
            {"id":"4","uri":"../../etc/passwd"}
        ]"""
        val cleaned = LocalBackupService.sanitizeRestoredAttachmentsJson(rawAttachments)

        assertTrue(cleaned.contains("ok.png"))
        assertFalse(cleaned.contains("notes_database"))
        assertFalse(cleaned.contains("evil.example"))
        assertFalse(cleaned.contains("etc/passwd"))
    }

    @Test
    fun `MainActivity deep link parser enforces strict action allowlist and noteId format`() {
        assertEquals("voice_capture", MainActivity.parseOmnidocsDeepLink("quick_action", "voice_capture"))
        assertEquals("open_note:note_123-abc", MainActivity.parseOmnidocsDeepLink("note", "note_123-abc"))

        // Rejected inputs
        assertNull(MainActivity.parseOmnidocsDeepLink("quick_action", "unknown_screen"))
        assertNull(MainActivity.parseOmnidocsDeepLink("note", "../etc/passwd"))
        assertNull(MainActivity.parseOmnidocsDeepLink("note", "note?highlight=injected"))
        assertNull(MainActivity.parseOmnidocsDeepLink("other_host", "new_note"))
        assertNull(MainActivity.parseOmnidocsDeepLink("note", ""))
    }

    @Test
    fun `ModelDownloadManager checksum policy fails closed in release builds when sha256 is null`() {
        assertFalse(ModelDownloadManager.isChecksumPolicySatisfied(null, isDebugBuild = false))
        assertFalse(ModelDownloadManager.isChecksumPolicySatisfied("   ", isDebugBuild = false))
        assertTrue(ModelDownloadManager.isChecksumPolicySatisfied("486a46afbb7ba798507190ffe02fea2dd726049af212e774537efac6afb210a6", isDebugBuild = false))
        assertTrue(ModelDownloadManager.isChecksumPolicySatisfied(null, isDebugBuild = true))
    }

    @Test
    fun `CalendarExportService prevents CRLF and bare CR injection in UID and text fields`() {
        val service = CalendarExportService()
        val item = ActionItemEntity(
            id = "task-1\r\nATTENDEE:mailto:evil@attacker.test",
            noteId = "n1",
            title = "Review spec\rATTACH:https://evil.test/payload",
            description = "Line1\rLine2",
            owner = "Alice",
            dueAt = 1_780_000_000_000L,
            priority = "high",
            status = "pending",
            createdAt = 1_780_000_000_000L,
            updatedAt = 1_780_000_000_000L
        )
        val ics = service.exportToIcs(listOf(item))

        assertFalse("Raw ATTENDEE property must not be injected on a new line", ics.lines().any { it.startsWith("ATTENDEE:") })
        assertFalse("Raw ATTACH property must not be injected on a new line", ics.lines().any { it.startsWith("ATTACH:") })
        assertFalse("Bare CR must not remain in ICS output", ics.contains("\r"))
    }

    @Test
    fun `StudyExportService prevents TSV row and column injection in tags and card fields`() {
        val service = StudyExportService()
        val deck = StudyDeck(
            noteId = "n1",
            title = "Security",
            cards = listOf(
                Flashcard(
                    id = "c1",
                    noteId = "n1",
                    type = StudyCardType.QA,
                    prompt = "Front\rInjectedRow",
                    answer = "Back\tInjectedCol",
                    tags = listOf("tag1\n#separator:comma", "tag2\tbad")
                )
            )
        )
        val tsv = service.exportToAnkiTsv(deck)
        val dataLines = tsv.lines().filter { !it.startsWith("#") && it.isNotBlank() }

        assertEquals("Crafted tags/CR must not inject additional TSV rows", 1, dataLines.size)
        assertEquals("Crafted tags/tabs must not inject extra TSV columns", 3, dataLines.first().split('\t').size)
        assertFalse("Bare CR must not remain in TSV output", tsv.contains("\r"))
    }

    @Test
    fun `DefaultPolicyGuard fails closed on cloudOptIn when securityPreferences is null`() {
        val guard = DefaultPolicyGuard(
            modelPreferences = mock(ModelPreferences::class.java),
            modelDownloadManager = mock(ModelDownloadManager::class.java),
            securityPreferences = null
        )
        val decision = guard.evaluate(
            privacyMode = PrivacyMode.CLOUD_ALLOWED,
            modelPolicy = ModelPolicy(allowedProviders = setOf("llama_cpp", "cloud_gemini")),
            requiresCloud = true
        )
        assertTrue(
            "Expected RequiresUserConsent when securityPreferences is null, got $decision",
            decision is PolicyDecision.RequiresUserConsent
        )
    }

    @Test
    fun `NoteCloudCodec sanitizes unsafe attachment URIs during cloud sync decode`() {
        val rawCloudJson = """[{
            "id": "note-1",
            "title": "Cloud Note",
            "content": "<p>Body</p>",
            "plainText": "Body",
            "isPinned": false,
            "language": "en",
            "createdAt": 1000,
            "updatedAt": 2000,
            "imageUrl": "file:///data/data/com.omnidocs.app/databases/notes_database",
            "attachments": "[{\"id\":\"a1\",\"uri\":\"content://com.omnidocs.app.fileprovider/attachments/safe.png\"},{\"id\":\"a2\",\"uri\":\"https://evil.test/steal.png\"},{\"id\":\"a3\",\"uri\":\"file:///etc/passwd\"}]"
        }]"""

        val decoded = com.omnidocs.app.data.remote.NoteCloudCodec.decode(rawCloudJson)
        assertEquals(1, decoded.size)
        val note = decoded.first()
        assertNull(note.imageUrl)
        assertTrue(note.attachments.contains("safe.png"))
        assertFalse(note.attachments.contains("evil.test"))
        assertFalse(note.attachments.contains("/etc/passwd"))
    }
}
