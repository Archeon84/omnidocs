package com.omnidocs.app.data.remote

import android.content.Context
import android.content.SharedPreferences
import com.omnidocs.app.data.local.NoteDao
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

class DriveServiceAuthTest {

    private lateinit var store: MutableMap<String, Any?>
    private lateinit var prefs: SharedPreferences
    private lateinit var editor: SharedPreferences.Editor
    private lateinit var context: Context
    private lateinit var service: DriveService

    @Before
    fun setUp() {
        store = mutableMapOf()
        prefs = mock(SharedPreferences::class.java)
        editor = mock(SharedPreferences.Editor::class.java)
        context = mock(Context::class.java)

        `when`(context.getSharedPreferences(anyString(), anyInt())).thenReturn(prefs)
        `when`(prefs.edit()).thenReturn(editor)
        `when`(prefs.getBoolean(anyString(), org.mockito.ArgumentMatchers.anyBoolean())).thenAnswer { inv ->
            (store[inv.getArgument<String>(0)] as? Boolean) ?: inv.getArgument<Boolean>(1)
        }
        `when`(prefs.getString(anyString(), org.mockito.ArgumentMatchers.nullable(String::class.java))).thenAnswer { inv ->
            store[inv.getArgument<String>(0)] as? String ?: inv.getArgument(1)
        }
        `when`(editor.putBoolean(anyString(), org.mockito.ArgumentMatchers.anyBoolean())).thenAnswer { inv ->
            store[inv.getArgument<String>(0)] = inv.getArgument<Boolean>(1)
            editor
        }
        `when`(editor.remove(anyString())).thenAnswer { inv ->
            store.remove(inv.getArgument<String>(0))
            editor
        }

        service = DriveService(context, mock(NoteDao::class.java))
    }

    @Test
    fun markSignedInAndSignOut_togglesSignedInState() {
        assertFalse(service.isSignedIn())

        service.markSignedIn("test-token-123")
        assertTrue(service.isSignedIn())

        service.signOut()
        assertFalse(service.isSignedIn())
    }

    @Test
    fun createAuthorizationRequest_requestsDriveFileScope() {
        val request = DriveService.createAuthorizationRequest()
        val scopes = request.requestedScopes.map { it.scopeUri }
        assertEquals(listOf("https://www.googleapis.com/auth/drive.file"), scopes)
    }
}
