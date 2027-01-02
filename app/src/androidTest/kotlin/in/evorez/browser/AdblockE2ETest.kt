package `in`.evorez.browser

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import `in`.evorez.browser.blocker.FilterEngine
import `in`.evorez.browser.blocker.FilterListCatalog
import `in`.evorez.browser.blocker.ResourceTypes
import `in`.evorez.browser.blocking.Cosmetics
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * EVO4-10: proof through the REAL production path — real WebView,
 * shouldInterceptRequest → VM intercept → RequestFilter → compiled engine
 * → blocked response — measured at the server: a blocked URL never reaches
 * the network. Fixture rules are genuine EasyList rules that match
 * localhost paths (`/ads/cbr.js$script`, `/ads/spacer.$image`,
 * `/ads/rectangle_$subdocument`); `/keep.js` is the control.
 *
 * Rule counts and engine matches are not asserted as proof; the server
 * request log is.
 */
class AdblockE2ETest : BrowserTest() {

    private fun poll(what: String, timeoutMs: Long = 30_000, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (!condition()) {
            check(SystemClock.uptimeMillis() < deadline) { "Timed out waiting for $what; requests=${server.requests}" }
            Thread.sleep(200)
        }
    }

    private fun fetched(pathPrefix: String) = server.requests.any { it.startsWith(pathPrefix) }

    @Test
    fun shieldBlocksRealSubresourcesFromReachingNetwork() {
        ui {
            container.updateSettings {
                it.copy(
                    shieldEnabled = true,
                    enabledFilterLists = setOf("evo-baseline", "easylist", "easyprivacy"),
                )
            }
        }
        poll("the production engine to carry easylist", 120_000) {
            container.blocker.engine.value.statsBySource.containsKey("easylist")
        }

        server.requests.clear()
        load("/adtest", "Ad test")
        poll("the control script to be fetched") { fetched("/keep.js") }
        Thread.sleep(1_500)
        assertTrue("ad script reached the network with shield ON: ${server.requests}", !fetched("/ads/cbr.js"))
        assertTrue("tracking image reached the network with shield ON: ${server.requests}", !fetched("/ads/spacer.gif"))
        assertTrue("ad iframe reached the network with shield ON: ${server.requests}", !fetched("/ads/rectangle_"))

        // Same page, shield OFF: every resource must reach the network —
        // proving the fixture itself is fetchable and the ON result above
        // is the shield's doing, not a broken fixture.
        ui { container.updateSettings { it.copy(shieldEnabled = false) } }
        server.requests.clear()
        load("/adtest", "Ad test")
        poll("the ad script to be fetched with shield OFF") { fetched("/ads/cbr.js") }
        poll("the tracking image to be fetched with shield OFF") { fetched("/ads/spacer.gif") }
        poll("the ad iframe to be fetched with shield OFF") { fetched("/ads/rectangle_") }
        ui { container.updateSettings { it.copy(shieldEnabled = true) } }
    }

