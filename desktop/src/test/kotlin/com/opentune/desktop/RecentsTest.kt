package com.opentune.desktop

import org.junit.Assert.assertEquals
import org.junit.Test

class RecentsTest {
    @Test fun newestFirstOnceEachEightAtMost() {
        var list = emptyList<Recents.Entry>()
        for (i in 1..10) list = Recents.added(list, Recents.Entry(Recents.Kind.PAGE, "p$i", "Album\t$i"))
        list = Recents.added(list, Recents.Entry(Recents.Kind.PAGE, "p5", "Again"))
        assertEquals(listOf("p5", "p10", "p9", "p8", "p7", "p6", "p4", "p3"), list.map { it.id })
        assertEquals("Album 10", Recents.decode(Recents.encode(list))[1].title)
        assertEquals(emptyList<Recents.Entry>(), Recents.decode(""))
    }
}
