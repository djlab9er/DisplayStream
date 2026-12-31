package app.displaystream.gemini

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LinksTest {
    @Test fun ordinaryPagesAreFine() {
        assertEquals("https://www.example.com/a?b=c", Links.safe(" https://www.example.com/a?b=c "))
        assertEquals("https://example.com/x", Links.safe("http://example.com/x"))
    }

    @Test fun anythingElseIsRefused() {
        for (u in listOf(null, "", "example.com", "javascript:alert(1)", "intent://x#Intent;end", "file:///sdcard/a", "https://192.168.1.1/admin",
            "https://localhost/", "https://printer.local/", "https://user:pw@example.com/", "https://example.com:8443/", "https://exa mple.com/"))
            assertNull("$u", Links.safe(u))
    }

    @Test fun searchWordsAreEncoded() {
        assertEquals("https://www.google.com/search?q=paring+knife+%26+block", Links.search(" paring knife & block "))
    }
}