    /**
     * Shield 2.0 Phase 7 gate: every interception path (classic script,
     * fetch, XHR, sendBeacon, dynamically inserted script, img, iframe)
     * must fail JS-visibly AND never reach the destination server — the
     * exact property the old HTTP 200 empty responses violated (fetch
     * resolved, onload fired: benchmarks counted ads "reachable").
     * Shield OFF control proves the fixture itself is fetchable.
     */
    @Test
    fun shieldRejectsEveryPathWithoutReachingNetwork() {
        ui {
            container.updateSettings {
                it.copy(
                    shieldEnabled = true,
                    enabledFilterLists = setOf("evo-baseline", "easylist", "easyprivacy"),
                )
            }
        }
        poll("the production engine to carry easylist", 120_000) {
            container.blocker.engine.value.statsBySource.containsKey("easylist")
        }
        fun flag(name: String) = evaluate("window.__shield && window.__shield.$name")

        server.requests.clear()
        load("/shieldcheck", "Shield check")
        poll("script error event") { flag("scriptError").contains("true") }
        // Modern WebViews reject the guarded/errored fetch; older ones
        // resolve it with the 403 status. Either is a JS-visible failure —
        // the server-hit assertions below are the hard gate.
        poll("fetch rejected or error status") {
            val f = flag("fetch")
            f.contains("rejected") || f.contains("resolved:4") || f.contains("resolved:5")
        }
        poll("xhr error event or error status") {
            val x = flag("xhr")
            x.contains("error") || x.contains("load:4") || x.contains("load:5")
        }
        poll("img error event") { flag("imgError").contains("true") }
        poll("dynamic script error") { flag("dynError").contains("true") }
        poll("beacon attempted") { !flag("beacon").contains("null") && flag("beacon").isNotBlank() }
        poll("control script loaded") { flag("keepLoaded").contains("true") }
        poll("control fetch resolved") { flag("keepFetch").contains("resolved") }
        poll("control xhr loaded") { flag("keepXhr").contains("load") }
        poll("control img loaded") { flag("keepImg").contains("true") }
        Thread.sleep(1_500)
        assertTrue("ad script executed with shield ON", !evaluate("window.adScript").contains("true"))
        for (path in listOf("/ads/cbr.js", "/ads/spacer.gif", "/ads/rectangle_", "/ads/fetchprobe", "/ads/xhrprobe", "/ads/beaconprobe")) {
            assertTrue("$path reached the network with shield ON: ${server.requests}", !fetched(path))
        }
        assertTrue("control script not fetched: ${server.requests}", fetched("/keep.js"))
        assertTrue("control fetch not fetched: ${server.requests}", fetched("/keep-fetch"))

        // Shield OFF: the same probes must succeed end to end.
        ui { container.updateSettings { it.copy(shieldEnabled = false) } }
        server.requests.clear()
        load("/shieldcheck", "Shield check")
        poll("ad script executed with shield OFF") { evaluate("window.adScript").contains("true") }
        poll("ad fetch resolved with shield OFF") { flag("fetch").contains("resolved") }
        poll("ad xhr loaded with shield OFF") { flag("xhr").contains("load") }
        poll("beacon reached server with shield OFF") { fetched("/ads/beaconprobe") }
        ui { container.updateSettings { it.copy(shieldEnabled = true) } }
    }

    /**
     * Shield 2.0 network-layer semantics: a fetch to a host blocked only
     * by a DOWNLOADED list (adsrvr.org is in EasyList, in no bundled
     * asset, so the document-start JS guard cannot reject it) must fail
     * visibly at the network layer. If the 403 error-stream response
     * resolves fetch instead of rejecting it, reachability probes count
     * the ad as loaded (Super AdBlock Test measured 117/482 while
     * TurtleCute's img/script probes scored 90%+).
     */
    @Test
    fun fetchToDownloadedListHostFailsVisibly() {
        ui {
            container.updateSettings {
                it.copy(
                    shieldEnabled = true,
                    enabledFilterLists = setOf("evo-baseline", "easylist", "easyprivacy"),
                )
            }
        }
        poll("the production engine to carry easylist", 120_000) {
            container.blocker.engine.value.statsBySource.containsKey("easylist")
        }
        val engine = container.blocker.engine.value
        assertTrue(
            "adsrvr.org not blocked by compiled lists (EasyList dropped it?)",
            engine.match("https://adsrvr.org/evo-diag-probe", "http://127.0.0.1/", ResourceTypes.XHR) != null,
        )
        load("/fetchdiag", "Fetch diag")
        poll("fetch outcome recorded") { evaluate("window.__diag && window.__diag.fetch").isNotBlank() }
        val fetch = evaluate("window.__diag.fetch")
        val xhr = evaluate("window.__diag.xhr")
        assertTrue(
            "network-layer fetch must reject (fetch=$fetch xhr=$xhr)",
            fetch.contains("rejected"),
        )
        ui { container.updateSettings { it.copy(shieldEnabled = true) } }
    }

    /**
     * Worker channel: dedicated workers get no document-start script,
     * so the JS guard/bridge cannot reject their fetches (measured:
     * worker fetch resolves opaque — a WebViewClient platform limit,
     * shared by every WebView browser). The gated privacy property
     * still holds: the blocked worker probe never reaches the server,
     * while the control probe does.
     */
    @Test
    fun workerFetchBlockedAtNetworkLayer() {
        ui {
            container.updateSettings {
                it.copy(
                    shieldEnabled = true,
                    enabledFilterLists = setOf("evo-baseline", "easylist", "easyprivacy"),
                )
            }
        }
        poll("the production engine to carry easylist", 120_000) {
            container.blocker.engine.value.statsBySource.containsKey("easylist")
        }
        server.requests.clear()
        load("/workerdiag", "Worker diag")
        poll("worker outcome recorded", 30_000) { evaluate("window.__workerDiag").trim('"').isNotBlank() }
        val outcome = evaluate("window.__workerDiag")
        poll("control worker probe reached server", 15_000) { fetched("/keep-workerprobe") }
        Thread.sleep(1_000)
        assertTrue(
            "blocked worker probe reached the network (outcome=$outcome): ${server.requests}",
            !fetched("/ads/workerprobe"),
        )
    }

