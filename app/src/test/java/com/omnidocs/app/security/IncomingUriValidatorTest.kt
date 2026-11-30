package com.omnidocs.app.security

import android.content.Context
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.io.File

class IncomingUriValidatorTest {

    private val pkg = "com.omnidocs.app"
    private val selfAuthority = "$pkg.fileprovider"
    private val privateRoots = listOf(
        "/data/user/0/$pkg",
        "/data/user/0/$pkg/files",
        "/data/user/0/$pkg/cache"
    )

    @Test
    fun `rejects self FileProvider and package-namespaced content URIs`() {
        assertFalse(
            IncomingUriValidator.isSafeExternalUri(
                scheme = "content",
                authority = selfAuthority,
                path = "/exports/note.html",
                selfFileProviderAuthority = selfAuthority,
                packageName = pkg,
                privateRoots = privateRoots
            )
        )
        assertFalse(
            IncomingUriValidator.isSafeExternalUri(
                scheme = "content",
                authority = "COM.OMNIDOCS.APP.FILEPROVIDER",
                path = "/cache/backup.omni",
                selfFileProviderAuthority = selfAuthority,
                packageName = pkg,
                privateRoots = privateRoots
            )
        )
        assertFalse(
            IncomingUriValidator.isSafeExternalUri(
                scheme = "content",
                authority = "$pkg.otherprovider",
                path = "/secret",
                selfFileProviderAuthority = selfAuthority,
                packageName = pkg,
                privateRoots = privateRoots
            )
        )
        assertFalse(
            IncomingUriValidator.isSafeExternalUri(
                scheme = "content",
                authority = "",
                path = "/secret",
                selfFileProviderAuthority = selfAuthority,
                packageName = pkg,
                privateRoots = privateRoots
            )
        )
    }

    @Test
    fun `rejects file URIs targeting internal app storage including traversal`() {
        val blockedPaths = listOf(
            "/data/data/$pkg/shared_prefs/security_prefs.xml",
            "/data/user/0/$pkg/files/attachments/private.pdf",
            "/data/user_de/0/$pkg/files/key",
            "/storage/emulated/0/../../../data/user/0/$pkg/cache/exports/note.md"
        )
        for (path in blockedPaths) {
            assertFalse(
                "Expected path to be blocked: $path",
                IncomingUriValidator.isSafeExternalUri(
                    scheme = "file",
                    authority = null,
                    path = path,
                    selfFileProviderAuthority = selfAuthority,
                    packageName = pkg,
                    privateRoots = privateRoots
                )
            )
        }
    }

    @Test
    fun `rejects unsupported schemes`() {
        for (scheme in listOf("http", "https", "javascript", "data", "android.resource", null)) {
            assertFalse(
                IncomingUriValidator.isSafeExternalUri(
                    scheme = scheme,
                    authority = "example.com",
                    path = "/payload",
                    selfFileProviderAuthority = selfAuthority,
                    packageName = pkg,
                    privateRoots = privateRoots
                )
            )
        }
    }

    @Test
    fun `allows legitimate third-party content provider and external storage file URIs`() {
        assertTrue(
            IncomingUriValidator.isSafeExternalUri(
                scheme = "content",
                authority = "com.android.providers.downloads.documents",
                path = "/document/42",
                selfFileProviderAuthority = selfAuthority,
                packageName = pkg,
                privateRoots = privateRoots
            )
        )
        assertTrue(
            IncomingUriValidator.isSafeExternalUri(
                scheme = "file",
                authority = null,
                path = "/storage/emulated/0/Download/meeting.pdf",
                selfFileProviderAuthority = selfAuthority,
                packageName = pkg,
                privateRoots = privateRoots
            )
        )
    }

