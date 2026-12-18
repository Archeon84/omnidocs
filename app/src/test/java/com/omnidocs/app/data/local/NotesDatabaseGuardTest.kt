package com.omnidocs.app.data.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotesDatabaseGuardTest {

    @Test
    fun shouldResetUnopenableDatabase_returnsFalseWhenPassphraseUnverified() {
        assertFalse(
            NotesDatabase.shouldResetUnopenableDatabase(
                isKeyOrCorruptionError = true,
                passphraseVerified = false
            )
        )
    }

    @Test
    fun shouldResetUnopenableDatabase_returnsFalseOnNonCorruptionError() {
        assertFalse(
            NotesDatabase.shouldResetUnopenableDatabase(
                isKeyOrCorruptionError = false,
                passphraseVerified = true
            )
        )
    }

    @Test
    fun shouldResetUnopenableDatabase_returnsTrueOnlyWhenVerifiedAndCorruptOrWrongKey() {
        assertTrue(
            NotesDatabase.shouldResetUnopenableDatabase(
                isKeyOrCorruptionError = true,
                passphraseVerified = true
            )
        )
    }
}
