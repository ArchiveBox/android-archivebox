package io.archivebox.app.data

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class SharePersonaTest {
    @Test fun anonymousNamesHaveAWordBoundary() {
        assertTrue(isAnonymousPersona("Anonymous Brave"))
        assertTrue(isAnonymousPersona("Anonymous"))
        assertFalse(isAnonymousPersona("Default"))
        assertFalse(isAnonymousPersona("Socials Only"))
    }

    @Test fun ageUsesCompletedDaysAndNeverShowsNegativeTime() {
        val now = Instant.parse("2026-12-28T20:00:00Z")
        assertEquals("3d old", syncAge("2026-12-25T19:30:00Z", now))
        assertEquals("Just now", syncAge("2026-12-28T20:00:01Z", now))
        assertNull(syncAge(null, now))
    }
}