    @Test
    fun `context wrapper rejects self FileProvider and private filesDir`() {
        val mockContext = mock(Context::class.java)
        val tempRoot = File(System.getProperty("java.io.tmpdir"), "omnidocs_priv_test")
        val filesDir = File(tempRoot, "files")
        `when`(mockContext.packageName).thenReturn(pkg)
        `when`(mockContext.filesDir).thenReturn(filesDir)

        val selfUri = mock(Uri::class.java)
        `when`(selfUri.scheme).thenReturn("content")
        `when`(selfUri.authority).thenReturn(selfAuthority)
        `when`(selfUri.path).thenReturn("/exports/secret.md")
        assertFalse(IncomingUriValidator.isSafeIncomingShareUri(mockContext, selfUri))

        val internalFileUri = mock(Uri::class.java)
        `when`(internalFileUri.scheme).thenReturn("file")
        `when`(internalFileUri.path).thenReturn(File(filesDir, "secret.txt").absolutePath)
        assertFalse(IncomingUriValidator.isSafeIncomingShareUri(mockContext, internalFileUri))

        val externalContentUri = mock(Uri::class.java)
        `when`(externalContentUri.scheme).thenReturn("content")
        `when`(externalContentUri.authority).thenReturn("com.whatsapp.provider.media")
        `when`(externalContentUri.path).thenReturn("/item/123")
        assertTrue(IncomingUriValidator.isSafeIncomingShareUri(mockContext, externalContentUri))
    }

    @Test
    fun `sanitizeImportedImageUrl rejects remote script and private path URLs`() {
        val rejected = listOf(
            null,
            "",
            "   ",
            "http://example.com/pixel.png",
            "https://example.com/pixel.png",
            "HTTPS://example.com/pixel.png",
            "ftp://example.com/img.png",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "data:image/png;base64,AAAA",
            "/data/data/com.omnidocs.app/files/secret.png",
            "/data/user/0/com.omnidocs.app/cache/x.png",
            "../../etc/hosts",
            "content:///no-authority",
            "content://media/external/../secret"
        )
        for (url in rejected) {
            assertNull("Expected sanitizeImportedImageUrl to reject: $url", IncomingUriValidator.sanitizeImportedImageUrl(url))
        }

        assertEquals(
            "content://media/external/images/media/99",
            IncomingUriValidator.sanitizeImportedImageUrl("  content://media/external/images/media/99  ")
        )
    }

    @Test
    fun `isSafeInspectorImageTarget allows only internal app files or safe content URIs`() {
        val tempRoot = File(System.getProperty("java.io.tmpdir"), "omnidocs_inspector_test").apply {
            deleteRecursively()
            mkdirs()
        }
        val filesDir = File(tempRoot, "files").apply { mkdirs() }
        val cacheDir = File(tempRoot, "cache").apply { mkdirs() }
        val outsideDir = File(tempRoot, "shared_prefs").apply { mkdirs() }

        val scanFile = File(filesDir, "scan.jpg").apply { writeText("img") }
        val outsideFile = File(outsideDir, "secret.xml").apply { writeText("secret") }

        val roots = listOf(filesDir.canonicalPath, cacheDir.canonicalPath)

        assertTrue(IncomingUriValidator.isSafeInspectorImageTarget(scanFile.absolutePath, roots))
        assertTrue(IncomingUriValidator.isSafeInspectorImageTarget(scanFile.toURI().toString(), roots))
        assertTrue(IncomingUriValidator.isSafeInspectorImageTarget("content://media/external/images/media/42", roots))

        assertFalse(IncomingUriValidator.isSafeInspectorImageTarget("https://evil.example/beacon", roots))
        assertFalse(IncomingUriValidator.isSafeInspectorImageTarget("http://127.0.0.1:9000/ssrf", roots))
        assertFalse(IncomingUriValidator.isSafeInspectorImageTarget(outsideFile.absolutePath, roots))
        assertFalse(IncomingUriValidator.isSafeInspectorImageTarget(outsideFile.toURI().toString(), roots))
        assertFalse(IncomingUriValidator.isSafeInspectorImageTarget("file:///etc/hosts", roots))
        assertFalse(IncomingUriValidator.isSafeInspectorImageTarget("javascript:alert(1)", roots))

        tempRoot.deleteRecursively()
    }
}
