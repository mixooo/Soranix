package io.github.mixooo.soranix.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class ResumeStoreTest {

    private val ids = listOf("10", "20", "30")

    @Test
    fun `resumes the saved song at its position`() {
        assertEquals(1 to 42_000L, ResumeStore.resolve(ids, ResumeStore.State("20", 42_000)))
    }

    @Test
    fun `starts from the top when nothing was saved`() {
        assertEquals(0 to 0L, ResumeStore.resolve(ids, null))
    }

    @Test
    fun `starts from the top when the saved song is gone`() {
        assertEquals(0 to 0L, ResumeStore.resolve(ids, ResumeStore.State("99", 42_000)))
    }

    @Test
    fun `an empty library starts at zero`() {
        assertEquals(0 to 0L, ResumeStore.resolve(emptyList(), ResumeStore.State("10", 5)))
    }
}
