package dev.claudedrive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalityTest {
    @Test
    fun personalitiesAreDistinctAndComplete() {
        val all = Personality.ALL
        assertEquals(all.size, all.map { it.id }.toSet().size)
        assertEquals(Personality.STANDARD, all.first().id)
        assertTrue(all.first().prompt.isEmpty())
        all.filter { it.id != Personality.STANDARD && it.id != Personality.CUSTOM }.forEach {
            assertTrue("${it.id} has no prompt", it.prompt.isNotBlank())
        }
        all.forEach { assertTrue("${it.id} has no sample", it.sample.isNotBlank()) }
    }
}
