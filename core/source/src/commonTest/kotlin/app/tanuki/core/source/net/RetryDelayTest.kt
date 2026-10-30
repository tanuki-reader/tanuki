package app.tanuki.core.source.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RetryDelayTest {
    @Test
    fun `a long Retry-After is capped`() {
        assertEquals(10_000, retryDelayMs(1, "86400"))
    }

    @Test
    fun `a short Retry-After is honoured and absent or garbage falls back to backoff`() {
        assertEquals(5_000, retryDelayMs(1, "5"))
        assertTrue(retryDelayMs(1, null) in 1_000..2_000)
        assertTrue(retryDelayMs(2, "soon") in 2_000..3_000)
    }
}
