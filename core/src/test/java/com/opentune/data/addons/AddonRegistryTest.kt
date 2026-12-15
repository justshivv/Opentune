package com.opentune.data.addons

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AddonRegistryTest {
    @Test
    fun `entries parse and bad ones are skipped`() {
        val entries = AddonRegistry.parse(
            """
            {"addons":[
              {"id":"aertune","name":"AerTune","description":"Lossless","url":"https://example.com/aertune"},
              {"id":"bad id!","name":"Nope","url":"https://example.com/x"},
              {"id":"aertune","name":"Dupe","url":"https://example.com/y"},
              {"id":"broken","name":"","url":"https://example.com/z"}
            ]}
            """.trimIndent(),
        )
        assertEquals(1, entries.size)
        assertEquals("AerTune", entries[0].name)
        assertTrue(entries[0].url.endsWith("/"))
    }

    @Test
    fun `junk parses to nothing`() {
        assertTrue(AddonRegistry.parse("not json").isEmpty())
        assertTrue(AddonRegistry.parse("{}").isEmpty())
    }
}