    /**
     * CSP: a strict Content-Security-Policy blocks the guard's
     * DOM-injected page-world copy (script-src), leaving page fetch
     * unwrapped; the network 403 then resolves fetch instead of
     * rejecting (device-measured with fetch-probe benchmarks, which
     * scored ~4% while img/script probes blocked). The host-side
     * evaluateJavascript reinstall (started/committed/finished
     * hooks) must restore JS-visible rejection without the probe
     * reaching the server. The fixture probes after
     * DOMContentLoaded, modelling tester pages that probe after
     * load/interaction; load-event probes race the reinstall on
     * fast local pages (WebView limit — the network layer still
     * prevents server contact, asserted here too).
     */
    @Test
    fun guardSurvivesContentSecurityPolicy() {
        ui { container.updateSettings { it.copy(shieldEnabled = true) } }
        server.requests.clear()
        load("/cspcheck", "CSP check")
        val snapshot = evaluate("JSON.stringify({g:window.__evoShieldGuard===true,c:window.__csp||null})")
        // Hard gate: the guard must actually be installed in the page
        // world despite CSP (the device bug was its absence).
        poll("guard installed under CSP (state=$snapshot)") {
            evaluate("window.__evoShieldGuard===true").contains("true")
        }
        // Verdicts mirror shieldcheck: modern WebViews reject; older
        // ones resolve the 403 status. Server-hit assertions below
        // are the hard gate on every API level (CI 53303833340:
        // API 26 state g=true, fetch=resolved:403, xhr=error).
        poll("fetch rejected or error status under CSP") {
            val f = evaluate("window.__csp && window.__csp.fetch")
            f.contains("rejected") || f.contains("resolved:4") || f.contains("resolved:5")
        }
        poll("xhr error or error status under CSP") {
            val x = evaluate("window.__csp && window.__csp.xhr")
            x.contains("error") || x.contains("load:4") || x.contains("load:5")
        }
        Thread.sleep(500)
        assertTrue("ad fetch reached server under CSP: ${server.requests}", !fetched("/ads/fetchprobe"))
        assertTrue("ad xhr reached server under CSP: ${server.requests}", !fetched("/ads/xhrprobe"))
    }

    /**
     * Regression (legacy.6 device report: many sites broken with
     * Shield on, fine with it off): realistic page JavaScript —
     * Request/URL fetch inputs, relative + POST fetches, detached
     * fetch, data URLs, XHR JSON, a non-blocked WebSocket — must
     * keep working with the guard installed, on plain and CSP
     * pages alike, while ad probes still block. (Shield 2.0-era
     * fixtures only probed rejection paths, so wrapper breakage
     * of legitimate calls shipped undetected.)
     */
    @Test
    fun pageFeaturesKeepWorkingWithShieldOn() {
        ui { container.updateSettings { it.copy(shieldEnabled = true) } }
        for (path in listOf("/workcheck", "/workcsp")) {
            server.requests.clear()
            load(path, if (path.endsWith("csp")) "Work CSP check" else "Work check")
            poll("guard installed on $path") { evaluate("window.__evoShieldGuard===true").contains("true") }
            for (name in listOf("rel", "req", "url", "post", "detached")) {
                poll("$name fetch works on $path") { evaluate("window.__work && window.__work.$name").contains("status:200") }
            }
            poll("data fetch works on $path") { evaluate("window.__work && window.__work.data").contains("data:hello") }
            poll("xhr json works on $path") { evaluate("window.__work && window.__work.xhr").contains("load:200:true") }
            poll("websocket constructs on $path") { evaluate("window.__work && window.__work.ws").contains("constructed") }
            poll("ad fetch blocked on $path") {
                val f = evaluate("window.__work && window.__work.adfetch")
                f.contains("rejected") || f.contains("resolved:4") || f.contains("resolved:5")
            }
            assertTrue("keep-json never reached server on $path: ${server.requests}", fetched("/keep-json"))
            assertTrue("keep-echo never reached server on $path: ${server.requests}", fetched("/keep-echo"))
        }
    }

