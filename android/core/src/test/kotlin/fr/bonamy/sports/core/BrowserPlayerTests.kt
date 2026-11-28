package fr.bonamy.sports.core

import kotlin.test.*

class BrowserPlayerTests {
    private val page = "https://player.test/embed?channel=fixture"
    private val parent = "https://wrapper.test/selected-two"
    private val html = """<script src="https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit"></script>
        <script>const SRC="https://media.test/fixture/index.m3u8";const CHANNEL="fixture";
        const CHAL={"n":"fixture"};const TSITE="fixture-site";</script>"""

    @Test fun `browser handoff is bound to the selected media path`() {
        val target = assertNotNull(BrowserPlayer.parse(html, page, parent))
        assertEquals(page, target.pageUrl)
        assertEquals(parent, target.parentUrl)
        assertTrue(target.matchesMedia("https://media.test/fixture/index.m3u8?ticket=fixture"))
        for (url in listOf("https://ad.test/fixture/index.m3u8", "https://media.test/other/index.m3u8",
            "https://media.test:444/fixture/index.m3u8", "http://media.test/fixture/index.m3u8", "https://user:pass@media.test/fixture/index.m3u8")) {
            assertFalse(target.matchesMedia(url))
        }
    }

    @Test fun `unrecognized challenge pages do not execute in a browser`() {
        for (changed in listOf(html.replace("challenges.cloudflare.com", "unknown.test"),
            html.replace("/turnstile/v0/api.js", "/unrecognized.js"), html.replace("https://media.test", "https://127.0.0.1"),
            html.replace("const CHAL", "const unknown"), html.replace("const CHANNEL=\"fixture\"", "const CHANNEL=\"other\""))) {
            assertNull(BrowserPlayer.parse(changed, page, parent))
        }
    }
}
