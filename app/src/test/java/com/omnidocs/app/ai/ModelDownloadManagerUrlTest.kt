package com.omnidocs.app.ai

import android.content.Context
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import java.io.File
import java.net.URL

class ModelDownloadManagerUrlTest {

    private lateinit var manager: ModelDownloadManager

    @Before
    fun setUp() {
        val context = mock(Context::class.java)
        val tempDir = File(System.getProperty("java.io.tmpdir"), "omnidocs_test_models")
        `when`(context.filesDir).thenReturn(tempDir)
        manager = ModelDownloadManager(context)
    }

    @Test
    fun validateDownloadUrl_allowsHuggingFaceAndCdnHosts() {
        assertTrue(manager.validateDownloadUrl(URL("https://huggingface.co/alya84/noteflow-qwen3.5-0.8b-litertlm/resolve/main/noteflow-qwen3.5-0.8b-rag-v4.litertlm")))
        assertTrue(manager.validateDownloadUrl(URL("https://us.aws.cdn.hf.co/xet-bridge-us/abc/def")))
        assertTrue(manager.validateDownloadUrl(URL("https://eu.aws.cdn.hf.co/xet-bridge-eu/abc/def")))
        assertTrue(manager.validateDownloadUrl(URL("https://cas-server.xethub.hf.co/v1/file")))
        assertTrue(manager.validateDownloadUrl(URL("https://objects.githubusercontent.com/some/asset")))
    }

    @Test
    fun validateDownloadUrl_rejectsCleartextAndUntrustedHosts() {
        assertFalse(manager.validateDownloadUrl(URL("http://us.aws.cdn.hf.co/xet-bridge-us/abc")))
        assertFalse(manager.validateDownloadUrl(URL("https://evil.com/model.litertlm")))
        assertFalse(manager.validateDownloadUrl(URL("https://untrusted.hf.co/space/model")))
        assertFalse(manager.validateDownloadUrl(URL("https://not-cdn.hf.co.evil.com/model")))
    }
}