    /**
     * File chooser (legacy.7 device report: image uploads dead on
     * Gemini/some sites): activating a file input must open the
     * system picker; cancelling must answer the WebView callback so
     * the input is not wedged, and a second activation must work
     * again. Pending state lives in the ViewModel (survives picker
     * activity recreation) — asserted directly.
     */
    @Test
    fun fileChooserOpensAndCancelsCleanly() {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        fun pickerOpen() = device.currentPackageName?.contains("documentsui") == true
        load("/uploadcheck", "Upload check")
        evaluate("document.getElementById('f').click()")
        poll("system picker opens") { pickerOpen() }
        poll("chooser pending in viewmodel") { vm.pendingFileRequest != null }
        device.pressBack()
        poll("picker cancelled cleanly") { !pickerOpen() && vm.pendingFileRequest == null }
        // The callback was answered (null): the input is not wedged —
        // a second activation opens the picker again.
        evaluate("document.getElementById('f').click()")
        poll("picker reopens") { pickerOpen() }
        device.pressBack()
        poll("second cancel clean") { !pickerOpen() && vm.pendingFileRequest == null }
        assertTrue("phantom change after cancels", evaluate("window.__up").contains("none"))
    }

    @Test
    fun compactBaselineKeepsVideoAndContentRequests() {
        val engine = FilterEngine.build(FilterListCatalog.bundledSources())
        val page = "https://m.youtube.com/watch?v=demo"
        for (host in listOf("m.youtube.com", "www.youtube.com")) {
            for (path in listOf("pagead/interaction", "api/stats/ads?x=1", "get_midroll_info?x=2", "youtubei/v1/player/ad_break")) {
                assertTrue("missed $host/$path", engine.match("https://$host/$path", page, ResourceTypes.XHR) != null)
            }
            for (path in listOf("youtubei/v1/player?key=x", "youtubei/v1/next", "api/timedtext", "api/stats/adsense")) {
                assertTrue("blocked $host/$path", engine.match("https://$host/$path", page, ResourceTypes.XHR) == null)
            }
        }
        assertTrue(engine.match("https://rr1.googlevideo.com/videoplayback", page, ResourceTypes.MEDIA) == null)
    }

    @Test
    fun videoFilterRespondsOnlyToAvailableSkipControl() {
        load("/home", "EVO test home")
        val engine = FilterEngine.build(FilterListCatalog.bundledSources())
        val url = "https://m.youtube.com/watch?v=demo"
        val cosmetics = Cosmetics()
        fun script(on: Boolean) = cosmetics.pageScript(engine, url, on, false, videoAds = on)
        evaluate("""
            document.body.innerHTML = '<ytm-ad-slot-renderer>Ad</ytm-ad-slot-renderer>' +
              '<div id="movie_player"><button class="ytp-skip-ad-button" disabled>Skip</button></div>';
            window.skipCount = 0;
            document.querySelector('button').onclick = function(){ window.skipCount++; };
        """.trimIndent())
        // Runtime host guard must refuse localhost even with a stale YouTube URL.
        evaluate(script(true))
        val hidden = "getComputedStyle(document.querySelector('ytm-ad-slot-renderer')).display === 'none'"
        assertTrue(evaluate(hidden) == "false")
        // Keep all network traffic local. Simulate the verified origin only in this fixture.
        fun local(on: Boolean) = script(on).replace("location.protocol", "'https:'")
            .replace("location.hostname", "'m.youtube.com'")
        evaluate(local(true))
        assertTrue(evaluate(hidden) == "true")
        evaluate("document.getElementById('movie_player').className = 'ad-showing'")
        evaluate("requestAnimationFrame(function(){requestAnimationFrame(function(){window.checked = true})})")
        poll("disabled button check") { evaluate("window.checked") == "true" }
        assertTrue(evaluate("window.skipCount") == "0")
        evaluate("document.querySelector('button').disabled = false")
        poll("one skip") { evaluate("window.skipCount") == "1" }
        evaluate(local(false))
        assertTrue(evaluate(hidden) == "false")
        assertTrue(evaluate("window.skipCount") == "1")
    }
}
