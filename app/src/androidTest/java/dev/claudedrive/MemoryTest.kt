package dev.claudedrive

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Saved places and memories, through the same tools Claude calls. */
@RunWith(AndroidJUnit4::class)
class MemoryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val tools = CarTools(context, CarState(context))
    private val noConfirm: suspend (String) -> Boolean = { false }

    @Before
    fun clear() {
        context.getSharedPreferences("memory", 0).edit().clear().commit()
    }

    private fun run(name: String, vararg input: Pair<String, String>) =
        runBlocking { tools.run(name, mapOf(*input), noConfirm) }

    @Test
    fun savesRemembersAndForgets() {
        val memory = Memory(context)
        assertNull(memory.promptNote())

        run(CarTools.SAVE_PLACE, "name" to "home", "address" to "1 Example St, Parramatta NSW")
        run(CarTools.SAVE_PLACE, "name" to "Work", "address" to "2 Sample Rd, Sydney NSW")
        run(CarTools.SAVE_PLACE, "name" to "Home", "address" to "3 New St, Ryde NSW") // replaces home
        run(CarTools.REMEMBER, "fact" to "Prefers Tesla superchargers")
        assertEquals(listOf("Work", "Home"), memory.places.map { it.name })
        assertEquals("3 New St, Ryde NSW", memory.places.last().address)

        val note = memory.promptNote()!!
        assertTrue(note, "Home = 3 New St, Ryde NSW" in note && "Prefers Tesla superchargers" in note)

        val forgot = run(CarTools.FORGET, "item" to "work")
        assertTrue(forgot.content, "Work" in forgot.content)
        assertEquals(listOf("Home"), memory.places.map { it.name })

        assertTrue(run(CarTools.SAVE_PLACE, "name" to "gym").isError)
        assertEquals("Nothing saved matches that.", run(CarTools.FORGET, "item" to "dentist").content)
    }
}
