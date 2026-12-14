package com.opentune.desktop

import org.junit.Test
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/** While a text field has the keyboard, the one-key shortcuts leave the keys to it (#218). */
class TypingTest {
    @Test fun aFieldWithTheKeyboardHoldsTheShortcutsUntilItLetsGo() {
        val search = Any()
        val name = Any()
        assertFalse(Typing.active)

        Typing.set(search, true)
        assertTrue(Typing.active)
        // Focus moving from the search box to a playlist's name: one lets go as the other takes it.
        Typing.set(name, true)
        Typing.set(search, false)
        assertTrue(Typing.active)

        Typing.set(name, false)
        assertFalse(Typing.active)
        // A field that lets go twice (blurred, then removed) doesn't upset the count.
        Typing.set(name, false)
        assertFalse(Typing.active)
    }
}
