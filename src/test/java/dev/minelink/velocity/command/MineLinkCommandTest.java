package dev.minelink.velocity.command;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class MineLinkCommandTest {

    @Test
    void formatsRelativeAgesCleanly() {
        Instant now = Instant.parse("2026-06-01T12:00:00Z");
        assertEquals("0s", MineLinkCommand.formatAge(now.plusSeconds(5), now));
        assertEquals("42s", MineLinkCommand.formatAge(now.minusSeconds(42), now));
        assertEquals("2m", MineLinkCommand.formatAge(now.minusSeconds(120), now));
        assertEquals("2m 15s", MineLinkCommand.formatAge(now.minusSeconds(135), now));
        assertEquals("3h", MineLinkCommand.formatAge(now.minusSeconds(3 * 3600), now));
        assertEquals("3h 4m", MineLinkCommand.formatAge(now.minusSeconds(3 * 3600 + 4 * 60 + 20), now));
        assertEquals("2d", MineLinkCommand.formatAge(now.minusSeconds(2 * 86400), now));
        assertEquals("2d 5h", MineLinkCommand.formatAge(now.minusSeconds(2 * 86400 + 5 * 3600 + 300), now));
    }
}
