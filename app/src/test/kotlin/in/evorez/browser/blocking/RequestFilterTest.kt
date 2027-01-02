package `in`.evorez.browser.blocking

import `in`.evorez.browser.blocker.BlockCategory
import `in`.evorez.browser.blocker.FilterEngine
import `in`.evorez.browser.blocker.FilterSource
import `in`.evorez.browser.engine.ResourceRequest
import `in`.evorez.browser.model.BrowserSettings
import `in`.evorez.browser.model.ProtectionLevel
import `in`.evorez.browser.privacy.ProtectionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RequestFilterTest {
    private val strict = ProtectionPolicy.resolve(
        BrowserSettings(protection = ProtectionLevel.STRICT),
        null,
        "example.com",
    )
    private val filter = RequestFilter(engine = { FilterEngine.empty() })

    private fun page() = PageContext(strict).apply { committed = "https://example.com/page" }

    private fun subresource(url: String) = ResourceRequest(
        url = url,
        method = "GET",
        isMainFrame = false,
        headers = mapOf("Referer" to "https://example.com/page"),
    )

    @Test
    fun strictModeNeverBlocksGoogleSignInEndpoints() {
        // The GSI client script and the sign-in button frame are third-party on every
        // site; strict mode's blunt toggles would kill the button without the exemption.
        assertNull(filter.decide(page(), subresource("https://accounts.google.com/gsi/client")))
        assertNull(filter.decide(page(), subresource("https://accounts.google.com/gsi/button")))
        assertNull(filter.decide(page(), subresource("https://accounts.google.co.uk/gsi/client")))
    }

    private val adsFilter = RequestFilter(engine = {
        FilterEngine.build(listOf(FilterSource("test", BlockCategory.ADS, listOf("||ads.example.com^").asSequence())))
    })

    @Test
    fun unknownPageContextStillConsultsEngine() {
        // Shield 2.0: no committed/pending page and no Referer must not
        // silently allow a matched host (the previous allow-by-default leak).
        val orphan = PageContext(strict)
        val request = ResourceRequest(
            url = "https://ads.example.com/banner.js",
            method = "GET",
            isMainFrame = false,
            headers = emptyMap(),
        )
        assertEquals(BlockCategory.ADS, adsFilter.decide(orphan, request))
    }

    @Test
    fun bridgeSkipsSameSiteTargets() {
        // Legacy.6 device regression: the JS bridge rejected same-site
        // fetch/XHR outright (hard promise failures breaking SPAs)
        // where the network layer's 403 resolution is survivable.
        assertEquals(true, filter.isSameSiteAsPage(page(), "https://api.example.com/v1/feed"))
        assertEquals(true, filter.isSameSiteAsPage(page(), "https://example.com/ads/config"))
        assertEquals(false, filter.isSameSiteAsPage(page(), "https://ads.example.net/pixel"))
        // Unknown page context fails open (bridge never blocks).
        assertEquals(true, filter.isSameSiteAsPage(PageContext(strict), "https://ads.example.net/pixel"))
    }

    @Test
    fun bridgeContextHeadersPreventScriptMisclassification() {
        // Extensionless cross-origin API fetch under STRICT: with the
        // old bridge's empty headers it typed as a third-party script
        // and blocked; fetch-like headers (Referer + Origin, as the
        // bridge now synthesizes) classify it as an API call.
        val bare = ResourceRequest(
            url = "https://api.other.com/v1/feed",
            method = "GET",
            isMainFrame = false,
            headers = emptyMap(),
        )
        assertEquals(BlockCategory.ADS, filter.decide(page(), bare.copy(headers = mapOf("Referer" to "https://example.com/page"))))
        val fetched = bare.copy(
            headers = mapOf(
                "Referer" to "https://example.com/page",
                "Origin" to "https://example.com",
            ),
        )
        assertNull(filter.decide(page(), fetched))
    }

    private val infraFilter = RequestFilter(engine = {
        FilterEngine.build(
            listOf(
                FilterSource(
                    "test",
                    BlockCategory.ADS,
                    listOf(
                        "||content-push.googleapis.com^",
                        "||accounts.google.com^",
                        "||www.google.com^",
                        "||www.gstatic.com^",
                        "||analytics.google.com^",
                    ).asSequence(),
                ),
            ),
        )
    })

    @Test
    fun criticalGoogleInfraIsNeverBlocked() {
        // Legacy.7 device report: Gemini image uploads dead with Shield
        // on — the upload button worked but the media flow was blocked
        // server-side. Sign-in/upload/reCAPTCHA endpoints are exempt
        // from engine rules, host-exact; everything else still blocks.
        val upload = subresource("https://content-push.googleapis.com/upload/session")
        assertNull(infraFilter.decide(page(), upload))
        assertEquals(ShieldReason.CRITICAL_INFRA, infraFilter.decideDetailed(page(), upload).reason)

        assertNull(infraFilter.decide(page(), subresource("https://accounts.google.com/signin/oauth")))
        assertNull(infraFilter.decide(page(), subresource("https://www.google.com/recaptcha/api.js")))
        assertNull(infraFilter.decide(page(), subresource("https://www.gstatic.com/recaptcha/releases/x/recaptcha.js")))

        // Path scoping: the same hosts outside /recaptcha/ still block.
        assertEquals(BlockCategory.ADS, infraFilter.decide(page(), subresource("https://www.google.com/search")))
        assertEquals(BlockCategory.ADS, infraFilter.decide(page(), subresource("https://www.gstatic.com/other.js")))

        // Not overbroad: ordinary Google marketing/tracking hosts block.
        assertEquals(BlockCategory.ADS, infraFilter.decide(page(), subresource("https://analytics.google.com/collect")))
    }

    @Test
    fun decisionsCarryReasons() {
        val blocked = adsFilter.decideDetailed(page(), subresource("https://ads.example.com/banner.js"))
        assertEquals(ShieldReason.BLOCKED_ADS, blocked.reason)
        assertEquals(BlockCategory.ADS, blocked.category)

        val disabledPolicy = ProtectionPolicy.resolve(
            BrowserSettings(shieldEnabled = false, protection = ProtectionLevel.STRICT),
            null,
            "example.com",
        )
        val disabled = adsFilter.decideDetailed(PageContext(disabledPolicy), subresource("https://ads.example.com/banner.js"))
        assertEquals(ShieldReason.USER_DISABLED, disabled.reason)
        assertNull(disabled.category)
    }

    @Test
    fun strictModeStillBlocksOtherThirdPartyScripts() {
        assertEquals(
            BlockCategory.ADS,
            filter.decide(page(), subresource("https://cdn.tracker-example.net/lib.js")),
        )
    }
}
