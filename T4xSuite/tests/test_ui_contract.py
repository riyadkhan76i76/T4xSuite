"""Source-level regressions for UI wiring; not a substitute for Android device UI tests."""
from pathlib import Path
import ast
import contextlib
import hashlib
import io
import importlib.util
import math
import os
import re
import subprocess
import tempfile
import types
import unittest
from unittest.mock import Mock, patch
import xml.etree.ElementTree as ET
ROOT = Path(__file__).resolve().parents[1]
UI = (ROOT / 'src/dev/t4xsuite/ui/ProxyActivity.kt').read_text()
HISTORY = (ROOT / 'src/dev/t4xsuite/ui/HistoryUiController.kt').read_text()
HISTORY_HOST = UI[UI.index('    private inner class HistoryHost'):UI.index('    override fun onActivityResult(')]
HISTORY_DIALOG = HISTORY[HISTORY.index('    private fun showHistoryFilter()'):HISTORY.index('    private fun renderHistory()')]
AI_WINDOW = (ROOT / 'src/dev/t4xsuite/ai/AiWindowController.kt').read_text()
AI_VAULT = (ROOT / 'src/dev/t4xsuite/ai/AiVault.kt').read_text()
PROXY = (ROOT / 'src/dev/t4xsuite/proxy/LocalProxy.kt').read_text()
RUNTIME = (ROOT / 'src/dev/t4xsuite/proxy/ProxyRuntime.kt').read_text()
SERVICE = (ROOT / 'src/dev/t4xsuite/proxy/T4xProxyService.kt').read_text()
APP_SCOPE = (ROOT / 'src/dev/t4xsuite/proxy/AppScopeStore.kt').read_text()
LIQUID = (ROOT / 'src/dev/t4xsuite/ui/LiquidUi.kt').read_text()
HUB_UI = (ROOT / 'src/dev/t4xsuite/ui/HubUiController.kt').read_text()
REPEATER_STARTER_BLOCK = '            setOnClickListener {\n                if (text.isEmpty()) {\n                    setText("GET https://example.com/ HTTP/1.1\\r\\nHost: example.com\\r\\n\\r\\n")\n                    setSelection(text.length)\n                }\n            }\n'
OBSIDIAN_TOP_BACKGROUND = '            background = android.graphics.drawable.GradientDrawable().apply {\n                setColor(0xFF080A0E.toInt())\n                cornerRadius = liquid.dim("panel_radius").toFloat()\n                setStroke(dp(1), 0xFF232B38.toInt())\n            }\n'
PICKER_LOADING_UI = '        val spinnerView = object : ImageView(this) {\n            private var rotationAnimator: ObjectAnimator? = null\n            fun stopRotation() {\n                rotationAnimator?.cancel()\n                rotationAnimator = null\n            }\n            private fun syncRotation() {\n                if (!isAttachedToWindow || !isShown || windowVisibility != View.VISIBLE || !LiquidMotion.enabled(this)) {\n                    stopRotation()\n                } else if (rotationAnimator == null) {\n                    rotationAnimator = ObjectAnimator.ofFloat(this, View.ROTATION, 0f, 360f).apply {\n                        duration = 900L\n                        interpolator = LinearInterpolator()\n                        repeatCount = ValueAnimator.INFINITE\n                        start()\n                    }\n                }\n            }\n            override fun onAttachedToWindow() { super.onAttachedToWindow(); syncRotation() }\n            override fun onDetachedFromWindow() { stopRotation(); super.onDetachedFromWindow() }\n            override fun onVisibilityChanged(changedView: View, visibility: Int) {\n                super.onVisibilityChanged(changedView, visibility)\n                syncRotation()\n            }\n            override fun onWindowVisibilityChanged(visibility: Int) {\n                super.onWindowVisibilityChanged(visibility)\n                syncRotation()\n            }\n        }.apply {\n            setImageResource(resources.getIdentifier("ic_liquid_spinner", "drawable", packageName))\n            imageTintList = android.content.res.ColorStateList.valueOf(0xFFD6B56D.toInt())\n            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO\n        }\n        val loading = liquid.column().apply {\n            gravity = Gravity.CENTER\n            setPadding(0, dp(36), 0, dp(36))\n            addView(spinnerView, LinearLayout.LayoutParams(dp(32), dp(32)))\n            addView(text("Loading installed apps...", 12, 0xFF8E9BAE.toInt()), layout(top = 10).apply { width = CONTENT })\n        }\n        content.addView(loading, layout())\n        fun stopLoading() {\n            spinnerView.stopRotation()\n            loading.visibility = View.GONE\n        }\n        val status = text("", 12, p.secondary)\n'

def palette(path):
    return {item.attrib["name"]: item.text for item in ET.parse(ROOT / path).getroot()}

def contrast(a, b):
    def luminance(value):
        channels = [int(value[index:index + 2], 16) / 255 for index in (1, 3, 5)]
        channels = [v / 12.92 if v <= .04045 else ((v + .055) / 1.055) ** 2.4 for v in channels]
        return sum(v * weight for v, weight in zip(channels, (.2126, .7152, .0722)))
    values = sorted((luminance(a), luminance(b)))
    return (values[1] + .05) / (values[0] + .05)

def composite(foreground, background):
    alpha = int(foreground[1:3], 16) / 255 if len(foreground) == 9 else 1
    foreground, background = foreground[-6:], background[-6:]
    return "#" + "".join(f"{round(int(foreground[i:i + 2], 16) * alpha + int(background[i:i + 2], 16) * (1 - alpha)):02X}"
                         for i in (0, 2, 4))

def validate_vector_path(data):
    """Check Android command/float groups; SVG's concatenated arc flags are invalid here."""
    arity = dict(M=2, L=2, H=1, V=1, C=6, S=4, Q=4, T=2, A=7, Z=0)
    number = re.compile(r'[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?')
    commands = list(re.finditer(r'([a-df-zA-DF-Z])([^a-df-zA-DF-Z]*)', data))
    if not commands or data[:commands[0].start()].strip() or commands[0][1] not in 'Mm':
        raise ValueError('Path must begin with moveto')
    for match in commands:
        command, body = match.groups()
        size = arity.get(command.upper())
        if size is None:
            raise ValueError(f'Unknown path command {command}')
        tokens = list(number.finditer(body))
        end = 0
        for token in tokens:
            if body[end:token.start()].strip(' ,\t\r\n'):
                raise ValueError(f'Invalid float syntax in {command}')
            value = float(token[0])
            if not math.isfinite(value) or abs(value) > 3.4028234663852886e38:
                raise ValueError(f'Non-finite Android float in {command}')
            end = token.end()
        if body[end:].strip(' ,\t\r\n'):
            raise ValueError(f'Invalid trailing syntax in {command}')
        if (size == 0 and tokens) or (size and (not tokens or len(tokens) % size)):
            raise ValueError(f'{command} needs groups of {size} floats; found {len(tokens)}')
        if command.upper() == 'A':
            for offset in range(0, len(tokens), 7):
                for index in (offset + 3, offset + 4):
                    flag = tokens[index]
                    # Whitespace or a comma must separate flags from preceding numbers.
                    gap = body[tokens[index - 1].end():flag.start()]
                    if flag[0] not in ('0', '1') or not gap or gap.strip(' ,\t\r\n'):
                        raise ValueError('Arc flags must be separate 0 or 1 tokens')

class UiContracts(unittest.TestCase):

    def test_all_vector_drawable_paths_have_android_compatible_float_groups(self):
        android = '{http://schemas.android.com/apk/res/android}'
        paths = 0
        for file in sorted((ROOT / 'res/drawable').glob('*.xml')):
            for node in ET.parse(file).getroot().iter():
                data = node.get(android + 'pathData')
                if data is not None:
                    with self.subTest(file=file.name, path=paths):
                        validate_vector_path(data)
                    paths += 1
        self.assertGreater(paths, 0)

    def test_vector_path_validator_catches_runtime_arc_and_command_failures(self):
        for data in ('M0,0a3.24 3.24 0 01-1.407 2.127', 'M0 0A7 7 0 008.14 15',
                     'M0 0a4 4 0 010-2.68', 'M0 0a7 7 0 000 6.286',
                     'M0 0a7 7 0 10-2-3', 'M0 0a7 7 0 11-2-3',
                     'M0 0A7 7 0 0 1 1 1 7 7 0 01-2-3',
                     'M0 0A7 7 0 00 1 1 1', 'M0 0L1', 'M0 0C1 2 3 4 5',
                     'M0 0a7 7 0 2 0 1 1', 'M0 0R1 2', 'M0 0LNaN 1',
                     'M0 0L1e999 1', 'M0 0Z1', 'L0 0', 'M0 0L1/2'):
            with self.subTest(invalid=data), self.assertRaises(ValueError):
                validate_vector_path(data)
        for data in ('M0 0a7 7 0 0,1 -2,-3', 'M0 0A7 7 0 1 0 1 1 7 7 0 0 1 2 3',
                     'm.1-.2c1e-3 2 3 4 5 6s1 2 3 4q1 2 3 4t1 2h1v2z'):
            with self.subTest(valid=data):
                validate_vector_path(data)

    def test_engine_vectors_preserve_supplied_artwork_and_remove_inputs(self):
        android = '{http://schemas.android.com/apk/res/android}'
        expected = {
            'google': ('16', ['#4285F4', '#34A853', '#FBBC05', '#EA4335'], 'd4138ddb0cd6eb4f3cfc31fb781375ba73b730ed2ef0bee563a09364869f9df6'),
            'brave': ('24', ['#FB542B'], '87c57826e1fe6acbae1571d0e2d9c5ffe7d9422f3179c2dd247b41e18876a186'),
            'duckduckgo': ('24', ['#DE5833'], 'e107f1cc3c051d67b04a051fd47aac095ec61df79760e7e59c545fac8d6c94f5'),
        }
        for engine, (viewport, colors, digest) in expected.items():
            vector = ET.parse(ROOT / f'res/drawable/ic_engine_{engine}.xml').getroot()
            self.assertEqual(vector.tag, 'vector')
            for dimension in ('width', 'height'):
                self.assertEqual(vector.attrib[android + dimension], '16dp' if engine == 'google' else '18dp')
            for dimension in ('viewportWidth', 'viewportHeight'):
                self.assertEqual(vector.attrib[android + dimension], viewport)
            self.assertEqual([p.attrib[android + 'fillColor'] for p in vector], colors)
            self.assertEqual(hashlib.sha256('\n'.join(p.attrib[android + 'pathData'] for p in vector).encode()).hexdigest(), digest)
            self.assertTrue(all(p.tag == 'path' for p in vector))
        for filename in ('new.svg', 'brave.svg', 'duckduckgo.svg'):
            self.assertFalse((ROOT / filename).exists())

    def test_browser_engine_selector_geometry_accessibility_and_owned_dialog(self):
        chip = LIQUID[LIQUID.index('    fun browserEngineChip('):LIQUID.index('    fun browserRefreshChip(')]
        for token in ('text("▾", 12', 'minWidth = dp(48); minHeight = dp(48)',
                      'setPadding(dp(8), 0, dp(8), 0)', '0, dp(9), 0, dp(9)',
                      'shape(0xFF0F141D.toInt(), 14, 0xFF232B38.toInt())'):
            self.assertIn(token, chip)
        helper = UI[UI.index('    private fun updateSearchEngineChip('):UI.index('    private fun pruneNonGoogleCookiesOnLaunch(')]
        for token in ('icon.setBounds(0, 0, dp(15), dp(15))', 'compoundDrawableTintList = null',
                      'contentDescription = "Search engine: ${selectedSearchEngine.label}"',
                      'SearchEngine.values().forEach', 'minimumHeight = dp(48)',
                      'LinearLayout.LayoutParams(dp(18), dp(18))', 'imageTintList = null',
                      'text("✓", 18, 0xFFD6B56D.toInt())', 'selectedSearchEngine = engine',
                      'updateSearchEngineChip()', 'dialog.dismiss()', 'toolDialogs.add(dialog)',
                      'dialog.setOnDismissListener { toolDialogs.remove(dialog) }'):
            self.assertIn(token, helper)
        metadata = UI[UI.index('        val browserIdentity ='):UI.index('        browserProgress = ProgressBar')]
        self.assertLess(metadata.index('addView(proxyStatus,'), metadata.index('addView(engineChip,'))
        self.assertIn('marginStart = dp(6)', metadata)
        self.assertIn('maxOf(dp(48), textWidth(engineChip))', metadata)

    def test_browser_keywords_use_selected_engine_and_keep_direct_authorities(self):
        engines = UI[UI.index('    private enum class SearchEngine'):UI.index('    private var browserEngine:')]
        for token in ('GOOGLE("Google", "ic_engine_google", "https://www.google.com/search?q=")',
                      'DUCKDUCKGO("DuckDuckGo", "ic_engine_duckduckgo", "https://duckduckgo.com/?q=")',
                      'BRAVE("Brave", "ic_engine_brave", "https://search.brave.com/search?q=")',
                      'selectedSearchEngine = SearchEngine.GOOGLE'):
            self.assertIn(token, engines)
        resolver = UI[UI.index('    private fun resolveBrowserInput('):UI.index('    private fun navigate()')]
        for token in ('authority.startsWith("[")', 'java.net.URI("https://$input")',
                      'uri.host.removeSurrounding("[", "]") == "::1"', 'host == "localhost"',
                      'val isIpv4', 'val isDomain', 'authority.contains(\'@\')',
                      'selectedSearchEngine.searchUrl + URLEncoder.encode(input, "UTF-8")'):
            self.assertIn(token, resolver)
        self.assertIn('action != EditorInfo.IME_ACTION_SEARCH', UI)
        self.assertNotIn('addJavascriptInterface', UI)

    def test_launch_cookie_pruning_is_fresh_only_scoped_allowlisted_and_epoch_guarded(self):
        self.assertIn('if (state == null) pruneNonGoogleCookiesOnLaunch()', UI)
        prune = UI[UI.index('    private fun pruneNonGoogleCookiesOnLaunch('):UI.index('    private fun resolveBrowserInput(')]
        names = re.search(r'val preservedNames = setOf\((.*?)\)', prune, re.S).group(1)
        self.assertEqual(set(re.findall(r'"([^"]+)"', names)), {
            'NID', 'AEC', 'SOCS', 'CONSENT', '__Secure-ENID', '__Secure-1PSID', '__Secure-3PSID',
            '1P_JAR', 'DV', 'OTZ', 'SID', 'HSID', 'SSID', 'APISID', 'SAPISID', 'OGPC', 'OGP'})
        origins = re.search(r'val origins = listOf\((.*?)\)', prune, re.S).group(1)
        self.assertEqual(re.findall(r'"([^"]+)"', origins), ['https://www.google.com',
            'https://accounts.google.com', 'https://consent.google.com', 'https://www.gstatic.com'])
        ordered = ('enqueueBrowserCookieWork { done ->', 'cookies.getCookie(origin)', 'cookies.removeAllCookies {',
                   'if (browserCookieEpoch.get() == epoch)', 'cookies.setCookie(', 'cookies.flush()')
        self.assertEqual([prune.index(t) for t in ordered], sorted(prune.index(t) for t in ordered))
        for token in ('synchronized(browserCookieLock)', 'name in preservedNames', 'pair.indexOf(\'=\')',
                      '; Domain=.google.com', '; SameSite=None; Secure; Path=/',
                      'finally {\n                        done()'):
            self.assertIn(token, prune)
        reset = UI[UI.index('    private fun confirmBrowserDataReset('):UI.index('    private fun showObsidianConfirmDialog(')]
        self.assertLess(reset.index('browserCookieEpoch.incrementAndGet()'), reset.index('webView.stopLoading()'))
        clear = UI[UI.index('    private fun clearAfterBlank('):UI.index('    private fun finishBrowserDataReset(')]
        self.assertNotIn('setCookie(', clear)
        self.assertIn('enqueueBrowserCookieWork { done ->', clear)
        queue = UI[UI.index('        private fun enqueueBrowserCookieWork('):UI.index('    // Retained workspace:')]
        for token in ('browserCookiePending.incrementAndGet()', 'browserCookieQueue.addLast(work)',
                      'browserCookieQueue.size == 1', 'completed.compareAndSet(false, true)',
                      'browserCookieQueue.removeFirst()', 'browserCookiePending.decrementAndGet()',
                      'try { work(done) } catch (_: Exception) { done() }'):
            self.assertIn(token, queue)
        for start, end in (('    private fun startBrowserProxy(', '    private fun installWebProxy('),
                           ('    private fun navigate()', '    private fun isBrowserEmptyPage()'),
                           ('    private fun refreshBrowserPage()', '    private fun inspectBrowserSource()')):
            self.assertIn('browserCookiePending.get() > 0', UI[UI.index(start):UI.index(end)])

    def test_fuzz_bridge_is_dialog_owned_and_saf_wordlists_stay_native(self):
        for token in ('@JavascriptInterface fun fuzz(configJson: String)', '@JavascriptInterface fun pickWordlistFile()',
                      '@JavascriptInterface fun getAppInfo()', '@JavascriptInterface fun draftToRepeater(',
                      'getPackageInfo(activity.packageName, 0)', 'info?.versionName ?: "1.6.0"',
                      'info?.longVersionCode ?: 16L', 'CompletableFuture<Uri?>()', 'result.complete(null)',
                      'scope.resources.register', 'scope.wordlist = null', 'scope.wordlist = id to parsed',
                      'parsed.words.take(50)', 'HubEngine.readFuzzWordlist(it, scope.resources)',
                      'fuzzToken?.cancel()', 'action == "poll"', 'action == "cancel"'):
            self.assertIn(token, HUB_UI)
        picker = HUB_UI[HUB_UI.index('@JavascriptInterface fun pickWordlistFile()'):HUB_UI.index('/** Default is synchronous;')]
        self.assertIn('Looper.myLooper() != Looper.getMainLooper()', picker)
        self.assertIn('addCategory(Intent.CATEGORY_OPENABLE); type = "text/plain"', picker)
        self.assertIn('bridgeWorker(scope)', picker)
        self.assertNotIn('add("words"', picker)
        self.assertIn('HubUiController.WORDLIST_REQUEST', UI)
        runner = HUB_UI[HUB_UI.index('private fun showHtmlAppRunner'):HUB_UI.index('private inner class HtmlAppBridge')]
        for token in ('request.hasGesture()', 'request?.isForMainFrame == true', 'Intent.ACTION_VIEW',
                      'https://github.com/tausifzaman/T4xSuite/releases/latest',
                      'https://raw.githubusercontent.com/danielmiessler/SecLists/master/Discovery/Web-Content/raft-medium-directories.txt'):
            self.assertIn(token, runner)
        self.assertNotIn('addJavascriptInterface', UI)

    def test_match_replace_placement_editor_and_private_live_store(self):
        page = UI[UI.index('    private fun buildProxyPage()'):UI.index('    private fun matchReplaceButton(')]
        self.assertLess(page.index('config.addView(proxyCard'), page.index('config.addView(buildMatchReplaceCard()'))
        self.assertIn('request.addView(pausedRows', page)
        self.assertNotIn('config.addView(pausedRows', page)
        editor = UI[UI.index('    private fun showMatchReplaceEditor('):UI.index('    private inner class HistoryHost')]
        for token in ('MatchReplaceType.entries', 'android.widget.Spinner', 'android.widget.CheckBox',
                      'MatchReplaceEngine.validateRule(rule)', 'MatchReplaceEngine.validateRules(updated)',
                      'toolDialogs.add(dialog)', 'toolDialogs.remove(dialog)', 'SOFT_INPUT_ADJUST_RESIZE',
                      '"Save Rule"', '"Regex match"', '0xFF0F141D.toInt()', '0xFF232B38.toInt()'):
            self.assertIn(token, editor)
        selector = editor[editor.index('val spinner ='):editor.index('        fun field(')]
        for token in ('setPaddingRelative(dp(10), 0, dp(36), 0)', 'val typeSelector = FrameLayout(this)',
                      'addView(spinner, FrameLayout.LayoutParams(MATCH, CONTENT))',
                      'text("▾", 14, 0xFFD6B56D.toInt())', 'View.IMPORTANT_FOR_ACCESSIBILITY_NO',
                      'dp(14), dp(14), Gravity.END or Gravity.CENTER_VERTICAL', 'marginEnd = dp(14)',
                      'form.addView(typeSelector, layout(top = 4))'):
            self.assertIn(token, selector)
        self.assertNotIn('setOnClickListener', selector)  # Decorative arrow must not steal Spinner taps.
        for token in ('@Volatile private var matchReplaceRules', '"t4x_match_replace", Context.MODE_PRIVATE',
                      '!prefs.contains("initialized")', 'Gson().toJson', 'MatchReplaceEngine.validateRules',
                      'localProxy?.matchReplaceRules = snapshot', 'Collections.unmodifiableList',
                      'fun toggleMatchReplaceRule', 'fun deleteMatchReplaceRule'):
            self.assertIn(token, RUNTIME)
        request_reader = PROXY[PROXY.index('    private fun readRequest('):PROXY.index('    private fun canonicalRequest(')]
        self.assertLess(request_reader.index('MatchReplaceEngine.applyRequestRules(parsed'), request_reader.index('val manual ='))
        self.assertLess(request_reader.index('val manual ='), request_reader.index('readUpload(input, upload)'))
        self.assertIn('return Inbound(MatchReplaceEngine.applyRequestRules(complete, rules), keepAlive = permitsKeepAlive(parsed.raw))', request_reader)
        self.assertLess(PROXY.index('val modified = MatchReplaceEngine.applyResponseRules(lines.first(), ruleFields, body'), PROXY.index('val response = InterceptedResponse(row, canonical,'))

    def test_proxy_subtabs_match_hub_pills_and_preserve_queue_cards(self):
        page = UI[UI.index('    private fun buildProxyPage()'):UI.index('    private fun showInterceptRules()')]
        for token in ('ProxySection.entries', 'marginEnd = dp(6)', 'FrameLayout.LayoutParams(MATCH, dp(38), Gravity.CENTER)',
                      'minimumHeight = dp(48)', 'dp(20).toFloat()', 'HubUiController.HubSurface',
                      'duration = 200L', 'AccelerateDecelerateInterpolator()', 'LiquidMotion.enabled(pill.target)',
                      '0xCC0E1219.toInt()', '0xFF111318.toInt()', '0x26D6B56D', '0x66D6B56D',
                      '0xFFC5D0DC.toInt()', '0xFFD6B56D.toInt()', 'view.visibility = if (item == section)',
                      'val sitemap = buildSitemapPage()'):
            self.assertIn(token, page)
        select = page[page.index('    private fun selectProxySection('):page.index('    private fun paintProxyPill(')]
        for forbidden in ('removeAllViews', 'pauseCards.clear()', 'buildProxyPage()', 'setText('):
            self.assertNotIn(forbidden, select)
        self.assertIn('private var proxySection = ProxySection.CONFIG', UI)
        callbacks = UI[UI.index('    override fun waiting(request:'):UI.index('    private fun build', UI.index('    override fun waiting(request:'))]
        self.assertEqual(callbacks.count('selectProxySection(ProxySection.REQUEST); select(Route.PROXY)'), 2)
        render = UI[UI.index('    private fun renderPaused()'):UI.index('    /** Display only: never shorten')]
        for token in ('caption.text = "Request ($count)"', 'button?.isEnabled = count > 0',
                      'button?.alpha = if (count > 0) 1f else .4f', 'proxy.getInterceptRules().enabled'):
            self.assertIn(token, render)
        self.assertLess(page.index('matchReplaceButton("Intercept Rules")'), page.index('matchReplaceButton("Drop All"'))
        self.assertLess(page.index('matchReplaceButton("Drop All"'), page.index('matchReplaceButton("Forward All"'))
        self.assertIn('proxy.resolveAllPaused(drop = true)', page)
        self.assertIn('proxy.resolveAllPaused(drop = false)', page)

    def test_intercept_rules_editor_private_snapshot_and_shared_bulk_lock(self):
        editor = UI[UI.index('    private fun showInterceptRules()'):UI.index('    private fun matchReplaceButton(')]
        for token in ('"Enable intercept rules"', 'InterceptScope.entries', 'InterceptPatternMode.entries',
                      '"Include URL / host patterns"', '"Exclude URL / host patterns"',
                      '"Include extensions"', '"Exclude extensions"', '"Reset static defaults"',
                      'InterceptRuleConfig.DEFAULT_STATIC_EXTENSIONS', '"MIME types"', '"Custom MIME types (supports *)"',
                      '"GET", "POST", "PUT", "PATCH", "DELETE"', 'listOf("ALL")',
                      'config.validate()', 'proxy.saveInterceptRules(applicationContext, config)',
                      'toolDialogs.add(dialog)', 'toolDialogs.remove(dialog)', 'SOFT_INPUT_ADJUST_RESIZE'):
            self.assertIn(token, editor)
        for token in ('"t4x_intercept_rules", Context.MODE_PRIVATE', 'Gson().fromJson(json, InterceptRuleConfig::class.java).snapshot()',
                      'val snapshot = config.snapshot()', 'localProxy?.interceptRules = snapshot'):
            self.assertIn(token, RUNTIME)
        bulk = PROXY[PROXY.index('    fun resolveAllPaused('):PROXY.index('    private fun removePendingResponse(')]
        for token in ('synchronized(requestQueueLock)', 'val requests = pending.toList()',
                      'val responses = pendingResponses.toList()', 'requestQueueSequence = 0',
                      'requests.forEach', 'responses.forEach'):
            self.assertIn(token, bulk)
        self.assertIn('interceptRules.matches(original.method, original.target,', PROXY)
        self.assertIn('interceptRules.matches(method, row.target, row.responseMime, response = true)', PROXY)
        self.assertIn('decisionLock = requestQueueLock, onResolved = ::removePendingResponse', PROXY)
        model = (ROOT / 'src/dev/t4xsuite/proxy/ProxyModel.kt').read_text()
        response = model[model.index('class InterceptedResponse('):model.index('sealed interface ResponseDecision')]
        self.assertLess(response.index('onResolved(this)'), response.index('answer.complete(decision)'))

    def test_browser_has_explicit_viewport_and_start_page(self):
        self.assertIn("contentFrame.addView(browser, FrameLayout.LayoutParams(MATCH, MATCH))", UI)
        self.assertIn("val browserViewport = liquid.browserViewport(webView)", UI)
        self.assertIn("browser.addView(browserViewport, LinearLayout.LayoutParams(MATCH, 0, 1f)", UI)
        start = UI[UI.index('webView.loadDataWithBaseURL("about:blank"'):UI.index('val proxyPage = buildProxyPage()')]
        for token in (
                'html,body{background:transparent!important}',
                'min-height:80vh;display:flex;flex-direction:column;justify-content:center;align-items:center;text-align:center;padding:20px',
                'background:rgba(15,20,29,.74);border:1px solid rgba(214,181,109,.30);border-radius:14px',
                'width:42px;height:42px', 'width="42" height="42" viewBox="0 0 24 24" fill="#D6B56D"',
                'svgrepo-474090', 'Saeedworks, CC Attribution', '<h1>T4X BROWSER</h1>',
                'Private · Intercept-Ready · Non-Root',
                'width:100%;max-width:340px;margin-top:22px;background:rgba(15,20,29,.82);border:1px solid #263040;border-radius:14px;padding:13px 16px;display:flex;align-items:center',
                '<span class="search-label">Tap anywhere to search or enter URL......</span>',
                '.search-label{font-size:13px;line-height:1.3;color:#C5D0DC;white-space:nowrap}',
                'margin-top:14px;display:flex;gap:8px;flex-wrap:wrap;justify-content:center',
                'background:rgba(15,20,29,.68);border:1px solid #232B38;border-radius:999px;padding:5px 11px;font-size:11px;line-height:1.2;color:#9AA7B8',
                'id="js-status">Checking JS...</span>', 'Authorized Testing Only',
                "document.getElementById('js-status').textContent='JS Engine Ready'",
                "document.getElementById('js-dot').style.background='#76C182'"):
            self.assertIn(token, start)
        for old in ('T4X OBSIDIAN / BROWSER', 'Your testing browser is ready.',
                    'Tap here to enter an HTTP or HTTPS address above',
                    'Proxy controls and paused requests', 'class="scheme"', '.scheme{',
                    'padding-right:6px', '>HTTPS</span>'):
            self.assertNotIn(old, start)
        self.assertIn("val frame = contentFrame ?: return", UI)

    def test_javascript_and_dom_storage_are_explicitly_enabled(self):
        self.assertIn("javaScriptEnabled = true", UI)
        self.assertIn("domStorageEnabled = true", UI)
        self.assertNotIn("addJavascriptInterface", UI)

    def test_interception_is_inline_not_a_modal(self):
        start = UI.index("private fun renderPaused()")
        end = UI.index("private fun sendRepeaterRequest()")
        inline = UI[start:end]
        self.assertNotIn("AlertDialog", inline)
        self.assertIn('liquid.cardTextButton("Edit")', inline)
        self.assertIn('liquid.cardTextButton("Forward"', inline)
        self.assertIn("pauseCards[key] = card", inline)
        self.assertNotIn("showIntercept(", UI)
        self.assertNotIn("showResponseIntercept(", UI)

    def test_request_queue_uses_fifo_models_and_stable_keys_with_request_only_header_numbers(self):
        render = UI[UI.index('    private fun renderPaused()'):UI.index('    /** Display only: never shorten the capture')]
        for token in ('val requests = proxy.pending()', 'visibleRequests.forEach { request ->',
                      'val key = "request:${request.exchange.id}"', 'if (key !in pauseCards)',
                      'interceptionCard(request.exchange, request.rawRequest, false, request.queueNumber)',
                      'pauseCards[key] = card', 'rows.addView(card, layout(top = 12))',
                      'val key = "response:${response.exchange.id}"', 'interceptionCard(response.exchange, response.rawResponse, true)'):
            self.assertIn(token, render)
        self.assertIn('HttpMessageEditor.request(edited, request.rawRequest)', render)

        self.assertNotIn('request.exchange.request', render)
        card = UI[UI.index('    private fun interceptionCard('):UI.index('    private fun sendRepeaterRequest()')]
        self.assertIn('val preview = ScrollView(this)', card)
        self.assertIn('else raw, 12, colors().foreground)', card)
        self.assertIn('setText(if (editorsPopulated) raw else "")', card)
        for forbidden in ('sorted', 'reversed', 'addView(card, 0', 'removeAllViews', 'setText(', 'setSelection(', 'requestFocus('):
            self.assertNotIn(forbidden, render)
        header = UI[UI.index('    private fun interceptionCard('):UI.index('        card.addView(text(interceptTargetLabel(')]
        self.assertLess(header.index('"REQUEST · PENDING"'), header.index('if (!response && queueNumber != null)'))
        for token in ('text("#$queueNumber", 12, colors().gold)', 'setSingleLine(true)',
                      'setPadding(dp(8), dp(3), dp(8), dp(3))',
                      'liquid.shape(0xFF1E242D.toInt(), 10, 0xFF3A3424.toInt())',
                      'LinearLayout.LayoutParams(0, CONTENT, 1f)', 'marginStart = dp(8)',
                      'contentDescription = "Pending request #$queueNumber"'):
            self.assertIn(token, header)
        self.assertNotIn('requestQueueSequence', UI)
        self.assertIn('private var requestQueueSequence = 0', PROXY)
        self.assertIn('synchronized(requestQueueLock) { pending.toList() }', PROXY)
        model = (ROOT / 'src/dev/t4xsuite/proxy/ProxyModel.kt').read_text()
        request = model[model.index('class InterceptedRequest('):model.index('sealed interface Decision')]
        self.assertIn('val queueNumber: Int', request)
        self.assertIn('synchronized(decisionLock)', request)
        self.assertLess(request.index('onResolved(this)'), request.index('answer.complete(decision)'))

    def test_response_queue_projects_immutable_snapshot_on_worker_and_forwards_original_unless_changed(self):
        render = UI[UI.index('    private fun renderPaused()'):UI.index('    private fun interceptionCard(')]
        self.assertIn('interceptionCard(response.exchange, response.rawResponse, true)', render)
        self.assertNotIn('response.exchange.responseBody', render)
        card = UI[UI.index('    private fun interceptionCard('):UI.index('    private fun sendRepeaterRequest(')]
        for token in ('toolWorker.execute', 'HttpMessageEditor.interceptedResponse(raw, exchange.method)',
                      'previewText.text = it.preview', 'editor.setText(it.editorText)', 'initialEditorText = editor.text.toString()',
                      'projection).forward(edited)', 'Paused response preview', 'Paused response editor',
                      'pauseCards["response:${exchange.id}"] !== card', 'editor.keyListener = null'):
            self.assertIn(token, card)
        self.assertIn('if (edited == null) response.continueOriginal()', render)

    def test_history_replay_does_not_require_a_response(self):
        self.assertIn('if (exchange.request.isNotBlank() && exchange.method != "CONNECT")', HISTORY)
        self.assertIn('liquid.historyCardButton("Send to Repeater")', HISTORY)
        self.assertNotIn('if (exchange.isHttps || exchange.request.isBlank())', UI + HISTORY)

    def test_history_filter_is_a_raw_dark_red_fontawesome_icon_in_the_heading_row(self):
        page = HISTORY[HISTORY.index('    private fun buildHistoryPage()'):HISTORY.index('    /** Session-local display predicate')]
        for fragment in ('header.addView(text("History", 21, colors().foreground)',
                         'typeface = Typeface.DEFAULT_BOLD', 'includeFontPadding = false',
                         'gravity = Gravity.CENTER_VERTICAL', 'LinearLayout.LayoutParams(0, dp(48), 1f)',
                         'isAccessibilityHeading = true', 'android.widget.ImageButton(this)',
                         '"ic_liquid_filter"', 'icon.setTint(0xFFB83B37.toInt())', 'minimumWidth = dp(48)',
                         'minimumHeight = dp(48)', 'contentDescription = "Filter history"',
                         'header.addView(filter, LinearLayout.LayoutParams(dp(48), dp(48))',
                         'setOnClickListener { showHistoryFilter() }'):
            self.assertIn(fragment, page)
        self.assertNotIn('Captured traffic / newest first', page)
        self.assertNotIn('actionButton("Filter', page)
        button = page[page.index('val filter ='):page.index('header.addView(filter,')]
        self.assertIn('background = null', button)
        self.assertIn('scaleType = ImageView.ScaleType.CENTER', button)
        self.assertNotIn('buttonBackground(', button)
        self.assertNotIn('colors().error', button)
        ns = '{http://schemas.android.com/apk/res/android}'
        path = ROOT / 'res/drawable/ic_liquid_filter.xml'
        vector = ET.parse(path).getroot()
        self.assertEqual([vector.get(ns + key) for key in ('width', 'height', 'viewportWidth', 'viewportHeight')],
                         ['22dp', '22dp', '24', '24'])
        group = vector.find('group')
        self.assertEqual(float(group.get(ns + 'scaleX')), 24 / 512)
        self.assertEqual(group.get(ns + 'scaleX'), group.get(ns + 'scaleY'))
        shape = group.find('path')
        self.assertEqual(shape.get(ns + 'fillColor'), '#FFFFFFFF')
        self.assertEqual(shape.get(ns + 'pathData'),
                         'M3.9 54.9C10.5 40.9 24.5 32 40 32l432 0c15.5 0 29.5 8.9 36.1 22.9s4.6 30.5-5.2 42.5L320 320.9 320 448c0 12.1-6.8 23.2-17.7 28.6s-23.8 4.3-33.5-3l-64-48c-8.1-6-12.8-15.5-12.8-25.6l0-79.1L9 97.3C-.7 85.4-2.8 68.8 3.9 54.9z')
        self.assertFalse(any('stroke' in key for key in shape.attrib))
        for token in ('6.7.2/svgs/solid/filter.svg', 'CC BY 4.0', 'fa-solid fa-filter'):
            self.assertIn(token, path.read_text())
        self.assertIn('`res/drawable/ic_liquid_filter.xml`', (ROOT / 'architecture.md').read_text())

    def test_history_filter_dialog_previews_live_and_never_deletes_captures(self):
        dialog = HISTORY_DIALOG
        for label in ('Include URL / Domain patterns', 'Exclude URL / Domain / Endpoint patterns',
                      'Custom Excluded Extensions', 'Include', 'Exclude', 'Mime', 'Code', 'Hide',
                      'JS', 'JSON', 'GRAPHQL', '1xx', '2xx', '3xx', '4xx', '5xx',
                      'Images', 'Trackers', 'Fonts', 'CSS', 'CONNECT tunnels', 'Media', 'HTML'):
            self.assertIn('"' + label + '"', dialog)
        for fragment in ('setNegativeButton("Cancel", null)', 'setNeutralButton("Reset", null)', 'setPositiveButton("Apply", null)',
                         'addTextChangedListener(watcher)', 'setOnClickListener { chip.selected = !chip.selected',
                         'android.graphics.drawable.InsetDrawable(shape, 0, dp(8), 0, dp(8))', 'setStroke(dp(1)',
                         'renderHistory()', 'historyFilterPreview?.text = "Updating matches… · history retained"',
                         'historyFilter = original', 'applied = true', 'LengthFilter(4096)', 'SOFT_INPUT_ADJUST_RESIZE',
                         'setBackgroundDrawable(round(0xFF0F141D.toInt(), 22)'):
            self.assertIn(fragment, dialog)
        render = HISTORY[HISTORY.index('    private fun renderHistory()'):HISTORY.index('    /** Stable timeline rows')]
        for fragment in ('filter.matches(filterExchange)', 'formatHistoryCounter(page.size, history.size, proxy.historyBytes()',
                         'history.map { it.id }', 'convertView?.tag as? HistoryViewHolder ?: HistoryViewHolder()',
                         'holder.bindRow(position, exchange)', 'No matching traffic', 'return holder.root'):
            self.assertIn(fragment, render)
        self.assertIn('resetView(root)', HISTORY)
        self.assertIn('resetView(card)', HISTORY)
        for forbidden in ('proxy.clearHistory(', 'proxy.stop(', 'proxy.start(', 'proxy.set', 'newCall(', 'loadUrl(', 'removeAllViews('):
            self.assertNotIn(forbidden, dialog + render)

    def test_history_counter_only_shows_matching_for_search_or_nondefault_filter(self):
        page = HISTORY[HISTORY.index('    private fun buildHistoryPage()'):HISTORY.index('    private fun resetHistoryPage(')]
        self.assertIn('historyCount = text(formatHistoryCounter(0, 0, 0)', page)
        render = HISTORY[HISTORY.index('    private fun applyHistoryRender('):HISTORY.index('    /** Stable timeline rows')]
        self.assertIn('historyCount?.text = formatHistoryCounter(page.size, history.size, proxy.historyBytes(),\n'
                      '            historyQuery, historyFilter != HistoryFilter() || historyProtocol != "All")', render)
        self.assertIn('historyFilterPreview?.text = "$visibleCount / ${history.size} matching · history retained"', render)
        self.assertIn('visibleCount > page.size || page.size == visibleHistoryLimit', render)
        self.assertNotIn(' · filtered', render)
        model = (ROOT / 'src/dev/t4xsuite/proxy/ProxyModel.kt').read_text()
        counter = model[model.index('internal fun formatHistoryCounter('):model.index('/** Oldest-first ring.')]
        self.assertIn('query.isNotBlank() || hasFilter', counter)
        self.assertIn('"$shownCount / $retainedCount matching · " else ""', counter)
        self.assertIn('"$retainedCount / 10,000 retained · "', counter)
        self.assertIn('String.format(Locale.ROOT, "%.1f / 48 MiB"', counter)

    def test_history_empty_notice_is_transparent_single_line_and_scoped(self):
        page = HISTORY[HISTORY.index('    private fun buildHistoryPage()'):HISTORY.index('    private fun resetHistoryPage(')]
        empty = page[page.index('        historyEmpty ='):page.index('        content.addView(historyEmpty,')]
        for token in ('text("No traffic yet · Start proxy to capture traffic", 12, colors().secondary)',
                      'background = null', 'textSize = 12.5f', 'maxLines = 1',
                      'ellipsize = TextUtils.TruncateAt.END', 'includeFontPadding = false'):
            self.assertIn(token, empty)
        for obsolete in ('section(', 'shape(', 'setStroke(', 'getChildAt('):
            self.assertNotIn(obsolete, empty)
        self.assertIn('content.addView(historyEmpty, controlsLayout())', page)
        render = HISTORY[HISTORY.index('    private fun applyHistoryRender('):HISTORY.index('    /** Stable timeline rows')]
        for token in ('historyEmpty?.text = when',
                      'noMatches -> "No matching traffic · Adjust or reset History filters"',
                      'proxy.running -> "Listening locally · Waiting for traffic"',
                      'else -> "No traffic yet · Start proxy to capture traffic"'):
            self.assertIn(token, render)

    def test_history_response_details_use_bounded_repeater_pretty_projection(self):
        details = HISTORY[HISTORY.index('    private fun historyExchangeDetails('):HISTORY.index('    private fun withHistoryExchange(')]
        for fragment in ('RepeaterClient.capture(', 'response.prettyText.removePrefix(response.rawHeaders)',
                         'exchange.responseBody.toString(Charsets.ISO_8859_1)',
                         'section(exchange.responseHeaders, renderedBody)',
                         '[Response body display unavailable;', 'section(historyRequestLine(exchange))'):
            self.assertIn(fragment, details)
        self.assertIn('headerText.replace("\\r\\n", "\\n") + "\\n\\n"', details)
        source = HISTORY[HISTORY.index('    private fun historyDetailSource('):HISTORY.index('    private fun historyExchangeDetails(')]
        self.assertIn('val displayHead = rawHead.replace("\\r\\n", "\\n") + "\\n\\n"', source)
        self.assertIn('WorkbenchTools.PrefixSource(displayHead, body)', source)
        self.assertIn('proxy.prettyCompressedPrefix(it, displayHead.replace("\\n", "\\r\\n")', source)
        for forbidden in ('[hidden]', 'redactHeaders(', 'setOf("authorization"'):
            self.assertNotIn(forbidden, details + source)

    def test_response_tools_dialog_is_tracked_obsidian_card(self):
        dialog = UI[UI.index('    private fun showResponseTools()'):UI.index('    private fun showExchangeTools(')]
        for fragment in ('liquid.shape(0xFF0F141D.toInt(), 14, 0xFF232B38.toInt())',
                         'setPadding(dp(18), dp(18), dp(18), dp(18))',
                         'REPEATER WORKBENCH', 'Response tools', 'Send to Decoder',
                         'Send to Comparer', 'Comparer', 'minimumHeight = dp(48)',
                         '0xFF141922.toInt(), 8, 0xFF2D3542.toInt()',
                         '0xFF080A0E.toInt(), 8, 0xFF232B38.toInt()',
                         '0, dp(7), 0, dp(7)', 'toolDialogs.add(dialog)',
                         'toolDialogs.remove(dialog)', 'Color.TRANSPARENT',
                          'withRepeaterResponseText { showDecoder(it) }',
                          'chooseCompareSlot(currentCompareSlot(it))', 'showComparer()'):
            self.assertIn(fragment, dialog)

    def test_select_apps_spinner_resource_is_exact_attributed_native_vector(self):
        path = ROOT / 'res/drawable/ic_liquid_spinner.xml'
        icon = ET.parse(path).getroot()
        android = '{http://schemas.android.com/apk/res/android}'
        self.assertEqual(icon.attrib, {android + 'width': '32dp', android + 'height': '32dp',
                                      android + 'viewportWidth': '24', android + 'viewportHeight': '24'})
        self.assertEqual([child.tag for child in icon], ['group'])
        group = icon.find('group')
        self.assertEqual(group.attrib, {android + 'scaleX': '0.046875', android + 'scaleY': '0.046875'})
        self.assertEqual([child.tag for child in group], ['path'])
        self.assertEqual(group.find('path').attrib, {
            android + 'fillColor': '#FFFFFFFF',
            android + 'pathData': 'M304 48a48 48 0 1 0 -96 0 48 48 0 1 0 96 0zm0 416a48 48 0 1 0 -96 0 48 48 0 1 0 96 0zM48 304a48 48 0 1 0 0-96 48 48 0 1 0 0 96zm464-48a48 48 0 1 0 -96 0 48 48 0 1 0 96 0zM142.9 437A48 48 0 1 0 75 369.1 48 48 0 1 0 142.9 437zm0-294.2A48 48 0 1 0 75 75a48 48 0 1 0 67.9 67.9zM369.1 437A48 48 0 1 0 437 369.1 48 48 0 1 0 369.1 437z'})
        for token in ('Font Awesome Free 6.7.2', 'fa-solid fa-spinner', 'Copyright 2024 Fonticons, Inc.',
                      '6.7.2/svgs/solid/spinner.svg', 'CC BY 4.0', 'https://creativecommons.org/licenses/by/4.0/'):
            self.assertIn(token, path.read_text())
        self.assertIn('`res/drawable/ic_liquid_spinner.xml`', (ROOT / 'architecture.md').read_text())

    def test_select_apps_loading_animation_is_scoped_gated_and_cleaned_up(self):
        picker = UI[UI.index('    private fun showTargetAppPicker()'):UI.index('    // End Phase 2 capture-scope controls.')]
        self.assertIn(PICKER_LOADING_UI, picker)
        dismiss = picker[picker.index('        dialog.setOnDismissListener {'):picker.index('        var apps =')]
        self.assertIn('stopLoading()', dismiss)
        self.assertIn('toolJobs.remove(dialog)?.cancel(true)', dismiss)
        publish = picker[picker.index('                main.post {'):]
        self.assertLess(publish.index('if (!sessionAlive.get() || !dialog.isShowing) return@post'), publish.index('stopLoading()'))
        self.assertLess(publish.index('stopLoading()'), publish.index('result.onSuccess'))
        self.assertIn('bindApps()', publish)
        self.assertIn('}.onFailure { status.text = "Could not list apps. Close and try again." }', publish)
        self.assertIn('catch (_: java.util.concurrent.RejectedExecutionException) {\n            stopLoading()', picker)
        destroy = UI[UI.index('    override fun onDestroy()'):UI.index('    override fun changed()')]
        self.assertIn('targetAppPicker?.dismiss()', destroy)
        self.assertIn('ValueAnimator.areAnimatorsEnabled()', LIQUID)

    def test_proxy_config_ends_after_certificate_card(self):
        page = UI[UI.index('    private fun buildProxyPage()'):UI.index('    private fun proxySectionPill(')]
        self.assertNotIn('Session boundaries', page)
        self.assertIn('proxySection("Certificate / HTTPS lab",', page)
        config = page[page.index('val config ='):page.index('val sitemap =')]
        self.assertTrue(config.rstrip().endswith('config.addView(certificates, layout(top = 12))'))
        self.assertIn('proxySections[ProxySection.CONFIG] = config', page)

    def test_history_split_tabs_and_slim_toggle_chips_have_live_stateful_styling(self):
        dialog = HISTORY_DIALOG
        for token in ('LinearLayout.LayoutParams(0, CONTENT, 1f)', 'showSection(true)', 'showSection(false)',
                      '0xFF162D21.toInt()', '0xFF76C182.toInt()', '0xFF2D1618.toInt()', '0xFFCC5652.toInt()',
                      '0xFF141922.toInt()', '0xFF2D3542.toInt()', '0xFFC5D0DC.toInt()',
                      'text = label; gravity = Gravity.CENTER; textSize = 12f',
                      'minHeight = dp(48); maxLines = 1; ellipsize = TextUtils.TruncateAt.END',
                      'LinearLayout.LayoutParams(0, dp(48), if (label == "CONNECT tunnels") 1.45f else 1f)',
                      'cornerRadius = dp(6).toFloat()', 'marginStart = dp(6)'):
            self.assertIn(token, dialog)

    def test_external_target_card_is_balanced_and_uses_scoped_button_visuals(self):
        card = UI[UI.index('        targetAppBar ='):UI.index('    private fun selectCaptureMode(')]
        for token in ('setColor(0xFF131923.toInt())', 'cornerRadius = dp(10).toFloat()',
                      'setStroke(dp(1), 0xFF263040.toInt())', 'setPadding(dp(12), dp(10), dp(12), dp(10))',
                      'val row = liquid.row().apply { gravity = Gravity.CENTER_VERTICAL }',
                      'background = liquid.shape(0xFFD6B56D.toInt(), 3)',
                      'targetAppSummary = text("No target apps selected", 13, 0xFFF2F4F7.toInt())',
                      'typeface = Typeface.create("sans-serif", Typeface.BOLD)',
                      'row.addView(targetAppSummary, LinearLayout.LayoutParams(0, CONTENT, 1f))',
                      'liquid.cardTextButton("Select Apps") { showTargetAppPicker() }',
                      'setTextColor(0xFFD6B56D.toInt())',
                      'liquid.shape(0xFF1E242D.toInt(), 6, 0xFF2D3542.toInt())',
                      '0, dp(10), 0, dp(10))', 'padding.setEmpty(); return false',
                      '"Selected apps only · IPv4 capture; IPv6 fast-fallback", 11, 0xFF8E9BAE.toInt()), layout(top = 4)',
                      'addView(targetAppBar, layout(top = 8).apply { bottomMargin = dp(10) })'):
            self.assertIn(token, card)
        # Unchanged inherited cardTextButton contract: 28dp visuals in a 48dp target.
        self.assertIn('minWidth = dim("touch_target"); minHeight = dim("touch_target")', LIQUID)
        self.assertNotIn('glass', card)

    def test_proxy_stopped_copy_and_subtitle_follow_mode_without_changing_browser_status(self):
        render = UI[UI.index('    private fun render()'):UI.index('        browserProxyStatus?.setTextColor(')]
        self.assertIn('val vpnMode = appScope.captureMode == CaptureMode.EXTERNAL_VPN', render)
        self.assertIn('vpnMode -> "VPN & proxy stopped"', render)
        self.assertIn('else -> "Proxy stopped"', render)
        self.assertIn('startupError != null -> "${if (vpnMode) "VPN & proxy stopped" else "Proxy stopped"} · $startupError"', render)
        self.assertIn('statusSubtitle?.text = if (vpnMode) "Selected-app VPN + local MITM proxy ready"', render)
        self.assertIn('else "Loopback browser proxy · selected-app VPN is separate"', render)
        self.assertLess(render.index('running -> "Proxy active'), render.index('vpnMode -> "VPN & proxy stopped"'))

    def test_history_connect_default_remains_reversible_through_dialog(self):
        predicate = HISTORY[HISTORY.index('    private data class HistoryFilter('):HISTORY.index('    private fun showHistoryFilter()')]
        self.assertIn('val hideConnect: Boolean = false', predicate)
        self.assertIn('if (hideConnect && connect) return false', predicate)
        dialog = HISTORY_DIALOG
        self.assertIn('"CONNECT tunnels" -> hideConnect', dialog)
        self.assertIn('var hideConnect = original.hideConnect', dialog)
        self.assertIn('"CONNECT tunnels" -> hideConnect = value', dialog)
        reset = dialog[dialog.index('        fun resetChipState()'):dialog.index('        sectionLabel(includeSection, "Mime")')]
        self.assertIn('val draftFilter = HistoryFilter()', reset)
        for forbidden in ('caInstalled', 'caVault', 'proxy.tlsInspection'):
            self.assertNotIn(forbidden, dialog)
        for field in ('includeMimes', 'includeCodes', 'excludeCodes', 'hideImages', 'hideTrackers', 'hideFonts',
                      'hideCss', 'hideJs', 'hideConnect', 'hideMedia', 'hideHtml', 'hideJson'):
            self.assertIn(f'{field} = draftFilter.{field}', reset)
        listener = dialog[dialog.index('dialog.getButton(AlertDialog.BUTTON_NEUTRAL)'):dialog.index('dialog.getButton(AlertDialog.BUTTON_POSITIVE)')]
        ordered = ('editing = true', 'listOf(include, exclude, extensions).forEach { it.setText("") }',
                   'resetChipState()', 'editing = false',
                   'showSection(true)', 'refreshChipsAndPreview()')
        self.assertEqual([listener.index(token) for token in ordered], sorted(listener.index(token) for token in ordered))
        refresh = dialog[dialog.index('fun refreshChipsAndPreview()'):dialog.index('        fun chipRow(')]
        self.assertIn('chips.forEach { it.selected = it.current(); paintChip(it) }', refresh)
        self.assertLess(refresh.index('paintChip(it)'), refresh.index('applyLivePreview()'))
        paint = dialog[dialog.index('fun paintChip('):dialog.index('        fun refreshChipsAndPreview()')]
        for token in ('0xFFCC5652.toInt()', '0xFF2D1618.toInt()', 'chip.view.isSelected = chip.selected'):
            self.assertIn(token, paint)
        self.assertIn('hideConnect = hideConnect', dialog)
        dismissal = dialog[dialog.index('dialog.setOnDismissListener'):]
        for token in ('if (!applied)', 'historyFilter = original', 'renderHistory()'):
            self.assertIn(token, dismissal)

    def test_ca_lifecycle_and_capture_actions_never_override_history_filters(self):
        for obsolete in ('syncHistoryConnectFilter', 'userOverrodeConnectFilter', 'isAppCaInstalled'):
            self.assertNotIn(obsolete, UI + HISTORY)
        for start, end in (('    override fun onCreate(', '    override fun onNewIntent('),
                           ('    override fun onResume()', '    override fun onPause()'),
                           ('    private fun startExternalCapture()', '    private fun startExternalVpn()'),
                           ('    private fun toggleProxy()', '    private fun requestNotificationPermissionIfNeeded()'),
                           ('    private fun manageCa()', '    private var shownTlsNotice'),
                           ('    private fun render()', '    private fun bindToggle(')):
            action = UI[UI.index(start):UI.index(end)]
            for forbidden in ('historyFilter =', 'hideConnect', 'resetHistoryPage()', 'showHistoryFilter()'):
                self.assertNotIn(forbidden, action)
        refresh = UI[UI.index('    private fun refreshCaState()'):UI.index('    override fun onPause()')]
        self.assertIn('caVault.isCaInstalledInUserStore(identity.certificate)', refresh)
        delete = UI[UI.index('    private fun deleteCa()'):UI.index('    private fun toggleTlsInspection()')]
        self.assertIn('proxy.setTlsInspection(false)', delete)
        self.assertIn('caVault.delete()', delete)
        toggle = UI[UI.index('    private fun toggleTlsInspection()'):UI.index('    private var shownTlsNotice')]
        self.assertIn('proxy.setTlsInspection(false)\n            render()', toggle)
        create = UI[UI.index('    override fun onCreate('):UI.index('    override fun onNewIntent(')]
        self.assertLess(create.index('refreshCaState()'), create.index('        build()'))

    def test_chrome_warning_follows_selected_packages_only_and_sits_below_scope_caption(self):
        controls = UI[UI.index('    private fun buildCaptureModeControls()'):UI.index('    private fun selectCaptureMode(')]
        self.assertLess(controls.index('Selected apps only · IPv4 capture; IPv6 fast-fallback'), controls.index('targetChromeWarning ='))
        for token in ('Chrome does not trust user-installed CA certificates on Android 7+. Use Brave Browser instead for HTTPS inspection.',
                      '11, 0xFFE0B170.toInt()', 'liquid.shape(0xFF2A1E12.toInt(), 8, 0xFFE0B170.toInt())',
                      'visibility = View.GONE', 'addView(targetChromeWarning, layout(top = 6))'):
            self.assertIn(token, controls)
        render = UI[UI.index('    private fun renderCaptureMode()'):UI.index('    private fun toggleCapture()')]
        selected = render[render.index('val selected = appScope.selectedPackages.sorted()'):render.index('        val names =')]
        self.assertIn('targetChromeWarning?.visibility = if (selected.any { it in setOf(', selected)
        self.assertEqual(re.findall(r'"(com\.[^"]+)"', selected),
                         ['com.android.chrome', 'com.chrome.beta', 'com.chrome.dev', 'com.chrome.canary'])
        self.assertIn('View.VISIBLE else View.GONE', selected)

    def test_history_chips_refresh_both_panes_from_current_state_before_live_preview(self):
        dialog = HISTORY_DIALOG
        self.assertIn('''        fun refreshChipsAndPreview() {
            chips.forEach { it.selected = it.current(); paintChip(it) }
            applyLivePreview()
        }''', dialog)
        self.assertIn('''val chip = Chip(button, selected(label), { selected(label) }, { value ->
                        changed(label, value)
                        refreshChipsAndPreview()
                    }, includeMode)''', dialog)
        self.assertIn('button.setOnClickListener { chip.selected = !chip.selected; chip.change(chip.selected) }', dialog)
        self.assertIn('chip.view.isSelected = chip.selected', dialog)
        for wiring in ('mimeNames, true, selected = { it in includeMimes }, changed = ::setIncludeMime',
                       'codeNames, true, selected = { it in includeCodes }, changed = ::setIncludeCode',
                       'hideNames, false, selected = ::hideValue, changed = ::setHide',
                       'codeNames, false, selected = { it in excludeCodes }, changed = ::setExcludeCode'):
            self.assertIn(wiring, dialog)

    def test_history_filter_declares_complete_tracker_domains_and_auto_applies(self):
        predicate = HISTORY[HISTORY.index('    private data class HistoryFilter('):HISTORY.index('    private fun showHistoryFilter()')]
        expected = [
            '*.google-analytics.com', '*.googletagmanager.com', '*.app-measurement.com', '*.crashlytics.com',
            'firebaselogging-pa.googleapis.com', '*.googleadservices.com', '*.googlesyndication.com', '*.doubleclick.net',
            'adservice.google.com', 'connect.facebook.net', 'pixel.facebook.com', 'an.facebook.com', 'ep1.facebook.com', 'ep2.facebook.com',
            '*.appsflyer.com', '*.branch.io', '*.mixpanel.com', '*.amplitude.com', '*.segment.io', '*.segment.com',
            '*.posthog.com', '*.clevertap-prod.com', '*.moengage.com', '*.clarity.ms', '*.hotjar.com', '*.hotjar.io',
            '*.uxcam.com', '*.datadoghq.com', '*.newrelic.com', '*.nr-data.net', 'analytics.tiktok.com', 'business-api.tiktok.com',
            'snap.licdn.com', 'px.ads.linkedin.com', 'bat.bing.com', 'tr.snapchat.com', 'analytics.twitter.com', 'static.ads-twitter.com'
        ]
        trackers = predicate[predicate.index('val TRACKERS'):predicate.index('            )', predicate.index('val TRACKERS'))]
        self.assertEqual(re.findall(r'"([^"\n]+)"', trackers), expected)
        self.assertEqual(len(expected), 38)
        self.assertIn('trackerPatterns.any { pattern ->', predicate)
        self.assertIn('if (pattern.size == 1) host == pattern.single() else matchesPattern(pattern, host)', predicate)
        self.assertIn('fun applyLivePreview()', HISTORY_DIALOG)
        self.assertIn('chip.change(chip.selected)', HISTORY_DIALOG)

    def test_history_tunnel_note_tracks_inspection_and_invalidates_card_signature(self):
        card = HISTORY[HISTORY.index('    private inner class HistoryViewHolder('):HISTORY.index('        fun bind(exchange: ProxyExchange)')]
        self.assertIn('text("Install CA certificate from Proxy tab to decrypt and inspect HTTPS traffic.", 12, 0xFFD6B56D.toInt())', card)
        bind = HISTORY[HISTORY.index('        fun bind(exchange: ProxyExchange)'):HISTORY.index('        private fun selectHistoryDetail(')]
        signature = bind[:bind.index('            if (signature == current) return')]
        self.assertIn('exchange.requestBodySpool, exchange.responseBodySpool, exchange.protocol, exchange.streamLog.length,\n'
                      '                caInstalled, proxy.tlsInspection)', signature)
        self.assertIn('tunnelNote.visibility = if (exchange.method == "CONNECT" && exchange.protocol != "WebSocket") View.VISIBLE else View.GONE', bind)
        self.assertIn('val inspecting = caInstalled && proxy.tlsInspection', bind)
        self.assertIn('''            tunnelNote.text = if (inspecting)
                "TLS tunnel established · decrypted HTTPS requests are logged separately."
            else "Install CA certificate from Proxy tab to decrypt and inspect HTTPS traffic."''', bind)
        self.assertIn('tunnelNote.setTextColor(if (inspecting) colors().secondary else 0xFFD6B56D.toInt())', bind)
        self.assertIn('tunnelNote.typeface = if (inspecting) Typeface.DEFAULT else Typeface.DEFAULT_BOLD', bind)

    def test_proxy_capacity_rejection_shutdown_and_tls_alpn_are_bounded_and_strict(self):
        for fragment in ('ThreadPoolExecutor(128, 128, 0L, TimeUnit.MILLISECONDS', 'ArrayBlockingQueue<Runnable>(128)',
                         'ThreadPoolExecutor.AbortPolicy()', 'clients.size >= maxActiveClients', 'maxActiveClients = 128',
                         'socket.bind(InetSocketAddress("127.0.0.1", 0), 64)', 'catch (_: RejectedExecutionException)',
                         'val activeClients = synchronized(clients) { clients.toList()',
                         'val openSockets = synchronized(sockets) { sockets.toList()',
                         'server === socket', 'server !== socket', 'private fun trackSocket(',
                         'Proxy connection capacity exhausted'):
            self.assertIn(fragment, PROXY)
        self.assertNotIn('newFixedThreadPool(12', PROXY)
        tls = PROXY[PROXY.index('    private fun inspectTls('):PROXY.index('    private fun readRequest(')]
        self.assertIn('applicationProtocols = arrayOf("h2", "http/1.1")', tls)
        self.assertIn('if (negotiatedProtocol(browserTls!!) == "h2")', tls)
        self.assertIn('private fun negotiatedProtocol(tls: SSLSocket): String =', tls)
        self.assertIn('selectedHttpProtocol(runCatching { tls.applicationProtocol }.getOrNull())', tls)
        self.assertIn('internal fun selectedHttpProtocol(protocol: String?): String =', PROXY)
        self.assertIn('protocol.equals("h2", ignoreCase = true)', PROXY)
        self.assertIn('h2Connection(browserTls!!, host, port, tunnelHistory)', tls)
        self.assertIn('alpn: Array<String> = arrayOf("http/1.1")', tls)
        self.assertIn('applicationProtocols = alpn', tls)
        self.assertIn('endpointIdentificationAlgorithm = "HTTPS"', tls)
        self.assertIn('SSLContext.getDefault().socketFactory.createSocket(upstreamRaw, host, port, true)', tls)
        upstream_tls = tls[tls.index('    private fun upstreamTls('):tls.index('    private fun leafContext(')]
        self.assertLess(upstream_tls.index('endpointIdentificationAlgorithm'), upstream_tls.index('startHandshake()'))
        self.assertLess(upstream_tls.index('applicationProtocols'), upstream_tls.index('startHandshake()'))
        self.assertIn('tls.soTimeout = handshakeMs.coerceAtMost(6_000)', upstream_tls)
        self.assertLess(upstream_tls.index('startHandshake()'), upstream_tls.index('tls.soTimeout = 15_000'))
        for forbidden in ('X509TrustManager', 'checkServerTrusted', 'TrustAll', 'HostnameVerifier', 'setDefault('):
            self.assertNotIn(forbidden, PROXY)
        relay = PROXY[PROXY.index('    private fun copy(from:'):PROXY.index('    /** Admission caps')]
        self.assertIn('if (count < 0) break', relay)
        self.assertIn('runCatching { to.shutdownOutput() }', relay)
        tunnel = PROXY[PROXY.index('    private fun tunnel('):PROXY.index('    private fun inspectTls(')]
        self.assertIn('relayDuplex(client, remote, halfClose = true)', tunnel)
        self.assertIn('val relay = tunnelIo', relay)
        self.assertIn('relay.submit { copy(client, remote', relay)
        self.assertIn('relay.submit { copy(remote, client', relay)
        self.assertIn('a.get(); b.get()', relay)
        self.assertIn('tasks.forEach { it.cancel(true) }', relay)
        self.assertIn('ThreadPoolExecutor(0, 128, 30L, TimeUnit.SECONDS', PROXY)
        self.assertIn('SynchronousQueue<Runnable>()', PROXY)
        self.assertIn('if (row.status != 200) runCatching { respond(client, 502', tunnel)

    def test_navigation_waits_for_proxy_callback(self):
        self.assertIn("generation != routingGeneration", UI)
        self.assertIn("if (!proxyReady)", UI)
        self.assertIn("proxyReady = true", UI)

    def test_https_reparse_keeps_original_scheme(self):
        self.assertIn("PlainHttpRequest.parse(wire.toByteArray(StandardCharsets.ISO_8859_1), original.scheme)", PROXY)
        self.assertIn("handler.cancel()", UI)
        self.assertNotIn("handler.proceed()", UI)

    def test_screenshots_are_not_blocked_in_activities_or_dialogs(self):
        for path in (ROOT / "src/dev/t4xsuite/ui").glob("*.kt"):
            self.assertNotIn("FLAG_SECURE", path.read_text(), str(path))

    def test_repeater_is_independent_of_proxy_and_recovers_after_every_send(self):
        start = UI.index("private fun sendRepeaterRequest()")
        end = UI.index("private fun setRepeaterState(")
        send = UI[start:end]
        self.assertNotIn("proxy.", send)
        self.assertNotIn("proxyReady", send)
        self.assertIn("RepeaterClient.newCall(raw)", send)
        self.assertIn("call.cancel()", send)
        self.assertIn("tab.call = null", send)
        self.assertIn("tab.call === call", send)
        self.assertIn('text = if (repeaterCall == null) "Send" else "Cancel"', UI)
        self.assertIn("isEnabled = repeaterCall?.isCancelled != true", UI)
        self.assertIn("workbench.tabs.forEach { it.call?.cancel()", UI)
        client = (ROOT / "src/dev/t4xsuite/proxy/RepeaterClient.kt").read_text()
        self.assertIn("Socket(Proxy.NO_PROXY)", client)
        self.assertNotIn("proxyPort", client)
        self.assertNotIn("CONNECT $", client)

    def test_obsidian_palettes_are_complete_and_readable(self):
        day = palette("res/values/colors.xml")
        night = palette("res/values-night/colors.xml")
        self.assertEqual(day, night)
        self.assertEqual(day["liquid_background"], "#080A0E")
        self.assertEqual(day["liquid_accent"], "#D6B56D")
        self.assertEqual(day["liquid_editor"], "#0D131B")
        self.assertEqual(day["liquid_cyan"], "#78B9E8")
        self.assertEqual(day["liquid_success"], "#55C99A")
        self.assertEqual(day["liquid_gold"], day["liquid_accent"])
        for mode in (day, night):
            for fg in ("text", "secondary", "accent", "cyan", "gold", "error", "success", "warning"):
                for bg in ("background", "surface", "surface_secondary", "elevated"):
                    with self.subTest(foreground=fg, background=bg, night=mode is night):
                        self.assertGreaterEqual(contrast(mode[f"liquid_{fg}"], mode[f"liquid_{bg}"]), 4.5)
            self.assertGreaterEqual(contrast(mode["liquid_accent"], mode["liquid_selected"]), 4.5)
            self.assertGreaterEqual(contrast(mode["liquid_muted"], mode["liquid_editor"]), 4.5)
        for path in ("res/values/styles.xml", "res/values-night/styles.xml"):
            theme = ET.parse(ROOT / path).getroot().find("style")
            self.assertEqual(theme.attrib["parent"], "android:style/Theme.Material.NoActionBar")
            attrs = {item.attrib["name"]: item.text for item in theme}
            self.assertEqual(attrs["android:windowLightStatusBar"], "false")
            self.assertEqual(attrs["android:windowLightNavigationBar"], "false")

    def test_native_glass_materials_states_and_semantics(self):
        for fragment in ("LayerDrawable", "PADDING_MODE_STACK", "StateListDrawable", "RippleDrawable", "RoundedSpecular",
                         "colors.innerHighlight", "-android.R.attr.state_enabled", "newDrawable(context.resources).mutate()"):
            self.assertIn(fragment, LIQUID)
        self.assertNotIn("shape(if (primary) colors.accent", LIQUID)
        self.assertIn('liquid.proxyControlButton("Delete CA", danger = true)', UI)
        self.assertIn("primary = !running, danger = running", UI)
        self.assertIn('liquid.styleRepeaterPill(this, if (repeaterCall == null) "send" else "cancel")', UI)
        self.assertIn('liquid.icon(this, "export", currentTextColor)', UI)
        self.assertIn('setNegativeButton("Cancel", null).setPositiveButton("Delete")', UI)
        colors = palette("res/values/colors.xml")
        for kind, foreground in (("neutral", "text"), ("primary", "on_accent"), ("danger", "error")):
            for parent in ("background", "surface", "elevated", "wallpaper_bound"):
                for end in ("top", "bottom"):
                    base = colors[f"liquid_material_{'danger_' if kind == 'danger' else ''}{end}"]
                    base = ("#E0" if end == "top" else "#D6") + base[-6:]
                    fill = composite(base, "#5D5F61" if parent == "wallpaper_bound" else colors[f"liquid_{parent}"])
                    # Sample both extremes of the translucent reflection at the text-bearing center.
                    for tint in ("#00000000", colors[f"liquid_material_{kind}"]):
                        with self.subTest(kind=kind, parent=parent, end=end, tint=tint):
                            reflected = composite(tint, fill)
                            self.assertGreaterEqual(contrast(colors[f"liquid_{foreground}"], reflected), 4.5)
                            ripple = "#30000000" if kind == "danger" else colors["liquid_ripple"]
                            self.assertGreaterEqual(contrast(colors[f"liquid_{foreground}"], composite(ripple, reflected)), 4.5)

    def test_browser_address_is_flat_stateful_and_keeps_native_touch_targets(self):
        dims = palette("res/values/dimens.xml")
        self.assertEqual(dims["liquid_address_padding_vertical"], "3dp")  # Retained legacy token, no longer used by this capsule.
        self.assertEqual(dims["liquid_address_radius"], "28dp")
        self.assertEqual(dims["liquid_touch_target"], "48dp")
        address = UI[UI.index("val addressRow = liquid.addressCapsule()"):UI.index("fun textWidth(label: TextView")]
        self.assertIn('setPadding(dp(4), 0, dp(4), 0)', address)
        self.assertNotIn('liquid.dim("address_padding_vertical")', address)
        self.assertIn('hint = "Search or enter URL"', address)
        self.assertIn('contentDescription = "Browser address, HTTP or HTTPS"', address)
        self.assertIn('minHeight = liquid.dim("touch_target")', address)
        self.assertIn('EditorInfo.IME_ACTION_GO', address)
        self.assertIn('val go = liquid.addressGo { navigate() }', address)
        self.assertIn('scaleType = ImageView.ScaleType.FIT_CENTER', address)
        self.assertIn('addressContents.addView(addressIcon, LinearLayout.LayoutParams(dp(15), dp(15))', address)
        self.assertIn('addressContents.addView(addressDivider, LinearLayout.LayoutParams(dp(1), dp(20))', address)
        self.assertIn('addressContents.addView(go, LinearLayout.LayoutParams(dp(48), MATCH))', address)
        self.assertIn('browser.addView(addressRow, LinearLayout.LayoutParams(MATCH, CONTENT).apply { topMargin = dp(4) })', address)
        self.assertNotIn('browserSecurity', UI)
        for obsolete in ('"New Tab"', '"HTTPS address"', '"HTTP address"', '"HTTP · unencrypted"'):
            self.assertNotIn(obsolete, UI)
        self.assertIn('gravity = Gravity.CENTER_VERTICAL or Gravity.END', UI)
        self.assertIn('browser.addView(browserMeta, layout(top = 2))', UI)
        progress = UI[UI.index('        browserProgress = ProgressBar'):UI.index('        val webView = WebView(this)')]
        self.assertIn('max = 100', progress)
        self.assertIn('addressRow.addView(browserProgress, FrameLayout.LayoutParams(MATCH, dp(2), Gravity.BOTTOM))', progress)
        self.assertNotIn('browser.addView(browserProgress', progress)
        viewport = UI[UI.index('browser.addView(browserViewport,'):UI.index('contentFrame.addView(proxyPage')]
        self.assertIn('LinearLayout.LayoutParams(MATCH, 0, 1f).apply { topMargin = dp(2) }', viewport)
        go = LIQUID[LIQUID.index("fun addressGo("):LIQUID.index("fun browserModeChip()")]
        self.assertIn('button("Go", click = click)', go)
        self.assertIn('minWidth = dp(48)', go)
        self.assertIn('setPadding(dp(8), 0, dp(8), 0)', go)
        self.assertIn("elevation = 0f", go)
        self.assertNotIn('primary = true', go)
        self.assertNotIn('GradientDrawable', go)

        capsule = LIQUID[LIQUID.index('    class AddressCapsule('):LIQUID.index('    // Workbench controls reuse')]
        for token in ('setColor(0xFF0F141D.toInt())', 'setStroke(pixels(1f), 0xFF232B38.toInt())',
                      'minimumHeight = pixels(48f)', 'clipToOutline = true', 'typing -> gold',
                      'loaded && secure -> 0xFF3A3424.toInt()', 'pixels(if (typing) 1.5f else 1f)',
                      'input.setTextColor(if (typing || loaded) bright else muted)',
                      'go.setTextColor(if (typing || loaded) gold else muted)',
                      'if (loaded && secure && !typing) "ic_liquid_lock" else "ic_liquid_search"'):
            self.assertIn(token, capsule)
        self.assertNotIn('ValueAnimator', capsule)

    def test_browser_search_and_lock_vectors_are_attributed_free_6_7_2_artwork(self):
        android = '{http://schemas.android.com/apk/res/android}'
        for name, translate in (('search', 0), ('lock', 1.5)):
            path = ROOT / f'res/drawable/ic_liquid_{name}.xml'
            vector = ET.parse(path).getroot()
            self.assertEqual(vector.tag, 'vector')
            self.assertEqual([vector.get(android + key) for key in ('width', 'height', 'viewportWidth', 'viewportHeight')], ['24dp', '24dp', '24', '24'])
            group = vector.find('group')
            self.assertEqual(float(group.get(android + 'scaleX')), 24 / 512)
            self.assertEqual(float(group.get(android + 'scaleY')), 24 / 512)
            self.assertEqual(float(group.get(android + 'translateX', '0')), translate)
            shape = group.find('path')
            self.assertEqual(shape.get(android + 'fillColor'), '#FFFFFFFF')
            source = path.read_text()
            for token in ('Font Awesome Free 6.7.2', 'Copyright 2024 Fonticons, Inc.',
                          'CC BY 4.0', 'creativecommons.org/licenses/by/4.0/'):
                self.assertIn(token, source)
            self.assertIn(f'`res/drawable/ic_liquid_{name}.xml`', (ROOT / 'architecture.md').read_text())

    def test_repeater_uses_portrait_panels_and_landscape_split_with_measured_clearance(self):
        page = UI[UI.index("private fun buildRepeaterPage()"):UI.index("private fun select(")]
        active_lines = "\n".join(line for line in page.splitlines() if not line.lstrip().startswith("//"))
        self.assertNotIn('liquid.heading("Repeater"', active_lines)
        self.assertNotIn('content.addView(text("", 14, p.secondary)', active_lines)
        for fragment in ('requestPanel.addView(repeaterEditor, LinearLayout.LayoutParams(MATCH, 0, 1f))',
                          'add(sendButton)', 'repeaterTextScroll = ScrollView',
                          'responsePanel.addView(responseContent, LinearLayout.LayoutParams(MATCH, 0, 1f)',
                          'liquid.repeaterPill("Send", "send") { sendRepeaterRequest() }',
                          'liquid.repeaterToggle("Request", "ic_liquid_req_up")',
                          'liquid.repeaterToggle("Response", "ic_liquid_resp_down")',
                          'page.addView(switcher', 'LinearLayout.LayoutParams(0, CONTENT, 1f)',
                          'val margin = clearance + dp(8)', 'margin + switcher.height + dp(8)',
                          'repeaterRequestPanel?.visibility = if (response && !split) View.GONE else View.VISIBLE',
                          'repeaterResponsePanel?.visibility = if (response || split) View.VISIBLE else View.GONE',
                          'repeaterPanels?.orientation = if (split) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL',
                          'if (split) LinearLayout.LayoutParams(0, MATCH, 1f) else LinearLayout.LayoutParams(MATCH, MATCH)',
                          'repeaterSwitcher?.visibility = if (split) View.GONE else View.VISIBLE',
                          'val bottom = if (split) dp(8) else margin + switcher.height + dp(8)'):
            self.assertIn(fragment, page)
        for forbidden in ('"READY"', 'repeaterState', 'maxLines', 'liquid.panel()', 'content.addView(responsePanel'):
            self.assertNotIn(forbidden, page)
        self.assertIn('selectRepeaterPanel(true)', UI[UI.index('private fun sendRepeaterRequest()'):UI.index('private fun openRepeaterDraft(')])
        self.assertIn('selectRepeaterPanel(false)', UI[UI.index('private fun openRepeaterDraft('):UI.index('private fun showResponseInBrowser(')])

    def test_browser_bypasses_resource_cache_without_unrelated_settings_changes(self):
        settings = UI[UI.index('webView.settings.apply {'):UI.index('webView.webChromeClient =')]
        self.assertIn('cacheMode = WebSettings.LOAD_NO_CACHE', settings)
        self.assertEqual(UI.count('cacheMode ='), 3)
        worker = settings[settings.index('        runCatching {'):]
        for token in ('ServiceWorkerController.getInstance().serviceWorkerWebSettings.apply {',
                      'cacheMode = WebSettings.LOAD_NO_CACHE', 'allowFileAccess = false', 'allowContentAccess = false'):
            self.assertIn(token, worker)
        self.assertEqual(settings.count('cacheMode = WebSettings.LOAD_NO_CACHE'), 2)
        mode = UI[UI.index('modeChip.setOnClickListener'):UI.index('clearDataChip.setOnClickListener')]
        self.assertNotIn('cacheMode =', mode)
        self.assertIn('webView.clearCache(true)\n                    webView.reload()', mode)
        load = UI[UI.index('    private fun loadBrowserUrl('):UI.index('    private fun cancelBrowserFileChooser(')]
        self.assertIn('web?.clearCache(true)\n        web?.loadUrl(url)', load)
        self.assertLess(load.index('web?.stopLoading()'), load.index('browserStatus?.visibility'))
        self.assertLess(load.index('web?.stopLoading()'), load.index('browserProgress?.progress'))
        self.assertLess(load.index('web?.stopLoading()'), load.index('web?.clearCache(true)'))
        self.assertLess(mode.index('webView.stopLoading()'), mode.index('webView.reload()'))
        for forbidden in ("getSharedPreferences", "showBrowserSettings", "setJavaScriptEnabled(false)", "settings.blockNetworkLoads"):
            self.assertNotIn(forbidden, UI)

    def test_browser_upload_chooser_is_scoped_and_handles_missing_picker_ownership(self):
        chrome = UI[UI.index('        webView.webChromeClient ='):UI.index('        webView.webViewClient =')]
        chooser = chrome[chrome.index('override fun onShowFileChooser'):chrome.index('override fun onProgressChanged')]
        for token in ('ValueCallback<Array<Uri>>?', 'fileChooserParams: FileChooserParams?',
                      'fileChooserParams?.createIntent()', 'Intent(Intent.ACTION_GET_CONTENT)', 'type = "*/*"',
                      'addCategory(Intent.CATEGORY_OPENABLE)', 'fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE',
                      'putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)',
                      'startActivityForResult(Intent.createChooser(intent, "Choose file"), REQUEST_BROWSER_FILE_CHOOSER)',
                      'browserDataReset != null || isFinishing || isDestroyed'):
            self.assertIn(token, chooser)
        self.assertLess(chooser.index('cancelBrowserFileChooser()'), chooser.index('browserFileChooserCallback = filePathCallback'))
        missing = chooser[chooser.index('catch (_: ActivityNotFoundException)'):]
        self.assertIn('browserFileChooserCallback = null\n                    false', missing)
        self.assertNotIn('onReceiveValue', missing)
        self.assertNotIn('cancelBrowserFileChooser()', missing)
        self.assertIn('private const val REQUEST_BROWSER_FILE_CHOOSER = 6302', UI)
        self.assertEqual(UI.count('override fun onShowFileChooser'), 1)
        self.assertNotIn('onShowFileChooser', HUB_UI)
        self.assertNotIn('addJavascriptInterface', UI)
        for forbidden in ('allowFileAccess = true', 'allowContentAccess = true', 'takePersistableUriPermission'):
            self.assertNotIn(forbidden, chooser)

    def test_browser_upload_results_deliver_multi_single_fallback_or_cancellation_once(self):
        result = UI[UI.index('        if (requestCode == REQUEST_BROWSER_FILE_CHOOSER)'):UI.index('        if (requestCode == VPN_CONSENT_REQUEST)')]
        for token in ('val callback = browserFileChooserCallback', 'browserFileChooserCallback = null',
                      'if (resultCode == RESULT_OK)', 'data?.clipData', 'data?.data',
                      'clip != null && clip.itemCount > 0', '(0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }.toTypedArray()',
                      'single != null -> arrayOf(single)', 'WebChromeClient.FileChooserParams.parseResult(resultCode, data)',
                      '} else null', 'callback?.onReceiveValue(uris?.takeIf { it.isNotEmpty() })', 'return'):
            self.assertIn(token, result)
        self.assertLess(result.index('browserFileChooserCallback = null'), result.index('callback?.onReceiveValue'))
        self.assertEqual(result.count('onReceiveValue'), 1)

    def test_browser_upload_pending_callback_is_cancelled_on_reset_and_destroy_but_survives_pause(self):
        cancel = UI[UI.index('    private fun cancelBrowserFileChooser('):UI.index('    /** Stable cards')]
        self.assertIn('val callback = browserFileChooserCallback', cancel)
        self.assertIn('callback?.onReceiveValue(null)', cancel)
        self.assertLess(cancel.index('browserFileChooserCallback = null'), cancel.index('callback?.onReceiveValue'))
        reset = UI[UI.index('    private fun confirmBrowserDataReset('):UI.index('    private fun showObsidianConfirmDialog(')]
        self.assertLess(reset.index('positiveLabel = "Clear data"'), reset.index('cancelBrowserFileChooser()'))
        self.assertLess(reset.index('cancelBrowserFileChooser()'), reset.index('webView.stopLoading()'))
        destroy = UI[UI.index('    override fun onDestroy()'):UI.index('    override fun changed()')]
        self.assertLess(destroy.index('cancelBrowserFileChooser()'), destroy.index('web?.apply'))
        pause = UI[UI.index('    override fun onPause()'):UI.index('    override fun onBackPressed()')]
        self.assertNotIn('browserFileChooserCallback', pause)
        self.assertNotIn('cancelBrowserFileChooser()', pause)

    def test_clear_data_requires_confirmation_before_stopping_and_resetting_browser(self):
        reset = UI[UI.index('    private fun confirmBrowserDataReset('):UI.index('    private fun clearAfterBlank(')]
        self.assertIn('negativeLabel = "Cancel"', reset)
        ordered = ('positiveLabel = "Clear data"', 'browserDataReset = reset', 'pendingUrl = null',
                   'setControlsEnabled(false)', 'webView.stopLoading()', 'webView.loadUrl("about:blank")')
        self.assertEqual([reset.index(token) for token in ordered], sorted(reset.index(token) for token in ordered))
        menu = UI[UI.index('    private fun showBrowserMenu('):UI.index('    private fun showBrowserCookieEditor(')]
        self.assertIn('option("Clear Data") { confirmBrowserDataReset(webView, setControlsEnabled) }', menu)
        launcher = UI[UI.index('        fun setBrowserControlsEnabled('):UI.index('browser.addView(browserViewport')]
        for token in ('showBrowserMenu(webView, ::setBrowserControlsEnabled)', 'go.isEnabled = enabled',
                      'clearDataChip.isEnabled = enabled', 'modeChip.isEnabled = enabled && desktopUserAgent != null'):
            self.assertIn(token, launcher)
        self.assertIn('private fun navigate() {\n        if (browserDataReset != null) return', UI)
        self.assertIn('private fun showResponseInBrowser(exchange: ProxyExchange) {\n        if (browserDataReset != null || browserCookiePending.get() > 0) return', UI)
        self.assertIn('browserDataReset != null || browserCookiePending.get() > 0 || request.url.scheme !in setOf("https", "http")', UI)
        self.assertIn('else if (browserDataReset != null) return\n        else if (browserCookiePending.get() > 0) return\n        else if (web?.canGoBack()', UI)
        self.assertIn('handler.cancel()\n                if (browserDataReset != null) return', UI)

    def test_clear_data_waits_for_blank_then_clears_history_and_flushes_after_cookie_removal(self):
        self.assertIn('view === webView && url == "about:blank" && view.url == url', UI)
        self.assertIn('browserDataReset?.let { reset -> clearAfterBlank(view, reset) }', UI)
        self.assertEqual(UI.count('clearAfterBlank('), 2)
        reset = UI[UI.index('    private fun clearAfterBlank('):UI.index('    private fun section(')]
        ordered = ('if (!reset.waitingForBlank) return', 'reset.waitingForBlank = false',
                   'webView.clearCache(true)', 'webView.clearFormData()', 'webView.clearHistory()',
                   'WebStorage.getInstance().deleteAllData()', 'CookieManager.getInstance()', 'cookies.removeAllCookies {',
                   'cookies.flush()', 'main.post { finishBrowserDataReset(reset, success = flushed) }')
        self.assertEqual([reset.index(token) for token in ordered], sorted(reset.index(token) for token in ordered))
        for forbidden in ('proxy.', 'clearWebProxy', 'aboutWeb', 'caVault', 'repeater', 'loadUrl(', 'reload('):
            self.assertNotIn(forbidden, reset)
        self.assertIn('if (browserDataReset !== reset || isFinishing || isDestroyed) return', reset)
        self.assertIn('main.postDelayed({ finishBrowserDataReset(reset, success = false) }, reset, 10_000L)', UI)
        self.assertIn('browserDataReset?.let { main.removeCallbacksAndMessages(it) }', UI)
        self.assertIn('reset.setControlsEnabled(true)', reset)
        self.assertIn('Browser cache, cookies & storage cleared', reset)
        self.assertIn('getRecommendedTimeoutMillis', reset)
        self.assertIn('if (status.text == message) status.visibility = View.GONE', reset)

    def test_header_centers_font_wordmark_beside_circular_logo(self):
        header = UI[UI.index('val top = LinearLayout(this)'):UI.index('val overlay = FrameLayout(this)')]
        for fragment in ('val headerHost = FrameLayout(this)', 'val logoBadge = FrameLayout(this)',
                         'resources.getIdentifier("ic_t4xsuite", "drawable", packageName)',
                         'shape = android.graphics.drawable.GradientDrawable.OVAL',
                         'setColor(0xFF0C101C.toInt())', 'setStroke(dp(1), 0xFFC8B496.toInt())',
                         'setPadding(dp(6), dp(6), dp(6), dp(6))', 'contentDescription = "T4xSuite"',
                         'FrameLayout.LayoutParams(dp(36), dp(36), Gravity.START or Gravity.CENTER_VERTICAL)',
                         'text = "t4xsuite"', 'isAllCaps = false', 'setSingleLine(true)',
                         'textSize = 17f', 'includeFontPadding = false', 'gravity = Gravity.CENTER',
                         'runCatching { Typeface.createFromAsset(assets, "fonts/yr.otf") }.getOrNull() ?: Typeface.DEFAULT_BOLD',
                         'setTextColor(0xFFBD9C31.toInt())', 'setPaddingRelative(dp(48), 0, dp(48), 0)',
                         'FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER)',
                         'setPadding(dp(10), dp(4), dp(10), dp(4))',
                         'top.addView(headerHost, LinearLayout.LayoutParams(MATCH, dp(36)))',
                         'page.addView(top, layout())'):
            self.assertIn(fragment, header)
        self.assertEqual(header.count('headerHost.addView(TextView(this)'), 1)
        self.assertNotIn('T4X SUITE', header)
        self.assertNotIn('모', header)
        self.assertNotIn('.uppercase(', header)
        self.assertNotIn('LOCAL LAB', header)

    def test_brand_font_is_valid_nonempty_and_temporary_root_removed(self):
        font = (ROOT / 'assets/fonts/yr.otf').read_bytes()
        self.assertEqual(len(font), 3660)
        self.assertIn(font[:4], (b'OTTO', b'\x00\x01\x00\x00'))
        self.assertFalse((ROOT / 'yr.otf').exists())
        doc = (ROOT / 'architecture.md').read_text()
        self.assertIn('`assets/fonts/yr.otf`', doc)
        self.assertIn('`yr.otf`', doc)

    def test_top_header_is_opaque_obsidian(self):
        header = UI[UI.index('val top = LinearLayout(this)'):UI.index('val markId =')]
        self.assertEqual(UI.count(OBSIDIAN_TOP_BACKGROUND), 1)
        self.assertIn(OBSIDIAN_TOP_BACKGROUND, header)
        self.assertNotIn('liquid.glass()', header)
        self.assertNotIn('alpha', header)

    def test_launcher_has_black_adaptive_background_and_supplied_foreground(self):
        ns = "{http://schemas.android.com/apk/res/android}"
        icon = ET.parse(ROOT / "res/drawable/ic_t4xsuite_launcher.xml").getroot()
        self.assertEqual(icon.tag, "adaptive-icon")
        self.assertEqual(icon.find("background").attrib[ns + "drawable"], "@color/launcher_background")
        inset = icon.find("foreground/inset")
        self.assertEqual(inset.attrib[ns + "drawable"], "@drawable/ic_t4xsuite")
        self.assertEqual(inset.attrib[ns + "inset"], "22%")
        self.assertEqual(palette("res/values/colors.xml")["launcher_background"], "#000000")
        self.assertEqual(palette("res/values-night/colors.xml")["launcher_background"], "#000000")
        manifest = ET.parse(ROOT / "AndroidManifest.xml").getroot()
        self.assertEqual(manifest.find("application").attrib[ns + "icon"], "@drawable/ic_t4xsuite_launcher")

    def test_tokens_and_native_navigation_icons_are_shared(self):
        dims = palette('res/values/dimens.xml')
        for token in ("screen_padding", "panel_radius", "button_radius", "input_radius", "touch_target", "icon"):
            self.assertIn(f"liquid_{token}", dims)
            self.assertIn(f'"{token}"', LIQUID + UI)
        self.assertEqual(dims['liquid_touch_target'], '48dp')
        ns = '{http://schemas.android.com/apk/res/android}'
        sources = {'browser': ('brands/firefox-browser', 512, 512), 'proxy': ('solid/shield', 512, 512), 'history': ('solid/timeline', 640, 512), 'repeater': ('brands/uikit', 448, 512), 'hub': ('brands/web-awesome', 640, 512), 'about': ('solid/circle-info', 512, 512)}
        for name, (source, width, height) in sources.items():
            file = ROOT / f'res/drawable/ic_liquid_{name}.xml'
            icon = ET.parse(file).getroot()
            self.assertEqual(icon.tag, 'vector')
            self.assertEqual(icon.attrib[ns + 'viewportWidth'], '24')
            self.assertEqual(icon.attrib[ns + 'viewportHeight'], '24')
            self.assertEqual(icon.attrib[ns + 'width'], '20dp' if name == 'hub' else '22dp')
            self.assertEqual(icon.attrib[ns + 'height'], '20dp' if name == 'hub' else '22dp')
            self.assertNotIn(ns + 'tint', icon.attrib)
            group = icon.find('group')
            self.assertIsNotNone(group)
            scale = 24 / max(width, height)
            self.assertEqual(float(group.get(ns + 'scaleX')), scale)
            self.assertEqual(float(group.get(ns + 'scaleY')), scale)
            self.assertAlmostEqual(float(group.get(ns + 'translateX', '0')), (24 - width * scale) / 2)
            self.assertAlmostEqual(float(group.get(ns + 'translateY', '0')), (24 - height * scale) / 2)
            self.assertEqual(len(list(icon.iter('path'))), 1)
            for path in icon.iter('path'):
                self.assertEqual(path.attrib[ns + 'fillColor'], '#FFFFFFFF')
                self.assertFalse(any((key.startswith(ns + 'stroke') for key in path.attrib)))
                if name == 'about':
                    self.assertEqual(path.get(ns + 'fillType'), 'evenOdd')
            text = file.read_text()
            self.assertIn('Font Awesome Free 6.7.2', text)
            self.assertIn('CC BY 4.0', text)
            self.assertIn(f'6.7.2/svgs/{source}.svg', text)
            self.assertIn(f'nav("{name.title()}", "{name}")', UI)
        self.assertIn('compoundDrawables[1]?.setTint', UI)
        self.assertIn('if (selected) colors().accent else colors().secondary', UI)
        self.assertEqual(palette('res/values/colors.xml')['liquid_accent'], '#D6B56D')
        self.assertEqual(palette('res/values/colors.xml')['liquid_secondary'], '#C5D0DC')
        self.assertIn('isSelected = selected', UI)
        self.assertNotIn('GlassColors', UI)
        self.assertIn('LiquidColors(context)', (ROOT / 'src/dev/t4xsuite/ui/MainActivity.kt').read_text())

    def test_bottom_dock_is_one_capsule_with_borderless_equal_tabs(self):
        dock = LIQUID[LIQUID.index("fun dock(wallpaperHost:"):LIQUID.index("fun selectDockItem(")]
        self.assertIn("const val DOCK_RADIUS_DP = 34", LIQUID)
        self.assertIn("outline.setRoundRect(0, 0, view.width, view.height, radius)", dock)
        self.assertIn("elevation = dp(10).toFloat()", dock)
        self.assertIn("clipToOutline = true", dock)
        self.assertIn('RippleDrawable(ColorStateList.valueOf(Color.parseColor("#30000000")), indicator.halo,', dock)
        self.assertNotIn("buttonBackground", dock)
        self.assertNotIn("setStroke", dock)
        self.assertIn('val tabs = liquid.dock(wallpaperHost, wallpaper)', UI)
        self.assertIn('isFillViewport = true', LIQUID)
        self.assertIn('isHorizontalScrollBarEnabled = false', LIQUID)
        self.assertIn('View.OVER_SCROLL_IF_CONTENT_SCROLLS', LIQUID)
        self.assertIn("resolveSize(items.measuredHeight, heightMeasureSpec)", dock)
        self.assertIn("MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)", dock)
        self.assertIn('tabItems.addView(item, LinearLayout.LayoutParams(dp(60), CONTENT))', UI)
        self.assertIn('minHeight = dp(48)', UI)
        self.assertIn('maxOf(dp(60), available / count)', LIQUID)
        self.assertIn('params.width = slot', LIQUID)
        self.assertIn('FrameLayout.LayoutParams(-2, -2)', LIQUID)
        self.assertEqual(palette("res/values/dimens.xml")["liquid_icon"], "20dp")
        select = UI[UI.index("private fun select("):UI.index("private fun toggleProxy()")]
        self.assertNotIn("buttonBackground", select)
        self.assertNotIn("background =", select)
        self.assertIn('setTextColor(if (selected) colors().accent else colors().secondary)', select)
        self.assertIn('compoundDrawables[1]?.setTint(if (selected) colors().accent else colors().secondary)', select)
        for label in ("Browser", "Proxy", "History", "Repeater", "Hub", "About"):
            self.assertIn(f'nav("{label}", "{label.lower()}") {{ select(Route.{label.upper()}) }}', UI)
        self.assertIn('minWidth = dp(60)', UI)
        nav = UI[UI.index('private fun nav('):UI.index('private fun actionButton(', UI.index('private fun nav('))]
        self.assertIn('maxLines = 1', nav)
        self.assertIn('isSingleLine = true', nav)
        self.assertIn('drawable.setBounds(0, 0, dp(20), dp(20))', nav)
        self.assertIn('addView(items, FrameLayout.LayoutParams(-2, -2))', LIQUID)

    def test_bottom_dock_dot_is_gold_unmeasured_and_system_aware(self):
        dock = LIQUID[LIQUID.index("fun dock(wallpaperHost:"):LIQUID.index("fun browserViewport(")]
        self.assertIn("const val DOCK_DOT_DP = 5", LIQUID)
        self.assertIn("DockIndicator(dp(DOCK_DOT_DP), colors.accent, view, dp(4))", dock)
        self.assertIn("view.foreground = indicator", dock)
        self.assertNotIn("view.setCompoundDrawables", dock)
        self.assertIn("view.foreground as? DockIndicator", dock)
        self.assertIn("bounds.exactCenterY() + bodyHeight / 2f + gap", dock)
        self.assertIn("canvas.drawCircle(0f, 0f, size / 2f, paint)", dock)
        self.assertIn('Color.parseColor("#70D6B56D")', dock)
        self.assertIn('Color.parseColor("#28D6B56D")', dock)
        self.assertIn("size * .8f", dock)  # 4dp outer glow + 4dp gap fits the 8dp lower pad.
        self.assertIn("RadialGradient", dock)
        self.assertIn("halo.invalidateSelf()", dock)
        self.assertIn("canvas.translate(cx, cy)", dock)
        self.assertIn("canvas.scale(scale, scale)", dock)
        self.assertIn("ValueAnimator.ofFloat(progress, target)", dock)
        self.assertIn("duration = LiquidMotion.TAB", dock)
        self.assertIn("!LiquidMotion.enabled(view)", dock)
        self.assertIn("show(target)", dock)
        self.assertIn("animator?.cancel()", dock)
        self.assertIn("override fun onViewDetachedFromWindow(v: View) = indicator.finish()", dock)
        self.assertIn("liquid.selectDockItem(this, selected, animate = changed)", UI)
        for forbidden in ("repeatCount", "Route.", "setOnClickListener", "colors.success", "colors.error"):
            self.assertNotIn(forbidden, dock)
        nav = UI[UI.index("private fun nav("):UI.index("private fun actionButton(")]
        self.assertIn("gravity = Gravity.CENTER", nav)
        self.assertIn("setPadding(dp(2), dp(8), dp(2), dp(8))", nav)
        self.assertIn("drawable.setBounds(0, 0, dp(20), dp(20))", nav)
        self.assertIn("maxLines = 1", nav)
        self.assertIn("isSingleLine = true", nav)
        self.assertEqual(palette("res/values/colors.xml")["liquid_accent"], "#D6B56D")

    def test_bottom_dock_preserves_routing_insets_and_click_wiring(self):
        select = UI[UI.index("private fun select("):UI.index("private fun toggleProxy()")]
        for fragment in ("val changed = route != next", "route = next", "val frame = contentFrame ?: return",
                         "item.visibility = if (item.tag == next) View.VISIBLE else View.GONE",
                         "if (changed && item.tag == next && next != Route.BROWSER && next != Route.ABOUT) LiquidMotion.enter(item, LiquidMotion.TAB)", "render()"):
            self.assertIn(fragment, select)
        nav = UI[UI.index("private fun nav("):UI.index("private fun actionButton(")]
        self.assertIn("LiquidMotion.press(this)", nav)
        self.assertIn("setOnClickListener { click() }", nav)
        self.assertIn("isFocusable = true", nav)
        self.assertIn('contentDescription = "$value destination"', nav)
        self.assertNotIn("page.addView(tabs", UI)
        self.assertIn("overlay.addView(tabs, FrameLayout.LayoutParams(MATCH, CONTENT, Gravity.BOTTOM)", UI)
        self.assertIn("WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout() or android.view.WindowInsets.Type.ime()", UI)
        self.assertIn("tabs.visibility = if (editing) View.GONE else View.VISIBLE", UI)
        self.assertIn("dp(8) + safe.bottom", UI)
        self.assertIn('android:windowSoftInputMode="adjustResize"', (ROOT / "AndroidManifest.xml").read_text())

    def test_dock_overlay_measures_clearance_without_changing_route_ownership(self):
        self.assertIn("val overlay = FrameLayout(this).apply { clipChildren = false; clipToPadding = false }", UI)
        self.assertIn("page.addView(overlay, LinearLayout.LayoutParams(MATCH, 0, 1f)", UI)
        self.assertIn("val contentFrame = FrameLayout(this)", UI)
        self.assertIn("this.contentFrame = contentFrame", UI)
        self.assertIn("overlay.addView(contentFrame, FrameLayout.LayoutParams(MATCH, MATCH))", UI)
        self.assertLess(UI.index("overlay.addView(contentFrame"), UI.index("overlay.addView(tabs"))
        for page in ("browser", "proxyPage", "history", "repeaterPage", "hubPage", "aboutPage"):
            self.assertIn(f"contentFrame.addView({page}, FrameLayout.LayoutParams(MATCH, MATCH))", UI)
        self.assertIn("overlay.addView(tabs, FrameLayout.LayoutParams(MATCH, CONTENT, Gravity.BOTTOM).apply { bottomMargin = dp(3) })", UI)
        self.assertIn("if (tabs.visibility == View.VISIBLE) tabs.height + dp(3) else 0", UI)
        self.assertIn('val bottom = dp(8) + clearance', UI)
        self.assertIn('browserViewport.setDockClearance(clearance + if (clearance > 0) dp(8) else 0)', UI)
        self.assertIn('aboutPage.setPadding(0, 0, 0, clearance + if (clearance > 0) dp(8) else 0)', UI)
        self.assertIn('proxyPage.setPadding(0, 0, 0, bottom)', UI)
        self.assertIn('historyController.setBottomPadding(bottom)', UI)
        self.assertIn('list.setPadding(0, 0, 0, bottom)', HISTORY)
        self.assertIn("updateRepeaterClearance(clearance)", UI)
        self.assertIn("tabs.addOnLayoutChangeListener", UI)
        self.assertEqual(UI.count("updateDockClearance()"), 4)  # declaration, height, original IME, Repeater-only chrome
        self.assertIn("clipToPadding = false", UI)
        self.assertIn("browserViewport.setDockClearance", UI)
        self.assertIn("aboutPage.setPadding(0, 0, 0,", UI)
        self.assertNotIn("clearance + if (clearance > 0) dp(12) else 0", UI)

    def test_hub_store_obsidian_layout_search_filters_and_stateful_cards(self):
        store_ui = HUB_UI[HUB_UI.index('    private fun openStore()'):HUB_UI.index('    private fun installEntry(')]
        for token in ('T4X Module Store', 'Verified GitHub catalog', 'ic_liquid_shop',
                      'shape(SURFACE_DARK, 16, STROKE)', 'setPadding(dp(16), dp(16), dp(16), dp(16))',
                      'Search store by name, author, or description...', 'InputFilter.LengthFilter(4096)',
                      '"All", "Tools", "Payloads", "Wiki", "Updates"',
                      'entry.name, entry.author, entry.description', 'updates.containsKey(entry.id)',
                      'setOnClickListener { storeFilter = name; updateStoreFilterStyles(); renderStoreRows() }',
                      'minimumWidth = dp(48); minimumHeight = dp(48)', 'dp(34), Gravity.CENTER',
                      'dp(30), Gravity.CENTER', 'renderModuleIcon(activity, preview, dp(30))',
                      'dp(38), dp(38)', 'maxLines = 3; ellipsize = TextUtils.TruncateAt.END',
                      'Installed ✓', 'Installing...', '"Install"', '"Update"',
                      'action.isEnabled = !installing && (local == null || isUpdate)',
                      'shortViewport', 'configuration.fontScale', 'track(dialog)'):
            self.assertIn(token, store_ui)
        self.assertIn('setLayout((activity.resources.displayMetrics.widthPixels * .94f).toInt()', store_ui)
        self.assertIn('(activity.resources.displayMetrics.heightPixels * .84f).toInt()', store_ui)
        opening = store_ui[:store_ui.index('    private fun refreshStore()')]
        self.assertIn('refreshStore()', opening)

    def test_hub_store_refresh_errors_cache_download_and_dialog_ownership(self):
        refresh = HUB_UI[HUB_UI.index('    private fun refreshStore()'):HUB_UI.index('    private fun renderStoreRows()')]
        for token in ('if (storeSyncing) return', 'setStoreStatus("Syncing catalog...", MUTED)',
                      'submit {', 'store.loadStoreCache()', 'store.refreshStoreIndex()',
                      'storeDialog !== requestedDialog', 'Synced · ${catalog.size} modules',
                      'Cached offline · ${catalog.size} modules', 'storeErrorMessage(error)',
                      'storeDiagnostic?.visibility = View.VISIBLE', 'setStoreStatus(diagnostic, RED)',
                      'renderStoreRows()', 'showModules()'):
            self.assertIn(token, refresh)
        diagnostics = HUB_UI[HUB_UI.index('    private fun storeErrorMessage('):HUB_UI.index('    private fun installEntry(')]
        for token in ('StoreHttpException', 'StoreCatalogFormatException', 'StoreNetworkException', 'error.safeDetail',
                      'Store HTTP ${error.statusCode} · unable to load catalog',
                      'Catalog format error · check store/index.json', 'Network error · check connection and retry'):
            self.assertIn(token, diagnostics)
        self.assertNotIn('error.message', diagnostics)
        self.assertNotIn('Store unavailable · check your connection', HUB_UI)
        install = HUB_UI[HUB_UI.index('    private fun installEntry('):HUB_UI.index('    private fun StoreCatalogEntry.asModule()')]
        for token in ('url.protocol == "https" && url.host == "raw.githubusercontent.com"',
                      'openConnection(Proxy.NO_PROXY)', 'connection.instanceFollowRedirects = false',
                      'HubEngine.parseModule(raw, false)', 'parsed.id == entry.id && parsed.section == entry.section && parsed.version == entry.version',
                      'store.importModule(raw)', 'busyIds.remove(entry.id)', 'renderStoreRows(); showModules()'):
            self.assertIn(token, install)
        self.assertLess(install.index('HubEngine.parseModule(raw, false)'), install.index('store.importModule(raw)'))
        cleanup = HUB_UI[HUB_UI.index('    private fun track('):HUB_UI.index('    private fun actionButton(')]
        for token in ('dialogs.remove(dialog)', 'storeDialog = null', 'storeRows = null',
                      'storeFilterTargets.clear()', 'storeRefreshTarget = null', 'storeSyncing = false'):
            self.assertIn(token, cleanup)

    def test_hub_is_native_lifecycle_owned_and_keeps_browser_about_isolation(self):
        for token in ('class HubUiController', 'Thread(task, "t4xsuite-hub-worker").apply { isDaemon = true }',
                      'Intent(Intent.ACTION_OPEN_DOCUMENT)', 'type = "application/octet-stream"', 'Intent.CATEGORY_OPENABLE',
                      'store.importModule(raw)', 'Installed \'${installed.name}\' into ${installed.section.label}',
                      'HubSection.values()', 'HubSection.TOOLS', 'HubSection.PAYLOADS', 'HubSection.WIKI', 'fun showWiki', 'fun showPayloadPack',
                      'HubEngine.findAvailableUpdates', 'store.refreshStoreIndex()',
                      'raw.githubusercontent.com', 'android.content.extra.IS_SENSITIVE',
                      'setOnDismissListener', 'storeDialog !== requestedDialog',
                      'Thread.currentThread().isInterrupted'):
            self.assertIn(token, HUB_UI)
        picker = HUB_UI[HUB_UI.index('    private fun pickModule()'):HUB_UI.index('    private fun headerActionTarget')]
        for token in ('type = "application/octet-stream"',
                      'putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/octet-stream"))',
                      'DocumentsContract.EXTRA_INITIAL_URI',
                      'content://com.android.externalstorage.documents/document/primary%3ADownload'):
            self.assertIn(token, picker)
        for mime in ('*/*', 'application/json', 'text/plain'):
            self.assertNotIn(mime, picker)
        result = HUB_UI[HUB_UI.index('    fun onDocumentResult('):HUB_UI.index('    fun onSaveDocumentResult(')]
        for token in ('OpenableColumns.DISPLAY_NAME', 'displayName?.endsWith(".t4x", ignoreCase = true) != true',
                      'return@submit'):
            self.assertIn(token, result)
        self.assertLess(result.index('displayName?.endsWith'), result.index('contentResolver.openInputStream'))
        self.assertIn('HubUiController(this, ::installHubPayload, ::openHubPayloadIntruder, ::hubSendToRepeater)', UI)
        self.assertIn('hubController?.close()', UI)
        self.assertIn('Route.HUB to hubButton', UI)
        self.assertIn('showIntruder(repeaterEditor?.text?.toString().orEmpty(), repeaterScheme, payloads.joinToString("\\n"))', UI)
        self.assertNotIn('addJavascriptInterface', UI)
        self.assertIn('addJavascriptInterface(HtmlAppBridge(scope), "T4x")', HUB_UI)
        runner = HUB_UI[HUB_UI.index('    private fun showHtmlAppRunner'):HUB_UI.index('    private inner class HtmlAppBridge')]
        for fragment in ('javaScriptEnabled = true', 'domStorageEnabled = false', 'allowFileAccess = false',
                         'allowContentAccess = false', 'setSupportMultipleWindows(false)',
                         'allowFileAccessFromFileURLs = false', 'allowUniversalAccessFromFileURLs = false',
                         'blockNetworkLoads = true', 'WebSettings.MIXED_CONTENT_NEVER_ALLOW',
                         'handler?.cancel()', '= true', 'shouldInterceptRequest',
                          'val htmlContent = "<!doctype html><html><head>$policy</head><body>$source</body></html>"',
                          'web.loadDataWithBaseURL("https://t4xsuite.local/", htmlContent, "text/html", "UTF-8", null)'):
            self.assertIn(fragment, runner)
        bridge = HUB_UI[HUB_UI.index('    private inner class HtmlAppBridge'):HUB_UI.index('    private fun <T> bridgeWorker')]
        for fragment in ('MAX_HTML_BRIDGE_HTTP_CALLS', 'MAX_CRT_APP_CALLS',
                         'ACTION_CREATE_DOCUMENT', 'PlainHttpRequest.MAX_HEAD'):
            self.assertIn(fragment, bridge)
        self.assertIn('HubEngine.validateHtmlAppBridgeRequest(methodRaw, url, headersJson, body)', HUB_UI)
        engine = (ROOT / 'src/dev/t4xsuite/hub/HubEngine.kt').read_text()
        self.assertIn('body.toByteArray(Charsets.UTF_8).size <= HubLimits.MAX_HTML_BRIDGE_REQUEST_BYTES', engine)
        for fragment in ('MAX_HTML_BRIDGE_RESPONSE_BYTES', 'MAX_HTML_BRIDGE_RESPONSE_HEADERS_BYTES'):
            self.assertIn(fragment, HUB_UI)
        self.assertIn('bodyBytes > HubLimits.MAX_REGEX_CONTENT_CHARS * 4L', HUB_UI)
        self.assertIn('row.responseBodySpooling', HUB_UI)
        self.assertIn('names.size >= HubLimits.MAX_CRT_APP_NAMES', HUB_UI)
        self.assertIn('hubController?.onPause()', UI)
        self.assertIn('hubController?.onResume()', UI)
        self.assertNotIn('handler?.proceed()', HUB_UI)
        self.assertNotIn('handler.proceed()', UI + HUB_UI)
        self.assertNotIn('TrustAll', UI + HUB_UI)
        browser = UI[UI.index('webView.webViewClient ='):UI.index('browserStatus = text("", 12, p.secondary)')]
        about = UI[UI.index('    private fun buildAboutPage()'):UI.index('    private fun isNewerVersion(')]
        self.assertNotIn('addJavascriptInterface', browser + about)
        manifest = ET.parse(ROOT / 'AndroidManifest.xml').getroot()
        android = '{http://schemas.android.com/apk/res/android}'
        permission_names = [node.get(android + 'name', '') for node in manifest.findall('uses-permission')]
        self.assertFalse(any('STORAGE' in name for name in permission_names))

    def test_hub_history_js_bridge_is_read_only_bounded_and_worker_owned(self):
        bridge = HUB_UI[HUB_UI.index('    private inner class HtmlAppBridge'):HUB_UI.index('    private fun <T> bridgeWorker')]
        listing = bridge[bridge.index('@JavascriptInterface fun listHistoryJs()'):bridge.index('@JavascriptInterface fun readHistoryJsBody(')]
        reading = bridge[bridge.index('@JavascriptInterface fun readHistoryJsBody('):bridge.index('        private fun responseHeader(')]
        for method in (listing, reading):
            self.assertIn('bridgeWorker(scope)', method)
            self.assertIn('HubEngine.isJavaScriptCapture(', method)
            self.assertIn('historyError(', method)
            for forbidden in ('Authorization', 'Cookie', 'addProperty("headers"', 'clearHistory(', 'restoreHistory(', 'httpRequest('):
                self.assertNotIn(forbidden, method)
        self.assertIn('ProxyRuntime.history().asSequence()', listing)
        self.assertIn('.take(250)', listing)
        for field in ('id', 'domain', 'method', 'status', 'url', 'mime', 'sizeBytes'):
            self.assertIn(f'addProperty("{field}"', listing)
        for token in ('ProxyRuntime.historyExchange(exchangeId)', '!row.responseBodySpooling',
                      'size in 0..8 * 1024 * 1024', 'ProxyRuntime.loadBody(it)',
                      'HubEngine.decodeJsResponseBytes(', 'maxChars = 1_048_576',
                      'generation == ProxyRuntime.historyGeneration', '=== row', 'scope.cancelled.get()'):
            self.assertIn(token, reading)
        self.assertLess(reading.index('HubEngine.isJavaScriptCapture('), reading.index('ProxyRuntime.loadBody(it)'))
        self.assertLess(reading.index('size in 0..8 * 1024 * 1024'), reading.index('ProxyRuntime.loadBody(it)'))
        self.assertIn('URI(url).host?.lowercase(java.util.Locale.ROOT)', bridge)
        self.assertIn('?: "unknown"', bridge)
        self.assertEqual(HUB_UI.count('addJavascriptInterface('), 1)
        self.assertNotIn('addJavascriptInterface', UI)

    def test_hub_has_independent_icon_pills_and_full_width_search(self):
        page = HUB_UI[HUB_UI.index('    fun createPage()'):HUB_UI.index('    fun setDockClearance')]
        pills = HUB_UI[HUB_UI.index('    private fun segmentButton'):HUB_UI.index('    private fun showModules')]
        for token in ('segments.addView(segment.target, LinearLayout.LayoutParams(0, dp(48), 1f)',
                      'marginEnd = dp(6)', 'body.addView(searchHost, params(top = 10))',
                      'FrameLayout.LayoutParams(-1, dp(42), Gravity.CENTER)',
                      'minimumHeight = dp(48)', 'dp(16), dp(16)', 'textSize = 13f',
                      'hint = "Search tools..."', 'setHintTextColor(0xFF8E9BAE.toInt())',
                      'searchSurface.background = searchBackground(focused)',
                      'if (searchQuery.isEmpty()) View.GONE else View.VISIBLE',
                      'FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END or Gravity.CENTER_VERTICAL)'):
            self.assertIn(token, page)
        self.assertNotIn('.84f', page)  # Dialog height ratios are unrelated to search width.
        for obsolete in ('segmentTrack', 'glassIndicator', 'positionGlassIndicator', 'val switcher'):
            self.assertNotIn(obsolete, HUB_UI)
        for token in ('HubSection.TOOLS -> "wrench"', 'HubSection.PAYLOADS -> "play"',
                      'HubSection.WIKI -> "book_bookmark"', 'dp(15), dp(15)', 'marginEnd = dp(6)',
                      'label(item.label, 13, SECONDARY, bold = true)', 'setSingleLine(true)',
                      'FrameLayout.LayoutParams(-1, dp(38), Gravity.CENTER)',
                      'hubSurface(0xCC0E1219.toInt(), 20, 0xFF283140.toInt())',
                      '0xFF111318.toInt()', '0x26D6B56D', '0x66D6B56D',
                      'duration = 200L', 'ValueAnimator.ofFloat(button.progress, end)',
                      'button.animator?.cancel()', 'LiquidMotion.enabled(button.target)',
                      'paintSegment(button, end)', 'onViewDetachedFromWindow',
                      'searchField?.hint = "Search ${section.label.lowercase()}..."',
                      '0xFF0D1016.toInt(), 21', '0x55D6B56D', 'if (focused) 1.5f else 1f'):
            self.assertIn(token, pills)
        self.assertIn('fun onPause() { paintSegments();', HUB_UI)
        self.assertIn('sectionButtons.values.forEach { it.animator?.cancel() }', HUB_UI)

    def test_hub_upload_footer_opens_github_externally_above_dock(self):
        page = HUB_UI[HUB_UI.index('    fun createPage()'):HUB_UI.index('    fun handleBack()')]
        footer = page[page.index('val footer = TextView(activity)'):]
        for token in ('text = "Upload your own .t4x tool here"', 'textSize = 12f',
                      'setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.ITALIC)',
                      'paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG', 'setTextColor(0xFFD6B56D.toInt())',
                      'setSingleLine(true)', 'ellipsize = TextUtils.TruncateAt.END', 'minHeight = dp(48)',
                      'gravity = Gravity.CENTER', 'setPadding(dp(16), 0, dp(16), 0)',
                      'contentDescription = "Upload your own .t4x tool here on GitHub"',
                      'background = null', 'isClickable = true', 'isFocusable = true', 'runCatching {',
                      'activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/tausifzaman/T4xSuite")))',
                      '.onFailure { toast(', 'addView(scroll, FrameLayout.LayoutParams(-1, -1))',
                      'addView(footer, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))',
                      'footer.addOnLayoutChangeListener', 'params.bottomMargin = bottom',
                      'val bottom = clearance + if (clearance > 0) dp(8) else 0',
                      'bottom + maxOf(dp(48), footer.height) + dp(8)', 'scroll.setPadding(0, 0, 0, padding)'):
            self.assertIn(token, footer)
        for forbidden in ('WebView', 'loadUrl', 'startService', 'startProxy', 'VpnService',
                          'RippleDrawable', 'ColorDrawable', 'shape(', 'actionButton(', 'Button(activity)'):
            self.assertNotIn(forbidden, footer)
        self.assertIn('hubPage.tag = Route.HUB', UI)
        self.assertIn('hubController?.setDockClearance(clearance)', UI)

    def test_hub_gold_smoke_cards_keep_grid_and_action_contracts(self):
        page = HUB_UI[HUB_UI.index('    fun createPage'):HUB_UI.index('    fun setDockClearance')]
        scroll = page[page.index('val scroll = ScrollView'):page.index('val header =')]
        self.assertIn('isFillViewport = false', scroll)
        self.assertIn('addView(body, FrameLayout.LayoutParams(-1, -2))', scroll)
        container = page[page.index('moduleHost = LinearLayout'):page.index('        paintSegments()')]
        self.assertIn('LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)', container)
        self.assertIn('weight = 0f', container)
        self.assertIn('contentFrame.addView(hubPage, FrameLayout.LayoutParams(MATCH, MATCH))', UI)
        grid = HUB_UI[HUB_UI.index('    private fun showModules'):HUB_UI.index('    private fun confirmDelete')]
        for token in ('selected.chunked(2)', 'LinearLayout.LayoutParams(0, dp(228), 1f)',
                      'host.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)',
                      'marginEnd = dp(8)', 'topMargin = dp(if (rowIndex == 0) 0 else 10)',
                      'visibility = View.INVISIBLE',
                      'setPadding(dp(14), dp(14), dp(14), dp(12))',
                      'hubSurface(0xFF0B0E14.toInt(), 16, 0x78D6B56D, 0xFF2E3644.toInt()',
                      'intArrayOf(0x26D6B56D, 0x10D6B56D, 0x05080A0E)',
                      '0xFF141820.toInt(), 12, 0x88D6B56D.toInt(), strokeWidth = 1.2f',
                      'renderModuleIcon(activity, module, dp(24))', 'dp(44), dp(44)',
                      'dp(28), dp(28)', '0xFF141820.toInt(), 14, 0x66D6B56D',
                      'if (!module.builtIn)', 'footer.addView(ImageButton(activity)',
                      'confirmDelete(module)', 'LinearLayout.LayoutParams(dp(48), dp(48))',
                      'updates[module.id]', 'label("Update", 10, GOLD',
                      'label(module.name, 14, FG, bold = true)', 'params(top = 10)',
                      'label(module.description, 12, 0xFFB8C4D2.toInt())',
                      'by ${module.author} · v${module.version}', 'label(credit, 11, GOLD)',
                      'params(top = 6)', 'HubSection.WIKI -> showWiki(module)',
                      'HubSection.PAYLOADS -> showPayloadPack(module)', 'HubSection.TOOLS -> openToolRunner(module)'):
            self.assertIn(token, grid)
        self.assertEqual(grid.count('maxLines = 2; ellipsize = TextUtils.TruncateAt.END'), 1)
        description = grid[grid.index('card.addView(label(module.description'):grid.index('        return card')]
        self.assertIn('maxLines = 5; ellipsize = TextUtils.TruncateAt.END', description)
        spacer = 'card.addView(View(activity), LinearLayout.LayoutParams(0, 0, 1f))'
        self.assertEqual(grid.count(spacer), 1)
        self.assertLess(description.index('params(top = 6)'), description.index(spacer))
        self.assertLess(description.index(spacer), description.index('footer.addView(label(credit'))
        self.assertNotIn('minimumHeight =', grid[:grid.index('val footer =')])
        self.assertNotIn('LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)', grid)
        self.assertIn('maxLines = 1; ellipsize = TextUtils.TruncateAt.END', grid)
        title = grid[grid.index('card.addView(label(module.name'):grid.index('card.addView(label(module.description')]
        self.assertIn('params(top = 10)', title)
        footer = description[description.index('val footer ='):]
        for token in ('orientation = LinearLayout.HORIZONTAL', 'gravity = Gravity.CENTER_VERTICAL',
                      'LinearLayout.LayoutParams(0, -2, 1f)',
                      'card.addView(footer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)))',
                      'minimumWidth = dp(48); minimumHeight = dp(48)',
                      'shape(0xFF161215.toInt(), 6, 0xFF4A2528.toInt()), dp(13), dp(13), dp(13), dp(13)',
                      'setPadding(dp(17.5f), dp(17.5f), dp(17.5f), dp(17.5f))',
                      'override fun getPadding(padding: android.graphics.Rect)', 'confirmDelete(module)'):
            self.assertIn(token, footer)
        self.assertNotIn('params(top =', footer)
        top = grid[grid.index('val topRow ='):grid.index('card.addView(label(module.name')]
        self.assertIn('topRow.addView(label("Update"', top)
        self.assertNotIn('ImageButton', top)
        self.assertNotIn('management', grid)
        self.assertNotIn('LinearLayout.LayoutParams(0, -1, 1f)', grid)
        self.assertNotIn('LinearLayout.LayoutParams(-1, 0, 1f)', grid)
        self.assertEqual(grid.count('weight ='), 1)
        row_params = grid[grid.index('host.addView(row,'):grid.index('    private fun moduleCard')]
        self.assertIn('weight = 0f', row_params)
        self.assertIn('orientation = LinearLayout.HORIZONTAL', grid[:grid.index('    private fun moduleCard')])
        surface = HUB_UI[HUB_UI.index('    internal class HubSurface'):HUB_UI.index('    fun createPage')]
        for token in ('LinearGradient', 'Shader.TileMode.CLAMP', 'Paint.Style.STROKE',
                      'rect.inset(rimWidth / 2f, rimWidth / 2f)', 'paint.alpha = drawableAlpha'):
            self.assertIn(token, surface)

    def test_html_app_dialog_has_finite_root_and_weighted_body_with_owned_cleanup(self):
        runner = HUB_UI[HUB_UI.index('    private fun showHtmlAppRunner'):HUB_UI.index('    private inner class HtmlAppBridge')]
        for token in ('val targetHeight = (activity.resources.displayMetrics.heightPixels * 0.82f).toInt()',
                      'scrollContent = false, targetHeight = targetHeight',
                      'setBackgroundColor(0xFF080A0E.toInt())', 'miniApps.add(web)', 'miniApps.remove(web)',
                      'web.stopLoading(); web.removeJavascriptInterface("T4x"); web.destroy()'):
            self.assertIn(token, runner)
        dialog = HUB_UI[HUB_UI.index('    private fun showRunnerDialog'):HUB_UI.index('    private fun inputField')]
        for token in ('targetHeight: Int? = null', 'orientation = LinearLayout.VERTICAL',
                      'if (targetHeight != null) layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, targetHeight)',
                      'if (targetHeight != null) card.layoutParams = card.layoutParams.apply { height = targetHeight }',
                      'card.addView(header, params(bottom = 10))',
                      'card.addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))',
                      'if (scrollContent) ScrollView', 'else content',
                      'setLayout((activity.resources.displayMetrics.widthPixels * 0.94f).toInt(),\n'
                      '                targetHeight ?: (activity.resources.displayMetrics.heightPixels * .84f).toInt())',
                      'runnerScopes[dialog] = scope', 'scope.cancel()', 'onDismiss()'):
            self.assertIn(token, dialog)
        self.assertLess(dialog.index('layoutParams ='), dialog.index('AlertDialog.Builder'))
        self.assertLess(dialog.index('card.addView(header'), dialog.index('card.addView(body'))
        self.assertLess(dialog.index('dialog.show()'), dialog.index('setLayout('))
        self.assertLess(dialog.index('dialog.show()'), dialog.index('card.layoutParams ='))
        self.assertLess(dialog.index('card.layoutParams ='), dialog.index('setLayout('))
        params = HUB_UI[HUB_UI.index('    private fun params('):]
        self.assertIn('LinearLayout.LayoutParams(-1, -2)', params)  # Header stays wrap-content.

    def test_hub_script_fetch_failures_skip_only_the_failed_script_and_preserve_cancellation(self):
        for start, end in (('analyzeWebsite', 'analyzeUrlList'), ('analyzeUrlList', 'analyzeHistoryCapture')):
            runner = HUB_UI[HUB_UI.index('    private fun ' + start):HUB_UI.index('    private fun ' + end)]
            for token in ('runCatching { fetchText(', 'scope.cancelled.get()', 'Thread.currentThread().isInterrupted',
                          'it is InterruptedException', 'throw InterruptedException()', 'skipped++; return@forEachIndexed',
                          'addFindings(findings, HubEngine.runRegexExtract', '$skipped skipped', 'publishFindings('):
                self.assertIn(token, runner)
            self.assertLess(runner.index('runCatching { fetchText('), runner.rindex('addFindings('))
        website = HUB_UI[HUB_UI.index('    private fun analyzeWebsite'):HUB_UI.index('    private fun analyzeUrlList')]
        self.assertLess(website.index('HubEngine.extractInlineScripts(html)'), website.index('scripts.forEachIndexed'))
        normalize = HUB_UI[HUB_UI.index('    private fun normalizeHttpUrl'):HUB_UI.index('    private fun normalizeScriptUrl')]
        self.assertIn('HubEngine.normalizeHttpUrl(value)', normalize)

    def test_html_app_ime_focus_is_enabled_after_show_without_weakening_sandbox(self):
        runner = HUB_UI[HUB_UI.index('    private fun showHtmlAppRunner'):HUB_UI.index('    private inner class HtmlAppBridge')]
        for token in ('isFocusable = true', 'isFocusableInTouchMode = true', 'requestFocus()',
                      'allowFileAccess = false', 'allowContentAccess = false',
                      'setSupportMultipleWindows(false)', 'blockNetworkLoads = true',
                      'shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true',
                      'shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean = true',
                      'handler?.cancel()', 'return blockedResource()'):
            self.assertIn(token, runner)
        self.assertLess(runner.index('isFocusableInTouchMode = true'), runner.index('requestFocus()'))
        self.assertLess(runner.index('requestFocus()'), runner.index('showRunnerDialog('))
        dialog = HUB_UI[HUB_UI.index('    private fun showRunnerDialog'):HUB_UI.index('    private fun inputField')]
        ime = dialog[dialog.index('dialog.show()'):dialog.index('// AlertDialog may replace')]
        for token in ('if (content is WebView) dialog.window?.apply {', 'clearFlags(',
                      'android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or',
                      'android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM',
                      'setSoftInputMode(', 'android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or',
                      'android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE'):
            self.assertIn(token, ime)
        self.assertLess(ime.index('dialog.show()'), ime.index('clearFlags('))

    def test_hub_segment_vectors_match_pinned_font_awesome_geometry(self):
        import hashlib
        android = '{http://schemas.android.com/apk/res/android}'
        # SHA-256 of exact upstream path strings, independently compared with the 6.7.2 SVGs.
        fixtures = (
            ('wrench', 'wrench', '0', '9c2cfa7637f42f2d33e35fa637760db4a05676c4371e448dac851c4423c39a0f'),
            ('book_bookmark', 'book-bookmark', '1.5', 'ac5c37eadbf3da6f65867841ed49e4ebc524536969f11ab7d590d6e24ac03921'),
        )
        for resource, source, translate, digest in fixtures:
            path = ROOT / f'res/drawable/ic_liquid_{resource}.xml'
            vector = ET.parse(path).getroot()
            for key, value in (('width', '18dp'), ('height', '18dp'), ('viewportWidth', '24'), ('viewportHeight', '24')):
                self.assertEqual(vector.get(android + key), value)
            group = vector.find('group')
            self.assertEqual(group.get(android + 'scaleX'), '0.046875')
            self.assertEqual(group.get(android + 'scaleY'), '0.046875')
            self.assertEqual(group.get(android + 'translateX', '0'), translate)
            geometry = group.find('path')
            self.assertEqual(geometry.get(android + 'fillColor'), '#FFFFFFFF')
            self.assertEqual(hashlib.sha256(geometry.get(android + 'pathData').encode()).hexdigest(), digest)
            self.assertEqual(len(vector.findall('.//path')), 1)
            self.assertFalse(any('stroke' in key.lower() or key == android + 'tint' for node in vector.iter() for key in node.attrib))
            self.assertIn('CC BY 4.0 https://creativecommons.org/licenses/by/4.0/', path.read_text())
            self.assertIn(f'/6.7.2/svgs/solid/{source}.svg', path.read_text())

    def test_dock_blur_samples_only_static_wallpaper_never_route_children_or_text(self):
        dock = LIQUID[LIQUID.index("fun dock(wallpaperHost:"):LIQUID.index("fun dockItems(")]
        source = LIQUID[LIQUID.index("private class DockWallpaper"):LIQUID.index("private class DockRim")]
        self.assertIn("if (Build.VERSION.SDK_INT >= 31)", dock)
        self.assertIn("DockWallpaper(context, wallpaperHost, wallpaper, dp(18).toFloat())", dock)
        self.assertIn("val tabs = liquid.dock(wallpaperHost, wallpaper)", UI)
        self.assertIn("val overscan = dp(24)", dock)
        self.assertIn("setMargins(-overscan, -overscan, -overscan, -overscan)", dock)
        self.assertIn("clipChildren = false", dock)
        self.assertIn("wallpaper.draw(canvas)", source)
        self.assertIn("wallpaperHost.getLocationInWindow(sourceLocation)", source)
        self.assertIn("offsetX == x && offsetY == y && sourceWidth == w && sourceHeight == h) return", source)
        self.assertEqual(source.count("RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP)"), 1)
        self.assertIn("!canvas.isHardwareAccelerated", source)
        self.assertIn("canvas.translate(offsetX.toFloat(), offsetY.toFloat())", source)
        self.assertIn("addOnGlobalLayoutListener(positionListener)", source)
        self.assertIn("removeOnGlobalLayoutListener(positionListener)", source)
        self.assertIn("setRenderEffect(null)", source)
        self.assertNotIn("setRenderEffect", dock)  # Not the container/labels/icons.
        for forbidden in ("RenderNode", "beginRecording", "onDescendantInvalidated", "OnPreDrawListener"):
            self.assertNotIn(forbidden, LIQUID)
        self.assertNotIn('dispatchDraw', source + dock)  # Address-only stroke may draw after its children.
        for forbidden in ("Bitmap.createBitmap", "PixelCopy", "rootView.draw", "wallpaperHost.draw(", "postDelayed", "postInvalidateOnAnimation"):
            self.assertNotIn(forbidden, source)

    def test_dock_fallback_has_translucent_obsidian_sheen_and_gradient_rim(self):
        dock = LIQUID[LIQUID.index("fun dock(wallpaperHost:"):LIQUID.index("fun dockItems(")]
        rim = LIQUID[LIQUID.index("private class DockRim"):LIQUID.index("private class DockIndicator")]
        self.assertIn('Color.parseColor("#E0080A0E")', dock)
        self.assertLess(int("E0", 16) / 255, int("F2", 16) / 255)
        for token in ('"#0CFFFFFF"', '"#08D6B56D"', '"#18080A0E"'):
            self.assertIn(token, dock)
        self.assertIn("GradientDrawable.Orientation.TL_BR", dock)
        self.assertIn("LayerDrawable(arrayOf(base, sheen, frost))", dock)
        self.assertIn("foreground = DockRim(radius, dp(1).toFloat())", dock)
        self.assertIn("LinearGradient", rim)
        self.assertIn('Color.parseColor("#40FFFFFF"), Color.parseColor("#10FFFFFF")', rim)
        self.assertIn("style = Paint.Style.STROKE", rim)

    def test_browser_and_about_clearance_is_a_native_parent_inset_not_page_padding(self):
        viewport = LIQUID[LIQUID.index("class DockBrowserViewport"):LIQUID.index("fun addressCapsule()")]
        self.assertIn("browser: View, private val ui: LiquidUi) : FrameLayout(context)", viewport)
        self.assertIn("clipToPadding = true", viewport)
        self.assertIn("addView(browser, FrameLayout.LayoutParams(-1, -1))", viewport)
        self.assertIn("setPadding(0, 0, 0, clearance)", viewport)
        self.assertIn("if (paddingBottom == clearance) return", viewport)
        for forbidden in ("evaluateJavascript", "loadUrl", "loadData", "setOnTouchListener", "requestDisallowInterceptTouchEvent(", ".settings", "WebViewClient", "getContentHeight", "onInterceptTouchEvent", "ScrollView"):
            self.assertNotIn(forbidden, viewport)

    def test_editor_decoration_never_rewrites_request_or_selection(self):
        editor_style = LIQUID[LIQUID.index("fun editor("):LIQUID.index("fun methodColor(")]
        for forbidden in ("setText(", ".text =", "replace(", "setSelection(", "setSpan("):
            self.assertNotIn(forbidden, editor_style)
        highlighter = LIQUID[LIQUID.index('fun highlightHttp('):LIQUID.index('\n}\n', LIQUID.index('fun highlightHttp('))]
        for forbidden in ('setText(', '.text =', '.replace(', 'setSelection(', 'Selection.setSelection'):
            self.assertNotIn(forbidden, highlighter)
        for required in ('HttpInk::class.java', 'HttpBold::class.java', 'removeSpan', 'SPAN_EXCLUSIVE_EXCLUSIVE',
                         '128 * 1024', 'budget = 5000', 'colors.success', 'colors.gold', 'statusColor(code)', 'methodColor(method.value)', 'colors.cyan'):
            self.assertIn(required, highlighter)
        self.assertIn('class HttpInk(color: Int) : ForegroundColorSpan(color)', LIQUID)
        self.assertIn('class HttpBold : StyleSpan(Typeface.BOLD)', LIQUID)
        watcher = UI[UI.index('addTextChangedListener(object : TextWatcher', UI.index('repeaterEditor = EditText')):UI.index('requestPanel.addView(repeaterEditor')]
        self.assertIn('HttpMessageEditor.fromCurl(s.toString())', watcher)
        self.assertIn('liquid.highlightHttp(s)', watcher)
        self.assertNotIn('setSelection(', watcher)
        self.assertIn("setHorizontallyScrolling(true)", LIQUID)
        self.assertIn("initialEditorText = editor.text.toString()", UI)
        self.assertIn("takeIf { it != initialEditorText }", UI)
        self.assertIn("request.continueOriginal()", UI)
        self.assertIn("response.continueOriginal()", UI)

    def test_repeater_request_highlighter_http2(self):
        highlighter = LIQUID.split('fun highlightHttp(', 1)[1]
        literal = highlighter.split('val request = Regex(', 1)[1].split(').matchEntire(first)', 1)[0]
        pattern = re.compile(ast.literal_eval(literal))
        for version in ('1.1', '2', '2.0'):
            match = pattern.fullmatch(f'POST /post HTTP/{version}')
            self.assertIsNotNone(match, version)
            self.assertEqual(match.groups(), ('POST', '/post'))
        for version in ('2.1', '2x0', '3'):
            self.assertIsNone(pattern.fullmatch(f'POST /post HTTP/{version}'))

    def test_live_cards_preserve_identity_and_only_show_known_metrics(self):
        self.assertIn('"request:${it.exchange.id}"', UI)
        self.assertIn('"response:${it.exchange.id}"', UI)
        self.assertIn('if (key !in pauseCards)', UI)
        # Filtering may move a row or reassign its holder; identity and expansion follow the ID.
        self.assertIn('override fun hasStableIds() = true', HISTORY)
        self.assertIn('override fun getItemId(position: Int) = getItem(position)?.id ?: Long.MIN_VALUE', HISTORY)
        self.assertIn('expanded = id in historyExpanded', HISTORY)
        self.assertIn('historyAnchorPosition(page, next, first, anchorId)', HISTORY)
        self.assertIn('list.setSelectionFromTop(position, offset)', HISTORY)
        history = HISTORY[HISTORY.index('    private fun renderHistory()'):HISTORY.index('    private inner class HistoryViewHolder(')]
        paused = UI[UI.index('    private fun renderPaused()'):UI.index('    private fun aiTrigger(')]
        self.assertNotIn("rows.removeAllViews()", history)
        self.assertNotIn("rows.removeAllViews()", paused)
        self.assertIn("exchange.elapsedMs > 0", HISTORY)
        self.assertIn('if (request) return section(historyRequestLine(exchange))', HISTORY)
        # Only the Request inspector rewrites the line, and only for a real HTTP/2 row.
        line = HISTORY[HISTORY.index('    private fun historyRequestLine('):HISTORY.index('    private fun withHistoryExchange(')]
        for fragment in ('exchange.protocol != "HTTP/2"', 'exchange.request.isEmpty()', 'first.size != 3',
                         'first[2] != "HTTP/1.1"', '"${first[0]} ${first[1]} HTTP/2"'):
            self.assertIn(fragment, line)
        self.assertNotIn('exchange.request =', line)
        self.assertIn('private fun historyRequestForRepeater(exchange: ProxyExchange): String = historyRequestLine(exchange)', HISTORY)
        self.assertIn('if (exchange.responseHeaders.isEmpty()) return "No response was captured.', HISTORY)
        self.assertIn('exchange.elapsedMs, exchange.responseHeaders.hashCode()', HISTORY)
        self.assertIn('meta.text = "${exchange.time} · $protocol\\n${exchange.state.name.lowercase(java.util.Locale.ROOT)}$timing"', HISTORY)
        self.assertIn("Encrypted tunnel", HISTORY)
        self.assertIn("LiquidMotion.expand(detailPanel, expanded)", HISTORY)

    def test_motion_accessibility_and_large_text_have_native_fallbacks(self):
        for timing in ("PRESS = 140L", "TAB = 240L", "CARD = 200L", "STATUS = 280L"):
            self.assertIn(timing, LIQUID)
        self.assertIn("ValueAnimator.areAnimatorsEnabled()", LIQUID)
        self.assertIn("ANIMATOR_DURATION_SCALE", LIQUID)
        self.assertIn("onViewDetachedFromWindow", LIQUID)
        self.assertIn("v.animate().cancel()", LIQUID)
        self.assertNotIn("repeatCount", LIQUID)
        self.assertIn('info.className = "android.widget.Button"', LIQUID)
        self.assertIn("fontScale > 1.25f", UI)
        self.assertIn("WindowInsets.Type.ime()", UI)
        for state in ("SENDING", "CANCEL REQUESTED", "SUCCESS", "FAILURE", "CANCELLED"):
            self.assertIn(f'"{state}"', UI)

    def test_browser_errors_are_not_overwritten_by_loading_progress(self):
        progress = UI[UI.index('override fun onProgressChanged'):UI.index('webView.webViewClient =')]
        self.assertNotIn('browserStatus', progress)
        tls = UI[UI.index('override fun onReceivedSslError'):UI.index('        val browserViewport =')]
        self.assertIn("handler.cancel()", tls)
        self.assertIn('browserStatus?.setTextColor(p.error)', tls)
        self.assertIn('browserStatus?.text = "TLS certificate rejected. Install your exported CA for inspection, or check the site\'s certificate."', tls)
        self.assertIn('browserStatus?.visibility = View.VISIBLE', tls)
        self.assertIn('accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE', tls)
        self.assertIn("document.getElementById('js-status').textContent='JS Engine Ready'", UI)

    def test_wallpaper_has_valid_artwork_center_crop_and_bounded_scrim(self):
        artwork = (ROOT / 'res/drawable/bg_obsidian_vibe.jpg').read_bytes()
        self.assertTrue(artwork)
        self.assertFalse((ROOT / 'bg_obsidian_vibe.jpg').exists())
        wallpaper = LIQUID[LIQUID.index('fun wallpaper()'):LIQUID.index('private fun material(')]
        for fragment in ('"bg_obsidian_vibe"', 'inScaled = false', 'maxOf(bounds.width()', 'matrix.setScale(scale, scale)',
                         'matrix.postTranslate(', 'canvas.drawBitmap(image, matrix, paint)', 'canvas.drawRect(bounds, scrim)', 'Color.parseColor(WALLPAPER_SCRIM)'):
            self.assertIn(fragment, wallpaper)
        self.assertIn('val wallpaper = liquid.wallpaper()', UI)
        self.assertIn('background = wallpaper', UI)
        self.assertIn('addView(page, FrameLayout.LayoutParams(MATCH, MATCH))', UI)
        self.assertIn('setContentView(wallpaperHost)', UI)
        shell = UI[UI.index('val page = LinearLayout(this)'):UI.index('val top = LinearLayout(this)')]
        self.assertNotIn('setBackgroundColor', shell)
        doc = (ROOT / 'architecture.md').read_text()
        for path in ("bg_obsidian_vibe.jpg", "res/drawable/bg_obsidian_vibe.jpg"):
            self.assertIn(f"`{path}`", doc)

    def test_wallpaper_reports_approved_scrim_contrast_limit_and_dock_remains_readable(self):
        colors = palette("res/values/colors.xml")
        # White is a conservative RGB upper bound for the supplied JPEG.
        # User explicitly retained the old scrim after reviewing the contrast regression.
        # One code value of headroom is included for compositing quantization.
        self.assertIn('WALLPAPER_SCRIM = "#A8080A0E"', LIQUID)
        self.assertIn('GLASS_TOP_ALPHA = 0xE0', LIQUID)
        self.assertIn('GLASS_BOTTOM_ALPHA = 0xD6', LIQUID)
        background = composite("#A8080A0E", "#FFFFFF")
        background = "#" + "".join(f"{int(background[i:i+2],16)+1:02X}" for i in (1,3,5))
        self.assertEqual(background, "#5D5F61")
        self.assertGreaterEqual(contrast(colors['liquid_text'], background), 4.5)
        # Do not certify 4.5:1 for these inks on bright wallpaper: this is a recorded limitation.
        for ink in ("secondary", "accent", "cyan", "success", "warning"):
            self.assertLess(contrast(colors[f"liquid_{ink}"], background), 4.5, ink)
            self.assertGreaterEqual(contrast(colors[f"liquid_{ink}"], background), 3.0, ink)
        # White is a conservative bound for translucent fallback over any route.
        self.assertGreaterEqual(contrast(colors['liquid_error'], colors['liquid_background']), 4.5)
        self.assertIn('background = liquid.shape(p.background, 12)', UI)
        fill = composite("#0CFFFFFF", composite("#E0080A0E", "#FFFFFF"))
        for ink, tint in (("secondary", "#00000000"), ("accent", "#28D6B56D")):
            bg = composite(tint, fill)
            bg = "#" + "".join(f"{int(bg[i:i+2],16)+1:02X}" for i in (1,3,5))
            for ripple in ("#00000000", "#30000000"):
                self.assertGreaterEqual(contrast(colors[f"liquid_{ink}"], composite(ripple, bg)), 4.5, ink)

    def test_button_specular_is_rounded_inset_and_cacheable_not_a_horizontal_strip(self):
        material = LIQUID[LIQUID.index("private fun material("):LIQUID.index("fun glass(")]
        for fragment in ("RoundedSpecular((radius - inset)", "setLayerInset(4, inset, inset, inset, inset)",
                         "rect.inset(stroke / 2, stroke / 2)", "Paint.Style.STROKE", "LinearGradient",
                         "canvas.drawRoundRect", "override fun getConstantState()", "newDrawable(): Drawable = RoundedSpecular",
                         'Color.parseColor("#18080A0E")'):
            self.assertIn(fragment, material)
        self.assertNotIn("setLayerHeight", material)
        self.assertNotIn("Gravity.TOP", material)
        self.assertIn('val ripple = if (danger) Color.parseColor("#30000000") else colors.ripple', LIQUID)

    def test_mode_chip_is_accessible_and_status_labels_reflow_at_actual_width(self):
        chip = (LIQUID[LIQUID.index("fun browserModeChip()"):LIQUID.index('    /** History toolbar only:')]
                + LIQUID[LIQUID.index('    private fun inlineToolbarButton('):LIQUID.index('    /** Sibling of the route host:')])
        self.assertIn('liquid.browserModeChip().apply { text = "Mobile view" }', UI)
        self.assertIn('browserChip("Clear Data", danger = true, click = click)', chip)
        self.assertIn('button(label, danger = danger, click = click)', chip)
        self.assertIn('contentDescription = "Clear Data. Clear this app\'s browser data', chip)
        self.assertIn('inlineToolbarButton(label, inset = 9, danger = danger, click = click)', chip)
        self.assertIn('textSize = 11.5f', chip)
        self.assertIn('Typeface.create("sans-serif-medium", Typeface.NORMAL)', chip)
        self.assertIn('setPadding(dp(7), 0, dp(7), 0)', chip)
        self.assertIn('minWidth = dim("touch_target"); minHeight = dim("touch_target")', chip)
        ordinary = chip[:chip.index('    fun browserEngineChip(')] + chip[chip.index('    fun browserRefreshChip('):]
        self.assertNotIn("setSingleLine(true)", ordinary)
        refresh = LIQUID[LIQUID.index('fun browserRefreshChip('):LIQUID.index('    /** Browser-only 30dp flat visuals;')]
        for fragment in ('android.widget.ImageButton(context)', 'ic_liquid_refresh', 'setLayerSize(0, dp(15), dp(15))',
                         'setLayerGravity(0, Gravity.CENTER)', 'imageTintList = ink',
                         'shape(0xFF0F141D.toInt(), 14, 0xFF232B38.toInt())',
                         '0, dp(9), 0, dp(9)', 'contentDescription = "Refresh page"'):
            self.assertIn(fragment, refresh)
        self.assertNotIn('browserChip("Refresh"', refresh)
        metadata = UI[UI.index('        fun textWidth(label: TextView'):UI.index('        browserProgress = ProgressBar')]
        for fragment in ('text("•", 18, 0xFF8E9BAE.toInt())',
                         'gravity = Gravity.START or Gravity.CENTER_VERTICAL', 'setSingleLine(true)',
                         'contentDescription = "Proxy stopped"', 'label.paint.measureText(value.toString())',
                         'textWidth(modeChip, "Mobile view")', 'textWidth(modeChip, "Desktop view")',
                         'val actionChips = listOf(refreshChip, sourceChip, modeChip, clearDataChip)',
                         'val actionGap = dp(2)', 'sumOf(::actionWidth)', 'screenWidthDp < 360',
                         'available < chipWidth + statusWidth + actionGap',
                         'val statusWidth = identityWidth + dp(2)', 'width = if (stacked) MATCH else identityWidth',
                         'marginStart = dp(4)', 'private fun applyDensity(compact: Boolean, dense: Boolean)',
                         'val horizontal = if (dense) dp(3) else dp(7)',
                         'if (available < statusWidth + actionGap + actionsWidth())',
                         'if (stacked) VERTICAL else HORIZONTAL',
                         'metadataSpacer.visibility = if (stacked) View.GONE else View.VISIBLE',
                         'actionChips.forEachIndexed { index, chip ->',
                         'marginStart = if (index > 0) actionGap else 0',
                         'orientation = HORIZONTAL',
                         'marginStart = if (stacked) 0 else actionGap',
                         'topMargin = if (stacked) actionGap else 0',
                         'width = if (stacked) MATCH else chipWidth',
                         'width = actionWidth(chip)', 'val browserActionsHost = HorizontalScrollView(this)',
                         'addView(metadataSpacer, LinearLayout.LayoutParams(0, 0, 1f))'):
            self.assertIn(fragment, metadata)
        self.assertLess(metadata.index('addView(browserIdentity,'), metadata.index('addView(metadataSpacer,'))
        self.assertLess(metadata.index('addView(metadataSpacer,'), metadata.index('addView(browserActionsHost,'))
        self.assertIn('browserProxyStatus?.contentDescription = if (running) "Proxy active" else "Proxy stopped"', UI)
        self.assertIn('browserProxyStatus?.setTextColor(if (running) 0xFF76C182.toInt() else 0xFF8E9BAE.toInt())', UI)
        for fragment in ('val mode = if (desktopMode) "Desktop view" else "Mobile view"',
                         'modeChip.isSelected = desktopMode', 'modeChip.contentDescription',
                         '"Switch to Mobile view" else "Switch to Desktop view"',
                         'Mobile view. Desktop view unavailable: WebView Chrome version not reported.',
                         'modeChip.stateDescription = mode'):
            self.assertIn(fragment, UI)
        self.assertIn('minHeight = dim("touch_target")', LIQUID)

    def test_browser_and_history_inline_buttons_are_flat_accessible_and_wrap_without_clipping(self):
        baseline = LIQUID
        helper = (baseline[baseline.index('    /** Browser-only 30dp flat visuals;'):baseline.index('    /** Proxy-only compact solid controls:')]
                  + baseline[baseline.index('    private fun inlineToolbarButton('):baseline.index('    /** Sibling of the route host:')])
        for token in ('inlineToolbarButton(label, inset = 9, danger = danger, click = click)',
                      'inlineToolbarButton(label, inset = 7, click = click)',
                      'button(label, danger = danger, click = click)',
                      'minWidth = dim("touch_target"); minHeight = dim("touch_target")', 'textSize = 12f',
                      'includeFontPadding = false', 'setLineSpacing(0f, 1f)', 'setHorizontallyScrolling(false)',
                      'ellipsize = null', 'setPadding(dp(8), 0, dp(8), 0)', 'StateListDrawable()',
                      'shape(if (danger) colors.background else colors.panel, 6)', 'RippleDrawable(',
                      '0, dp(inset), 0, dp(inset)', 'padding.setEmpty(); return false', 'elevation = 0f'):
            self.assertIn(token, helper)
        flow = (helper[:helper.index('    /** History protocol filter:')] +
                helper[helper.index('    /** History-card text actions'):])  # Pills are intentionally single-line.
        for forbidden in ('setSingleLine', 'maxLines', 'setStroke', 'LayerDrawable', 'scaleX'):
            self.assertNotIn(forbidden, flow)
        self.assertNotIn('buttonBackground(', helper[helper.index('    private fun inlineToolbarButton('):])
        self.assertNotIn('buttonBackground(', helper)
        self.assertIn('styleCardTextButton(this, selected = selected)', helper)
        self.assertEqual(48 - 2 * 10, 28)
        self.assertEqual(48 - 2 * 7, 34)
        shared = LIQUID[LIQUID.index('    fun styleButton('):LIQUID.index('    fun buttonBackground(')]
        self.assertIn('danger -> colors.error', shared)
        self.assertIn('-android.R.attr.state_enabled', shared)
        colors = palette('res/values/colors.xml')
        for danger in (False, True):
            ink = colors['liquid_error' if danger else 'liquid_text']
            fill = colors['liquid_background' if danger else 'liquid_surface']
            ripple = '#30000000' if danger else colors['liquid_ripple']
            self.assertGreaterEqual(contrast(ink, fill), 4.5)
            self.assertGreaterEqual(contrast(ink, composite(ripple, fill)), 4.5)

    def test_history_toolbar_has_three_width_sharing_untruncated_buttons_and_original_actions(self):
        toolbar = HISTORY[HISTORY.index('        val toolbar = liquid.row()', HISTORY.index('    private fun buildHistoryPage()')):
                     HISTORY.index('        val protocolRow =', HISTORY.index('    private fun buildHistoryPage()'))]
        # Only the icon accent and label ink are per-button; the glass body is shared.
        for token in ('historySave = historyActionButton("Save session", "ic_liquid_export",\n'
                      '            0xFFD6B56D.toInt(), 0xFFE6ECF5.toInt(), 0x1FFFFFFF) {',
                      'chooseSessionDocument(save = true)',
                      'historyLoad = historyActionButton("Load session", "ic_liquid_upload",\n'
                      '            0xFF9FB0C7.toInt(), 0xFFE6ECF5.toInt(), 0x1FFFFFFF) {',
                      'chooseSessionDocument(save = false)',
                      'historyActionButton("Clear history", "ic_liquid_trash",\n'
                      '            0xFFD96B66.toInt(), 0xFFE7B8B6.toInt(), 0x1AD96B66) {\n'
                      '            resetHistoryPage(clearCards = true)\n'
                      '            proxy.clearHistory()\n'
                      '            renderHistory()', 'contentDescription = "Clear in-memory history"',
                      'content.addView(toolbar, controlsLayout())'):
            self.assertIn(token, toolbar)
        self.assertEqual(toolbar.count('LinearLayout.LayoutParams(0, controlHeight, 1f)'), 3)
        self.assertEqual(toolbar.count('marginStart = dp(6)'), 2)
        for token in ('HorizontalScrollView', 'maxLines', 'ellipsize', 'LayoutParams(CONTENT, CONTENT)',
                      'dp(38)', 'topMargin', 'bottomMargin'):
            self.assertNotIn(token, toolbar)
        # Finite equal slots fill the row with 6dp gaps and at least 48dp width on narrow displays.
        # Labels stay single-line; the scoped helper supplies compact padding and icons.
        for screen in (240, 280, 320, 360, 393, 411, 480, 600, 840, 1024):
            available = screen - 40  # Existing root horizontal padding is unchanged.
            slot = (available - 12) / 3
            self.assertGreaterEqual(slot, 48)
            self.assertAlmostEqual(3 * slot + 12, available)
        # 360dp phones keep the 13dp icon, 5dp gap, label and 6dp inner padding untruncated.
        self.assertGreaterEqual((360 - 40 - 12) / 3, 13 + 5 + 6 * 2 + 65)

    def test_history_protocol_filter_pills_are_slim_scrollable_and_default_to_all(self):
        page = HISTORY[HISTORY.index('    private fun buildHistoryPage()'):HISTORY.index('    private fun resetHistoryPage(')]
        bar = page[page.index('        val protocolRow ='):page.index('        historyEmpty =')]
        for token in ('for ((index, label) in listOf("All", "HTTP", "WebSocket", "SSE", "gRPC").withIndex())',
                      'liquid.historyProtocolPill(label, historyProtocol == label)',
                      'selectHistoryProtocol(label)', 'isFillViewport = true',
                      'isHorizontalScrollBarEnabled = false',
                      'pill.minHeight = controlHeight', 'LinearLayout.LayoutParams(CONTENT, controlHeight)',
                      'marginStart = dp(4)', 'FrameLayout.LayoutParams(CONTENT, controlHeight)',
                      'View.MeasureSpec.makeMeasureSpec(controlHeight, View.MeasureSpec.EXACTLY)',
                      'content.addView(protocolScroll, controlsLayout())',
                      'styleHistoryProtocolPill(pill, historyProtocol == label)'):
            self.assertIn(token, bar)
        self.assertNotIn('LayoutParams(0,', bar)
        self.assertNotIn('weight', bar)
        self.assertIn('@Volatile private var historyProtocol = "All"', HISTORY)
        style = LIQUID[LIQUID.index('    fun historyProtocolPill('):LIQUID.index('    /** History-card text actions')]
        for token in ('textSize = 11.5f', 'minWidth = dim("touch_target")', 'minHeight = dim("touch_target")',
                      'setPadding(dp(9), 0, dp(9), 0)', 'styleHistoryProtocolPill(this, selected)',
                      'val fill = if (selected) 0xFFD6B56D.toInt() else 0xFF141922.toInt()',
                      'val border = if (selected) 0xFFD6B56D.toInt() else 0xFF232B38.toInt()',
                      'val ink = if (selected) 0xFF080A0E.toInt() else 0xFFC5D0DC.toInt()',
                      'shape(fill, 14, border)', '0, dp(10), 0, dp(10)'):
            self.assertIn(token, style)
        scoped = HISTORY[HISTORY.index('    private fun styleHistoryProtocolPill('):HISTORY.index('    private fun historyActionButton(')]
        for token in ('liquid.styleHistoryProtocolPill(pill, selected)',
                      'pill.textSize = 12f', 'as android.graphics.drawable.RippleDrawable',
                      'for (index in 0 until material.numberOfLayers)',
                      '(material.getDrawable(index) as? android.graphics.drawable.GradientDrawable)?.cornerRadius =',
                      '15.5f * resources.displayMetrics.density',
                      'val inset = kotlin.math.ceil(8.5f * resources.displayMetrics.density).toInt()',
                      'pill.setPadding(pill.paddingLeft, 0, pill.paddingRight, controlTrim)',
                      'InsetDrawable(material, 0, inset - controlTrim, 0, inset)',
                      'padding.setEmpty(); return false'):
            self.assertIn(token, scoped)
        # Keep the original visual heights and a 6–8dp gap between the two rows.
        self.assertIn('private val controlTrim get() = dp(5)', HISTORY)
        self.assertIn('private val controlHeight get() = dp(48) - controlTrim', HISTORY)
        for density in (1, 1.25, 1.5, 2, 2.625, 2.75, 3, 3.5, 4):
            trim = int(5 * density + .5)
            target = int(48 * density + .5) - trim
            inset = math.ceil(8.5 * density)
            gap = 2 * (inset - trim) / density
            self.assertTrue(6 <= gap <= 8)
            visual = (target - (inset - trim) - inset) / density
            self.assertGreaterEqual(visual, 30)
            self.assertLessEqual(visual, 31)
        select = HISTORY[HISTORY.index('    private fun selectHistoryProtocol('):HISTORY.index('    private fun styleHistoryProtocolPills()')]
        for token in ('historyProtocol = protocol', 'styleHistoryProtocolPills()', 'resetHistoryPage()', 'renderHistory()'):
            self.assertIn(token, select)
        reset = HISTORY[HISTORY.index('    private fun resetHistoryPage('):HISTORY.index('    private fun selectHistoryProtocol(')]
        for token in ('if (historyProtocol != "All")', 'historyProtocol = "All"', 'styleHistoryProtocolPills()'):
            self.assertIn(token, reset)
        predicate = HISTORY[HISTORY.index('    private data class HistoryFilter('):HISTORY.index('    private fun showHistoryFilter()')]
        for token in ('fun protocolMatches(selected: String, recorded: String, status: Int, responseMime: String, request: String)',
                      'recorded.equals("WebSocket", true) || status == 101',
                      'recorded.equals("SSE", true) || media.contains("text/event-stream")',
                      'recorded.equals("gRPC", true) || media.startsWith("application/grpc")',
                      'requestTypes.any { it.startsWith("application/grpc") }',
                      '"http" -> !webSocket && !sse && !grpc', '"websocket" -> webSocket',
                      '"sse" -> sse', '"grpc" -> grpc'):
            self.assertIn(token, predicate)
        render = HISTORY[HISTORY.index('    private fun renderHistory()'):HISTORY.index('    /** Stable timeline rows')]
        for token in ('val protocol = historyProtocol',
                      'HistoryFilter.protocolMatches(protocol, filterExchange.protocol, filterExchange.status',
                      'filterExchange.responseMime, filterExchange.request)'):
            self.assertIn(token, render)

    def test_history_search_capsule_and_session_actions_keep_scoped_semantic_styles(self):
        page = HISTORY[HISTORY.index('    private fun buildHistoryPage()'):HISTORY.index('    private fun resetHistoryPage(')]
        search = page[page.index('        val searchSurface ='):page.index('        historyCount =')]
        for token in ('setColor(0xFF0F141D.toInt())', 'cornerRadius = dp(28).toFloat()',
                      'setStroke(dp(1), 0xFF232B38.toInt())',
                      '(1.5f * resources.displayMetrics.density + .5f).toInt()',
                      '0xFFD6B56D.toInt() else 0xFF232B38.toInt()', 'minHeight = dp(48)',
                      'setPaddingRelative(dp(16), 0, dp(16), 0)', 'setPadding(0, dp(14), 0, dp(14))',
                      'orientation = LinearLayout.HORIZONTAL', 'gravity = Gravity.CENTER_VERTICAL',
                      'resources.getIdentifier("ic_liquid_search", "drawable", packageName)',
                      'scaleType = ImageView.ScaleType.FIT_CENTER', 'View.IMPORTANT_FOR_ACCESSIBILITY_NO',
                      'LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(8) }',
                      'if (focused) 0xFFD6B56D.toInt() else 0xFF8E9BAE.toInt()',
                      'background = null', 'searchCapsule.addView(searchInput, LinearLayout.LayoutParams(0, CONTENT, 1f))',
                      'content.addView(searchCapsule, controlsLayout(top = 4))',
                      'liquid.workbenchField("Search URL, headers and request/response bodies", limit = 4096)',
                      'setTextColor(0xFFF2F4F7.toInt())', 'setHintTextColor(0xFF8E9BAE.toInt())',
                      'historySearchEpoch.incrementAndGet()', 'main.postDelayed(historySearchRefresh, 40)'):
            self.assertIn(token, search)
        for style in ('"ic_liquid_export",\n'
                      '            0xFFD6B56D.toInt(), 0xFFE6ECF5.toInt(), 0x1FFFFFFF) {',
                      '"ic_liquid_upload",\n'
                      '            0xFF9FB0C7.toInt(), 0xFFE6ECF5.toInt(), 0x1FFFFFFF) {',
                      '"ic_liquid_trash",\n'
                      '            0xFFD96B66.toInt(), 0xFFE7B8B6.toInt(), 0x1AD96B66) {'):
            self.assertIn(style, page)
        styling = HISTORY[HISTORY.index('    private fun historyActionButton('):HISTORY.index('    private fun chooseSessionDocument(')]
        for token in ('ColorStateList(', 'android.R.attr.state_enabled', 'StateListDrawable()',
                      'addState(intArrayOf(-android.R.attr.state_enabled)',
                      'RippleDrawable(', 'ColorStateList.valueOf(rippleColor)', 'liquid.shape(Color.WHITE, 10)',
                      'val inset = kotlin.math.ceil(8.5f * resources.displayMetrics.density).toInt()',
                      '0, inset, 0, inset - controlTrim', 'override fun getPadding(padding: android.graphics.Rect)',
                      'minHeight = controlHeight', 'minimumHeight = controlHeight', 'textSize = 11.5f',
                      'Typeface.create("sans-serif-medium", Typeface.NORMAL)',
                      'setSingleLine(true)', 'maxLines = 1', 'ellipsize = TextUtils.TruncateAt.END',
                      'setPaddingRelative(dp(6), controlTrim, dp(6), 0)', 'setBounds(0, 0, dp(13), dp(13))',
                      'setCompoundDrawablesRelative(icon, null, null, null)', 'compoundDrawablePadding = dp(5)',
                      'intArrayOf(iconTint, disabledInk)', 'intArrayOf(textColor, disabledInk)',
                      'GradientDrawable.Orientation.TOP_BOTTOM',
                      'intArrayOf(0xFF111723.toInt(), 0xFF0A0E15.toInt())',
                      '0xFF303B4D.toInt(), 0xFF202938.toInt()',
                      'cornerRadius = dp(10).toFloat()',
                      'setLayerInset(1, dp(1), dp(1), dp(1), dp(1))'):
            self.assertIn(token, styling)
        # No loud per-button outlines and no legacy bulky geometry.
        for forbidden in ('setStroke(', 'borderColor', 'dp(15).toFloat()', 'dp(16).toFloat()', 'dp(40)'):
            self.assertNotIn(forbidden, styling)
        # Both label inks stay >= 4.5:1 on either end of the obsidian gradient.
        for ink in ('#E6ECF5', '#E7B8B6'):
            for body in ('#111723', '#0A0E15'):
                self.assertGreaterEqual(contrast(ink, body), 4.5)
        # The 31dp visual stays centered with 0dp outer margins in the 48dp target at any density.
        for density in (1, 1.25, 1.5, 2, 2.625, 2.75, 3, 3.5, 4):
            inset = math.ceil(8.5 * density)
            visual = (int(48 * density + .5) - 2 * inset) / density
            self.assertGreaterEqual(visual, 30)
            self.assertLessEqual(visual, 31)
        vector = ET.parse(ROOT / 'res/drawable/ic_liquid_trash.xml').getroot()
        android = '{http://schemas.android.com/apk/res/android}'
        for dimension in ('width', 'height'):
            self.assertEqual(vector.get(android + dimension), '24dp')

    def test_mobile_desktop_switch_restores_defaults_and_only_reloads_active_url(self):
        mode = UI[UI.index("val mobileUserAgent ="):UI.index("clearDataChip.setOnClickListener")]
        for fragment in ("webView.settings.userAgentString", "webView.settings.useWideViewPort", "webView.settings.loadWithOverviewMode",
                         'Regex("""Chrome/[\\d.]+""")', "Mozilla/5.0 (X11; Linux x86_64)", "$it Safari/537.36",
                         "var desktopMode = false",
                         "useWideViewPort = if (desktopMode) true else mobileWideViewport",
                         "loadWithOverviewMode = if (desktopMode) true else mobileOverview",
                         "userAgentString = if (desktopMode) desktopUserAgent else mobileUserAgent",
                         'it.startsWith("https://") || it.startsWith("http://")', "activeUrl != null && !isFinishing && !isDestroyed"):
            self.assertIn(fragment, mode)
        self.assertLess(mode.index("webView.stopLoading()"), mode.index("userAgentString = if"))
        self.assertEqual(mode.count("webView.reload()"), 1)
        self.assertIn('if (activeUrl != null && !isFinishing && !isDestroyed) {\n'
                      '                    webView.clearCache(true)\n                    webView.reload()', mode)
        self.assertIn('browserViewport.setDesktopMode(desktopMode)', mode)
        for forbidden in ("loadUrl(", "loadData", "proxy.start", "navigate()", "webViewClient =", "webChromeClient =", "evaluateJavascript", "SharedPreferences", "afterModeLayout", ".post", "requestLayout"):
            self.assertNotIn(forbidden, mode)

    def test_desktop_uses_standard_dimensions_without_layout_scale_or_reload_hooks(self):
        viewport = LIQUID[LIQUID.index("class DockBrowserViewport"):LIQUID.index("fun addressCapsule()")]
        self.assertIn('FrameLayout.LayoutParams(-1, -1)', viewport)
        for forbidden in ('scaleX', 'scaleY', 'pivotX', 'pivotY', '1280', 'onLayout', 'onMeasure',
                          '.reload(', 'modeLayoutAction', 'requestLayout', 'forceLayout', 'canScrollVertically'):
            self.assertNotIn(forbidden, viewport)
        self.assertNotIn('afterModeLayout', LIQUID + UI)

    def test_browser_normal_status_is_removed_but_progress_errors_and_scripts_remain(self):
        self.assertNotIn('Page ready · JavaScript enabled', UI)
        self.assertNotIn('Loading $progress% · JavaScript enabled', UI)
        self.assertIn('browserStatus = text("", 12, p.secondary)', UI)
        self.assertIn('visibility = View.GONE // Errors and explicit Clear Data feedback only.', UI)
        self.assertEqual(UI.count('browserStatus?.visibility = View.VISIBLE'), 2)
        self.assertIn('html,body{background:transparent!important}', UI)
        settings = UI[UI.index('webView.settings.apply {'):UI.index('webView.webChromeClient =')]
        for fragment in ('javaScriptEnabled = true', 'domStorageEnabled = true', 'allowFileAccess = false',
                         'allowContentAccess = false', 'MIXED_CONTENT_NEVER_ALLOW'):
            self.assertIn(fragment, settings)
        self.assertIn("document.getElementById('js-status').textContent", UI)

    def test_local_welcome_is_transparent_but_http_loads_have_dark_hardware_backing(self):
        for file in ('res/values/colors.xml', 'res/values-night/colors.xml'):
            self.assertEqual(palette(file)['liquid_background'], '#080A0E')
        self.assertEqual(UI.count('webView.setBackgroundColor(Color.TRANSPARENT)'), 2)
        self.assertLess(UI.index('webView.setBackgroundColor(Color.TRANSPARENT)'), UI.index('webView.loadDataWithBaseURL("about:blank"'))
        helper = UI[UI.index('    private fun setBrowserBackground('):UI.index('    private fun buildAboutPage(')]
        self.assertIn('url?.startsWith("https://", ignoreCase = true) == true', helper)
        self.assertIn('url?.startsWith("http://", ignoreCase = true) == true', helper)
        self.assertIn('view?.setBackgroundColor(if (external) colors().background else Color.TRANSPARENT)', helper)
        self.assertNotIn('loadUrl', helper)
        self.assertNotIn('settings', helper)
        load = UI[UI.index('    private fun loadBrowserUrl('):UI.index('    /** Stable cards')]
        self.assertLess(load.index('setBrowserBackground(web, url)'), load.index('web?.loadUrl(url)'))
        started = UI[UI.index('override fun onPageStarted'):UI.index('override fun onPageFinished')]
        self.assertLess(started.index('setBrowserBackground(view, url)'), started.index('if (browserDataReset != null) return'))
        self.assertIn('html,body{background:transparent!important}', UI)
        viewport = LIQUID[LIQUID.index('class DockBrowserViewport'):LIQUID.index('fun addressCapsule()')]
        self.assertIn('else null', viewport)  # Mobile/default About remain transparent.
        self.assertIn('private var desktop = false', viewport)
        self.assertNotIn('setBackgroundColor', viewport)
        about = UI[UI.index('    private fun buildAboutPage()'):UI.index('    private fun confirmBrowserDataReset(')]
        self.assertIn('setBackgroundColor(android.graphics.Color.TRANSPARENT)', about)
        self.assertEqual(about.count('view.loadUrl('), 1)
        for forbidden in ('setLayerType(', 'LAYER_TYPE_SOFTWARE', 'onPreDraw', 'postInvalidateOnAnimation'):
            self.assertNotIn(forbidden, UI)
        self.assertNotIn('android:hardwareAccelerated="false"', (ROOT / 'AndroidManifest.xml').read_text())
        self.assertIn('font:14px monospace;color:${liquid.css(colors().foreground)}', UI)

    def test_about_is_the_sixth_equal_route_and_owns_isolated_static_webview(self):
        self.assertIn('listOf(browserButton!!, proxyTab!!, historyButton!!, repeaterButton!!, hubButton!!, aboutButton!!)', UI)
        self.assertIn('Route.ABOUT to aboutButton', UI)
        self.assertIn('private enum class Route { BROWSER, PROXY, HISTORY, REPEATER, HUB, ABOUT }', UI)
        self.assertIn('aboutPage.tag = Route.ABOUT', UI)
        about = UI[UI.index('    private fun buildAboutPage()'):UI.index('    private fun confirmBrowserDataReset(')]
        for fragment in ('file:///android_asset/about.html', 'allowFileAccess = true', 'allowContentAccess = false',
                         'javaScriptEnabled = false', 'domStorageEnabled = false', 'blockNetworkLoads = true',
                          'loadsImagesAutomatically = true', 'blockNetworkImage = false', 'setAllowFileAccessFromFileURLs(false)',
                         'setAllowUniversalAccessFromFileURLs(false)', 'shouldOverrideUrlLoading',
                          'request.url.toString() in allowedAssets', 'java.io.ByteArrayInputStream(byteArrayOf())',
                         'aboutWeb = view', 'view.loadUrl(assetUrl)', 'return FrameLayout(this).apply {',
                         'setPadding(0, 0, 0, 0)', 'clipChildren = false', 'clipToPadding = false',
                         'clipToOutline = false', 'addView(view, FrameLayout.LayoutParams(MATCH, MATCH))'):
            self.assertIn(fragment, about)
        self.assertNotIn('liquid.browserViewport(view)', about)
        self.assertNotIn('glass(', about)
        self.assertIn('val wideRoute = route == Route.ABOUT || route == Route.HUB', UI)
        self.assertIn('val pad = if (route == Route.HISTORY) dp(6) else if (wideRoute) 0 else gutter', UI)
        self.assertIn('if (aboutWidthChanged) updateAboutRouteWidth?.invoke()', UI)
        self.assertEqual(UI.count('allowFileAccess = true'), 1)
        self.assertIn('aboutWeb?.apply { stopLoading(); destroy() }', UI)
        self.assertIn('aboutWeb?.onPause()', UI)
        self.assertIn('aboutWeb?.onResume()', UI)
        self.assertNotIn('addJavascriptInterface', about)
        self.assertNotIn('proxy.', about)

    def test_about_external_links_only_launch_on_http_main_frame_user_gestures(self):
        # Isolate static About + its external-link helper from the new APK action.
        about = UI[UI.index('    private fun buildAboutPage()'):UI.index('    private fun isNewerVersion(')]
        for fragment in ('val uri = request.url',
                         'request.isForMainFrame && request.hasGesture() && uri.scheme in setOf("http", "https")',
                         'checkForAppUpdate()', 'openExternalUrl(uri)',
                         'startActivity(Intent(Intent.ACTION_VIEW, uri))', 'catch (_: ActivityNotFoundException)',
                         'No browser available to open this link.', 'return true // No navigation'):
            self.assertIn(fragment, about)
        self.assertEqual(about.count('startActivity('), 1)
        self.assertEqual(about.count('loadUrl('), 1)  # Only the initial bundled HTML.
        self.assertIn('val allowedAssets = setOf(assetUrl, "file:///android_asset/pic.jpg", "file:///android_asset/ic_t4xsuite.svg")', about)
        self.assertNotIn('startsWith("file:', about)  # No file-path prefix bypass of the exact allowlist.
        browser = UI[UI.index('webView.webViewClient ='):UI.index('browserStatus = text("", 12, p.secondary)')]
        self.assertNotIn('Intent', browser)

    def test_about_asset_has_csp_safe_content_and_main_frame_update_trigger(self):
        about = (ROOT / 'assets/about.html').read_text()
        for fragment in ('T4X SUITE', 'Version 1.6.0', 'Tausif Zaman', 'T4X Protection',
                          'turn on HTTPS Inspection', 'then tap Start proxy and browse.',
                          'To capture other apps, switch to External Apps (VPN) and pick your targets.',
                          'body,html{background:0 0!important}',
                          "default-src 'none'", "style-src 'unsafe-inline'", "base-uri 'none'", "form-action 'none'",
                          '#F4F6F9', '#B7C2CF', '#D6B56D', 'width=device-width,initial-scale=1'):
            self.assertIn(fragment, about)
        self.assertNotRegex(about.lower(), '<(?:script|iframe|form|link)\\b')
        self.assertIn('<img alt="" src=pic.jpg>', about)
        self.assertIn('<img alt="" src=ic_t4xsuite.svg>', about)
        self.assertRegex(about, '\\.icon img\\{[^}]*object-fit:contain\\}')
        self.assertRegex(about, '\\.avatar img\\{[^}]*object-fit:cover;background:#0d131b;')
        self.assertIn("img-src 'self' data: file:", about)
        self.assertIn('@media(prefers-reduced-motion:reduce)', about)
        self.assertIn('<a href=https://github.com/tausifzaman/T4xSuite/releases/latest ', about)
        trigger = re.search('<a [^>]* class=upd>.*?Check update</a>', about).group()
        self.assertNotIn('target=', trigger)
        self.assertIn('<a href=https://github.com/tausifzaman/T4xSuite/releases/latest ', trigger)
        for link in ('https://tausifzaman.online', 'https://github.com/tausifzaman',
                     'https://instagram.com/_tausif_zaman', 'https://facebook.com/tausif.zaman.official',
                     'https://x.com/Tausif_Zaman_', 'https://github.com/tausifzaman/T4xSuite',
                     'https://github.com/tausifzaman/T4xSuite/releases/latest'):
            self.assertIn(f'<a href={link} ', about)
        doc = (ROOT / 'architecture.md').read_text()
        for path in ('assets/about.html', 'assets/pic.jpg', 'assets/ic_t4xsuite.svg', 'res/drawable/ic_liquid_about.xml'):
            self.assertIn(f'`{path}`', doc)

    def test_about_bundled_portrait_and_svg_preserve_supplied_artwork(self):
        portrait = (ROOT / 'assets/pic.jpg').read_bytes()
        self.assertTrue(portrait.startswith(b'\xff\xd8'))
        self.assertFalse((ROOT / 'about.html').exists())
        self.assertFalse((ROOT / 'pic.jpg').exists())
        vector = ET.parse(ROOT / 'res/drawable/ic_t4xsuite.xml').getroot()
        svg_bytes = (ROOT / 'assets/ic_t4xsuite.svg').read_bytes()
        self.assertGreater(len(svg_bytes), 0)
        self.assertFalse((ROOT / 'ic_t4xsuite.svg').exists())
        svg = ET.parse(ROOT / 'assets/ic_t4xsuite.svg').getroot()
        android = '{http://schemas.android.com/apk/res/android}'
        self.assertEqual(vector.tag, 'vector')
        for key, value in (('width', '48dp'), ('height', '48dp'),
                           ('viewportWidth', '620'), ('viewportHeight', '620')):
            self.assertEqual(vector.get(android + key), value)
        self.assertEqual([child.tag for child in vector], ['group'])
        group = vector.find('group')
        self.assertEqual(group.attrib, {android + 'translateX': '67.5', android + 'translateY': '37.5'})
        paths = group.findall('path')
        self.assertEqual(len(paths), 20)
        self.assertTrue(all((path.get(android + 'pathData') for path in paths)))
        self.assertTrue(all((path.get(android + 'fillColor') for path in paths[:16])))
        self.assertEqual([path.get(android + 'name') for path in paths[16:]], ['highlight_17', 'highlight_18', 'highlight_19', 'highlight_20'])
        self.assertEqual([path.get(android + 'strokeAlpha') for path in paths[16:]], ['0.45', '0.38', '0.35', '0.28'])
        self.assertTrue(all((path.get(android + 'strokeLineJoin') == 'round' for path in paths[16:])))
        self.assertEqual(svg.tag, '{http://www.w3.org/2000/svg}svg')
        self.assertEqual(svg.get('viewBox'), '0 0 485 545')
        self.assertEqual((svg.get('width'), svg.get('height')), ('485', '545'))
        ns = {'svg': 'http://www.w3.org/2000/svg'}
        self.assertEqual(len(svg.findall('.//svg:linearGradient', ns)), 16)
        self.assertEqual(len(svg.findall('.//svg:polygon', ns)), 16)
        self.assertEqual(len(svg.findall('.//svg:polyline', ns)), 4)
        self.assertEqual(len(svg.findall('.//svg:filter', ns)), 1)
        self.assertNotIn('href', svg_bytes.decode())
        self.assertIsNone(svg.find('.//svg:script', ns))

    def test_about_image_loading_is_enabled_without_relaxing_network_or_browser_settings(self):
        about = UI[UI.index('    private fun buildAboutPage()'):UI.index('    private fun confirmBrowserDataReset(')]
        self.assertIn('blockNetworkLoads = true\n                loadsImagesAutomatically = true\n                blockNetworkImage = false', about)
        self.assertNotIn('blockNetworkLoads = false', about)
        self.assertIn('val allowedAssets = setOf(assetUrl, "file:///android_asset/pic.jpg", "file:///android_asset/ic_t4xsuite.svg")', about)
        self.assertIn('if (request.url.toString() in allowedAssets) null\n'
                      '                    else android.webkit.WebResourceResponse("text/plain", "UTF-8", java.io.ByteArrayInputStream(byteArrayOf()))', about)
        browser = UI[UI.index('        webView.settings.apply {'):UI.index('        webView.webChromeClient =')]
        self.assertNotIn('loadsImagesAutomatically', browser)
        self.assertNotIn('blockNetworkImage', browser)
        self.assertEqual(UI.count('loadsImagesAutomatically = true'), 1)
        self.assertEqual(UI.count('blockNetworkImage = false'), 1)

    def test_launcher_label_and_native_headers_use_their_requested_spelling(self):
        manifest = ET.parse(ROOT / 'AndroidManifest.xml').getroot()
        android = '{http://schemas.android.com/apk/res/android}'
        app = manifest.find('application')
        self.assertEqual(app.get(android + 'label'), 'T4xSuite')
        self.assertEqual(app.get(android + 'icon'), '@drawable/ic_t4xsuite_launcher')
        self.assertEqual(manifest.get('package'), 'dev.t4xsuite')
        self.assertEqual(manifest.get(android + 'versionName'), '1.6.0')
        self.assertEqual(manifest.get(android + 'versionCode'), '16')
        self.assertEqual([p.get(android + 'name') for p in manifest.findall('uses-permission')], [
            'android.permission.INTERNET',
            'android.permission.ACCESS_NETWORK_STATE',
            'android.permission.FOREGROUND_SERVICE',
            'android.permission.FOREGROUND_SERVICE_SPECIAL_USE',
            'android.permission.POST_NOTIFICATIONS',
        ])
        service = manifest.find('application/service')
        self.assertIsNotNone(service)
        self.assertEqual(service.get(android + 'name'), '.proxy.T4xProxyService')
        self.assertEqual(service.get(android + 'exported'), 'false')
        self.assertEqual(service.get(android + 'foregroundServiceType'), 'specialUse')
        self.assertEqual(service.find('property').get(android + 'value'), 'Local loopback HTTP/HTTPS security testing proxy engine')
        vpn = manifest.find('application/service[@' + android + 'name=".proxy.T4xVpnService"]')
        self.assertIsNotNone(vpn)
        self.assertEqual(vpn.get(android + 'exported'), 'false')
        self.assertEqual(vpn.get(android + 'permission'), 'android.permission.BIND_VPN_SERVICE')
        self.assertEqual(vpn.get(android + 'foregroundServiceType'), 'specialUse')
        self.assertEqual(vpn.find('intent-filter/action').get(android + 'name'), 'android.net.VpnService')
        self.assertIn('text = "t4xsuite"', UI)
        self.assertIn('brand.addView(label("T4X SUITE", 17, p.text, bold = true)', (ROOT / 'src/dev/t4xsuite/ui/MainActivity.kt').read_text())

    def test_current_version_metadata_and_version_text_are_consistent(self):
        for fragment in ('val currentVersion = "1.6.0"', 'isNewerVersion(latestTag, currentVersion)',
                         '"Installed · v$currentVersion"', '"T4xSuite v$currentVersion is up to date."',
                         'Current version: v$currentVersion.', '"User-Agent", "T4xSuite-Android/1.6.0"',
                         'userAgentString = "$userAgentString T4X-SUITE/1.6"',
                         'contentDescription = "About T4X-SUITE, version 1.6.0 and developer information"'):
            self.assertIn(fragment, UI)
        ai_client = (ROOT / 'src/dev/t4xsuite/ai/AiClient.kt').read_text()
        self.assertIn('private const val AI_USER_AGENT = "T4xSuite-Android/1.6.0"', ai_client)
        self.assertNotIn('0.5.0', UI)
        self.assertNotIn('T4X-SUITE/0.5', UI)
        self.assertNotIn('0.6.0', UI)
        self.assertNotIn('T4X-SUITE/0.6', UI)
        self.assertNotIn('0.7.0', UI)
        self.assertNotIn('T4X-SUITE/0.7', UI)
        self.assertNotIn('0.8.0', UI)
        self.assertNotIn('T4X-SUITE/0.8', UI)
        about = (ROOT / 'assets/about.html').read_text()
        self.assertEqual(about.count('<span class=ver>Version 1.6.0</span>'), 1)
        doc = (ROOT / 'architecture.md').read_text()
        self.assertIn('<!-- apk-version: 1.6.0 -->', doc)
        self.assertIn('version **1.6.0**, versionCode **16**', doc)

    def test_ca_detection_smart_address_and_update_checker(self):
        vault = (ROOT / 'src/dev/t4xsuite/proxy/AndroidCaVault.kt').read_text()
        for token in ("fun isCaInstalledInUserStore(cert: X509Certificate): Boolean",
                      'KeyStore.getInstance("AndroidCAStore")', 'entry.startsWith("user:")',
                      "installed.encoded.contentEquals(target)"):
            self.assertIn(token, vault)
        for token in ("CA stored & installed in Android",
                      "CA stored locally \u00b7 Not installed in Android Settings",
                      "refreshCaState()",
                      "private fun resolveBrowserInput(",
                      "https://www.google.com/search?q=",
                      "https://api.github.com/repos/tausifzaman/T4xSuite/releases/latest",
                      '"User-Agent", "T4xSuite-Android/1.6.0"',
                      '"Download APK"'):
            self.assertIn(token, UI)
        about = (ROOT / 'assets/about.html').read_text()
        self.assertIn('<a href=https://github.com/tausifzaman/T4xSuite/releases/latest ', about)
        self.assertFalse((ROOT / 'about.html').exists())

    def test_obsidian_confirmations_share_bounded_card_actions_and_lifecycle(self):
        helper = UI[UI.index('    private fun showObsidianConfirmDialog('):UI.index('    private fun clearAfterBlank(')]
        for token in ('isDanger: Boolean = false', 'onNegative: () -> Unit = {}',
                      'surface(0xFF0F141D.toInt(), 14)', 'setStroke(dp(1), stroke)',
                      'stroke: Int = 0xFF232B38.toInt()', 'cornerRadius = dp(radius).toFloat()',
                      'setPadding(dp(18), dp(18), dp(18), dp(18))', 'text(badge, 10, badgeColor)',
                      'surface(0xFF181E29.toInt(), 6, 0xFF2D3542.toInt())',
                      'setPadding(dp(8), dp(3), dp(8), dp(3))', 'LinearLayout.LayoutParams(CONTENT, CONTENT)',
                      'text(title, 17, 0xFFF2F4F7.toInt())', 'layout(top = 8)',
                      'text(message, 13, 0xFFC5D0DC.toInt())', 'setLineSpacing(0f, 1.25f)',
                      'object : ScrollView(this)', 'override fun onMeasure(',
                      'minOf(dp(240), View.MeasureSpec.getSize(heightMeasureSpec))',
                      'View.MeasureSpec.AT_MOST', 'addView(body, ViewGroup.LayoutParams(MATCH, CONTENT))',
                      'card.addView(bodyScroll, LinearLayout.LayoutParams(MATCH, CONTENT, 1f)',
                      'topMargin = dp(10)', 'setView(card, 0, 0, 0, 0)',
                      'orientation = LinearLayout.HORIZONTAL', 'card.addView(actions, layout(top = 16))',
                      'action(negativeLabel, false, onNegative)', 'action(positiveLabel, true, onPositive)',
                      'LinearLayout.LayoutParams(dp(10), 0)', 'minimumHeight = dp(48)',
                      'textSize = 13f', 'typeface = Typeface.DEFAULT_BOLD', 'isAllCaps = false',
                      'backgroundTintList = null', '!positive -> surface(0xFF080A0E.toInt(), 8)',
                      'isDanger -> surface(0xFF2D1618.toInt(), 8, 0xFFCC5652.toInt())',
                      'else -> surface(0xFFD6B56D.toInt(), 8, 0xFFD6B56D.toInt())',
                      'setTextColor(if (!positive) 0xFFC5D0DC.toInt() else if (isDanger) 0xFFCC5652.toInt() else 0xFF080A0E.toInt())',
                      'setOnClickListener { click(); dialog.dismiss() }', 'toolDialogs.add(dialog)',
                      'dialog.setOnDismissListener { toolDialogs.remove(dialog) }', 'dialog.show()',
                      'ColorDrawable(Color.TRANSPARENT)'):
            self.assertIn(token, helper)
        self.assertEqual(helper.count('LinearLayout.LayoutParams(0, CONTENT, 1f)'), 2)
        self.assertLess(helper.index('card.addView(bodyScroll'), helper.index('val actions ='))
        self.assertNotIn('action(', helper[helper.index('val bodyScroll'):helper.index('val dialog =')])
        self.assertIn('toolDialogs.toList().forEach { it.dismiss() }; toolDialogs.clear()', UI)
        clear = UI[UI.index('    private fun confirmBrowserDataReset('):UI.index('    private fun showObsidianConfirmDialog(')]
        navigate = UI[UI.index('    private fun navigate()'):UI.index('    private fun loadBrowserUrl(')]
        session = HISTORY[HISTORY.index('    private fun chooseSessionDocument('):HISTORY.index('    private fun setSessionBusy(')]
        for block, tokens in (
            (clear, ('badge = "BROWSER DATA", badgeColor = 0xFFCC5652.toInt()',
                     'title = "Clear browser data?"', 'negativeLabel = "Cancel", positiveLabel = "Clear data", isDanger = true',
                     'Clear this app’s cache, cookies, site storage and Browser back history for all sites? You may be signed out. Proxy History and certificates are not affected.',
                     'val reset = BrowserDataReset(setControlsEnabled)')),
            (navigate, ('badge = "LOCAL PROXY", badgeColor = 0xFFD6B56D.toInt()',
                        'title = "Start your local proxy?"', 'negativeLabel = "Not now", positiveLabel = "Start & continue"',
                        'Your in-app browser will use a loopback-only proxy. HTTPS inspection is enabled only when the app CA is installed; otherwise HTTPS remains an encrypted tunnel.',
                        'startBrowserProxy(normalized)')),
            (session, ('badge = if (save) "SESSION EXPORT" else "SESSION IMPORT", badgeColor = 0xFFD6B56D.toInt()',
                       'title = if (save) "Save session?" else "Load session?"',
                       'negativeLabel = "Cancel", positiveLabel = "Continue"',
                       'Exports all retained exchanges, including unredacted URLs, headers, cookies and bodies. Store and share the file securely.',
                       'Load T4xSuite .json, HAR .har/.json, Burp .xml, Postman .json or raw HTTP .http/.txt. Replaces in-memory History after validating the entire file within the 10,000-exchange / 48 MiB budget. Protocol filter resets to All. No requests are sent or interception settings changed.',
                       'if (sessionBusy) return@showObsidianConfirmDialog', 'startActivityForResult(intent, sessionPickerRequest)'))):
            self.assertEqual(block.count('showObsidianConfirmDialog('), 1)
            self.assertNotIn('AlertDialog.Builder', block)
            for token in tokens:
                self.assertIn(token, block)
        self.assertNotIn('isDanger = true', navigate + session)

    def test_update_dialog_is_obsidian_with_bounded_selectable_native_notes(self):
        dialog = UI[UI.index('    private fun showAppUpdateDialog('):UI.index('    /** Small, display-only Markdown subset;')]
        for token in ('surface(0xFF0F141D.toInt(), 14)', 'setStroke(dp(1), 0xFF232B38.toInt())',
                      'setPadding(dp(18), dp(18), dp(18), dp(18))', '0xFFD6B56D.toInt()',
                      '"Installed · v$currentVersion"', '"Latest · ${cleanTag.ifEmpty',
                      'object : ScrollView(this)', 'override fun onMeasure(', 'minOf(dp(320)',
                      'View.MeasureSpec.AT_MOST', 'addView(notes, ViewGroup.LayoutParams(MATCH, CONTENT))',
                      'text = renderMarkdownSpannable(message)', 'setTextIsSelectable(true)',
                      'card.addView(notesScroll, LinearLayout.LayoutParams(MATCH, CONTENT, 1f)',
                      'AlertDialog.Builder(this).create().apply { setView(card, 0, 0, 0, 0) }',
                      'ColorDrawable(Color.TRANSPARENT)'):
            self.assertIn(token, dialog)
        self.assertNotIn('WebView(', dialog)
        self.assertNotIn('.setMessage(', dialog)
        self.assertLess(dialog.index('card.addView(notesScroll'), dialog.index('action("Download APK"'))
        self.assertNotIn('addView(action(', dialog[dialog.index('val notesScroll'):dialog.index('card.addView(notesScroll')])

    def test_update_dialog_direct_apk_actions_and_all_result_states(self):
        checker = UI[UI.index('    private fun checkForAppUpdate('):UI.index('    /** Small, display-only Markdown subset;')]
        for token in ('val cleanTag = latestTag.trim()',
                      'val apkDownloadUrl = "https://github.com/tausifzaman/T4xSuite/releases/download/$cleanTag/T4xSuite.apk"',
                      'if (newerRelease && cleanTag.isNotEmpty())', 'action("Download APK", primary = true)',
                      'startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(apkDownloadUrl)))',
                      'catch (_: ActivityNotFoundException)', '"No browser available to download this APK."',
                      'action("Release Page") { openExternalUrl(android.net.Uri.parse(releaseUrl)) }',
                      'releaseText("html_url").ifEmpty { releasesUrl }', 'it.isJsonNull',
                      '"https://github.com/tausifzaman/T4xSuite/releases/latest"',
                      'title = "Update available"', 'title = "Up to date"', 'var title = "No release info"',
                      'action("Close") { dialog.dismiss() }', 'action("OK") { dialog.dismiss() }',
                      'setTextColor(if (primary) 0xFF080A0E.toInt() else gold)', 'typeface = Typeface.DEFAULT_BOLD',
                      'surface(if (primary) gold else 0xFF1A222D.toInt(), 8)', 'minimumHeight = dp(48)',
                      'minimumWidth = dp(48)', 'toolDialogs.add(dialog)',
                      'dialog.setOnDismissListener { toolDialogs.remove(dialog) }',
                      'if (isFinishing || isDestroyed) return@post', 'conn.disconnect()'):
            self.assertIn(token, checker)
        self.assertNotIn('take(500)', checker)
        self.assertNotIn('ACTION_INSTALL_PACKAGE', checker)

    def test_entry_auto_update_check_is_silent_gated_and_reuses_manual_dialog(self):
        gate = (ROOT / 'src/dev/t4xsuite/ui/AppUpdateGate.kt').read_text()
        for token in ('const val INTERVAL_MS = 7L * 24 * 60 * 60 * 1000L',
                      'fun isDue(nowMs: Long, lastCheckMs: Long): Boolean',
                      'lastCheckMs <= 0L || nowMs < lastCheckMs || nowMs - lastCheckMs >= INTERVAL_MS',
                      '"t4x_app_update"', '"last_update_check_ms"', 'putLong(LAST_CHECK_KEY, nowMs)'):
            self.assertIn(token, gate)
        resume = UI[UI.index('    override fun onResume()'):UI.index('    override fun onPause()')]
        self.assertIn('maybeCheckForAppUpdateOnEntry()', resume)
        entry = UI[UI.index('    private fun maybeCheckForAppUpdateOnEntry('):UI.index('    private fun startAppUpdateCheck(')]
        for token in ('if (checkingUpdate || isFinishing || isDestroyed) return',
                      'now < autoUpdateRetryAfterMs', 'AppUpdatePrefs.isDue(applicationContext, now)',
                      'startAppUpdateCheck(silent = true)'):
            self.assertIn(token, entry)
        self.assertNotIn('Toast', entry)
        manual = UI[UI.index('    private fun checkForAppUpdate()'):UI.index('    private fun maybeCheckForAppUpdateOnEntry(')]
        for token in ('Toast.makeText(this, "Checking for updates…", Toast.LENGTH_SHORT).show()',
                      'startAppUpdateCheck(silent = false)'):
            self.assertIn(token, manual)
        self.assertNotIn('AppUpdatePrefs.isDue', manual)
        check = UI[UI.index('    private fun startAppUpdateCheck('):UI.index('    private fun showAppUpdateDialog(')]
        for token in ('if (succeeded) AppUpdatePrefs.markChecked(applicationContext, now)',
                      'else if (silent) autoUpdateRetryAfterMs = now + AUTO_UPDATE_RETRY_MS',
                      'if (silent && !newerRelease) return@post',
                      'if (silent && appUpdateDialog?.isShowing == true) return@post',
                      'if (isFinishing || isDestroyed) return@post',
                      'showAppUpdateDialog(currentVersion, latestTag, title, message, releaseUrl, newerRelease)'):
            self.assertIn(token, check)
        self.assertNotIn('Toast', check)
        self.assertIn('private const val AUTO_UPDATE_RETRY_MS = 5L * 60 * 1000L', UI)
        self.assertIn('@Volatile private var autoUpdateRetryAfterMs = 0L', UI)
        dialog = UI[UI.index('    private fun showAppUpdateDialog('):UI.index('    /** Small, display-only Markdown subset;')]
        self.assertIn('appUpdateDialog = dialog', dialog)
        self.assertIn('appUpdateDialog = null', UI[UI.index('    override fun onDestroy()'):UI.index('    override fun changed()')])

    def test_update_markdown_has_native_heading_code_emphasis_and_bullet_spans(self):
        renderer = UI[UI.index('    private fun renderMarkdownSpannable('):UI.index('    private fun confirmBrowserDataReset(')]
        for token in ('SpannableStringBuilder()', 'Spanned.SPAN_EXCLUSIVE_EXCLUSIVE',
                      'line.startsWith("# ")', 'line.startsWith("## ")', 'line.startsWith("### ")',
                      '1.22f', '1.14f', '1.07f', 'ForegroundColorSpan(0xFFF2F4F7.toInt())',
                      'line.trimStart().startsWith("```")', 'if (fenced)', 'TypefaceSpan(Typeface.MONOSPACE)',
                      'ForegroundColorSpan(0xFFC5D0DC.toInt())', 'ForegroundColorSpan(0xFFD6B56D.toInt())',
                      'BackgroundColorSpan(0xFF1A222D.toInt())', 'value.startsWith("**", index)',
                      "value[index] == '*'", "value[index] == '_'", 'Typeface.BOLD else Typeface.ITALIC',
                      'line.startsWith("- ") || line.startsWith("* ")', 'result.append("• ")'):
            self.assertIn(token, renderer)

    def test_update_markdown_links_use_safe_native_click_spans_and_selectable_scrolling(self):
        renderer = UI[UI.index('    private fun renderMarkdownSpannable('):UI.index('    private fun confirmBrowserDataReset(')]
        for token in ('url.startsWith("https://") || url.startsWith("http://")',
                      'result.append(link.groupValues[1])', 'span(UnderlineSpan(), start)',
                      'span(object : ClickableSpan()', 'override fun onClick(widget: View)',
                      'startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))',
                      'catch (_: ActivityNotFoundException)', 'result.append(link.value)',
                      'override fun updateDrawState(ds: TextPaint)', 'ds.color = 0xFFD6B56D.toInt()',
                      'ds.isUnderlineText = true'):
            self.assertIn(token, renderer)
        self.assertLess(renderer.index('if (fenced)'), renderer.index('inline(line)'))
        dialog = UI[UI.index('        val notes = TextView(this)'):UI.index('        // Weight lets only the notes shrink')]
        for token in ('setTextIsSelectable(true)',
                      'movementMethod = android.text.method.LinkMovementMethod.getInstance()',
                      'object : ScrollView(this)', 'addView(notes, ViewGroup.LayoutParams(MATCH, CONTENT))'):
            self.assertIn(token, dialog)

    def test_response_modes_are_inside_response_only_with_accessible_slim_segments(self):
        page = UI[UI.index('    private fun buildRepeaterPage()'):UI.index('    private fun updateRepeaterClearance(')]
        response = page[page.index('        val responsePanel ='):page.index('        panels.addView(responsePanel,')]
        request = page[:page.index('        val responsePanel =')]
        self.assertLess(response.index('responsePanel.addView(repeaterResponseStatus'), response.index('val responseModes'))
        self.assertIn('ResponseMode.entries.forEach', response)
        self.assertIn('liquid.responseModeTab(mode.label) { selectResponseMode(mode) }', response)
        self.assertIn('responsePanel.addView(HorizontalScrollView', response)
        for name in ('PRETTY("Pretty")', 'RAW("Raw")', 'HEX("Hex")', 'RENDER("Render")'):
            self.assertIn(name, UI)
        self.assertNotIn('ResponseMode', request)
        self.assertEqual(UI.count('liquid.responseModeTab('), 3)  # mode loop plus equally slim Tools and Metrics
        self.assertIn('LinearLayout.LayoutParams(CONTENT, dp(48))', response)
        self.assertNotIn('marginEnd = dp(4)', response)
        self.assertNotIn('actionButton("Tools")', response)
        self.assertNotIn('layout(top = 4)', response)
        self.assertNotIn('responseModeTab', UI[:UI.index('    private fun buildRepeaterPage()')])
        tab = LIQUID[LIQUID.index('    fun responseModeTab('):LIQUID.index('    private class HttpInk')]
        for fragment in ('minWidth = dp(48)', 'minHeight = dp(48)', 'colors.accent else colors.secondary',
                         'view.isSelected = selected', 'stateDescription', 'RippleDrawable',
                         'setPadding(dp(6), 0, dp(6), 0)', '0, dp(10), 0, dp(10)',
                         'shape(if (selected) colors.selected else Color.TRANSPARENT, 4)'):
            self.assertIn(fragment, tab)
        self.assertIn('text(label, 12, colors.secondary, true)', tab)
        self.assertNotIn('material(dp(20)', tab)
        colors = palette('res/values/colors.xml')
        self.assertEqual(colors['liquid_accent'].upper(), '#D6B56D')
        self.assertEqual(colors['liquid_secondary'].upper(), '#C5D0DC')

    def test_repeater_https_sets_tcp_nodelay_before_tls(self):
        client = (ROOT / 'src/dev/t4xsuite/proxy/RepeaterClient.kt').read_text()
        response = client.split('fun executeResponse(', 1)[1].split('private fun executeWire(', 1)[0]
        self.assertIn('tcpNoDelay = true', response)
        tls = client.split('if (request.scheme == "https") {', 1)[1].split('factory.createSocket(', 1)[0]
        self.assertIn('socket.tcpNoDelay = true', tls)

    def test_repeater_metrics_view_is_strictly_scoped_to_completed_sends(self):
        build = UI[UI.index('    private fun buildRepeaterPage()'):UI.index('    private fun updateRepeaterClearance(')]
        response = build[build.index('        val responseModes ='):build.index('        panels.addView(responsePanel,')]
        self.assertLess(response.index('responseModeTab("Tools")'), response.index('responseModeTab("Metrics")'))
        self.assertIn('HorizontalScrollView', response)
        self.assertIn('repeaterMetricsScroll', response)
        self.assertIn('addView(metricsContent, FrameLayout.LayoutParams(MATCH, CONTENT))', response)
        metrics = UI[UI.index('    private fun selectMetricsTab()'):UI.index('    // Workbench dialogs/actions')]
        for fragment in ('Send a request to see Timing, Size and TLS metrics',
                         'Request failed — no completed metrics', 'TIMING', 'SIZE', 'CONNECTION & TLS',
                         'phase("DNS", metrics.dnsNanos)', 'phase("Socket", metrics.socketNanos)',
                         'phase("SSL", metrics.sslNanos)', 'phase("Upload", metrics.uploadNanos)',
                         'phase("Response", metrics.responseNanos)', 'phase("Download", metrics.downloadNanos)',
                         'phase("Others", metrics.othersNanos)', 'Body (Compressed)', '(Truncated)',
                         'metrics.fallbackNote?.let', 'metrics.routingWarning?.let',
                         'if (metrics.reusedConnection) "Reused" else "New socket"',
                         'metrics.tlsVersion ?: "N/A"', 'metrics.cipherSuite ?: "N/A"', 'metrics.alpn ?: "N/A"',
                         'coerceAtLeast(1L)', 'dp(2).coerceAtLeast(1)', '.coerceAtMost(trackWidth)',
                         'params.leftMargin = barStart', 'addOnLayoutChangeListener', 'track.post { place() }',
                         'marginStart = dp(8); marginEnd = dp(8)', 'background = round(green, 3)',
                         'colors().backgroundSecondary', 'if (nanos == null) "N/A"'):
            self.assertIn(fragment, metrics)
        self.assertIn('formatMetricDuration(nanos)', metrics)
        self.assertLess(metrics.index('phase("DNS"'), metrics.index('phase("Socket"'))
        self.assertLess(metrics.index('phase("Socket"'), metrics.index('phase("SSL"'))
        self.assertLess(metrics.index('phase("SSL"'), metrics.index('phase("Upload"'))
        self.assertLess(metrics.index('phase("Upload"'), metrics.index('phase("Response"'))
        self.assertLess(metrics.index('phase("Response"'), metrics.index('phase("Download"'))
        self.assertNotIn('Request-Id', metrics)
        self.assertIn('var metrics: RepeaterClient.RepeaterMetrics? = null; var showMetrics = false', UI)
        self.assertIn('tab.metrics = if (!call.isCancelled && response.isSuccess)', UI)
        self.assertIn('currentTab.metrics = null', UI)
        self.assertIn('if (tab.showMetrics) selectMetricsTab()', UI)
        client = (ROOT / 'src/dev/t4xsuite/proxy/RepeaterClient.kt').read_text()
        for fragment in ('data class RepeaterMetrics', 'val totalNanos: Long', 'val dnsNanos: Long?',
                         'val socketNanos: Long?', 'val sslNanos: Long?', 'val uploadNanos: Long?',
                         'val responseNanos: Long?', 'val downloadNanos: Long?', 'val othersNanos: Long',
                         'val uploadHeaderBytes: Long?', 'val uploadBodyBytes: Long',
                         'val downloadHeaderBytes: Long?', 'val downloadBodyWireBytes: Long?',
                         'val downloadBodyDecodedBytes: Long?', 'val downloadCompressed: Boolean',
                         'val downloadTruncated: Boolean', 'val protocol: String', 'val remoteIp: String?',
                         'val remotePort: Int?', 'val tlsVersion: String?', 'val cipherSuite: String?',
                         'val alpn: String?', 'val reusedConnection: Boolean', 'val fallbackNote: String?',
                         'val routingWarning: String?', 'class NetworkRecorder', 'InetAddress.getAllByName(host)',
                         'socket.inetAddress?.hostAddress', 'isFakeIp', '198', 'intArrayOf(0xFD, 0x00, 0x74, 0x34',
                         'normalizeTlsValue', 'SSL_NULL_WITH_NULL_NULL', 'h2FallbackNote',
                         'downloadBodyWireBytesIncludeChunkFraming', 'uploadHeaderBytesWireExact',
                         'metricsRef.set(null)', 'val metrics: RepeaterMetrics? get() = metricsRef.get()'):
            self.assertIn(fragment, client)
        self.assertNotIn('getHostName', client)
        self.assertIn('socket.connect(InetSocketAddress(resolved, port), CONNECT_TIMEOUT)', client)
        self.assertIn('Socket(Proxy.NO_PROXY)', client)
        self.assertIn('val metrics = tab.metrics', metrics)

    def test_response_mode_switch_uses_worker_pages_and_never_sends(self):
        switch = UI[UI.index('    private fun selectResponseMode('):UI.index('    /** Projection creation')]
        for fragment in ('val views = repeaterResponseViews', 'repeaterViewer?.start', 'repeaterSource(views, mode)',
                         'views.renderSpannable', 'views.decodedBitmap', 'views.imageContentDescription', 'views.showHexAction',
                         'repeaterRenderHex?.visibility', 'repeaterDisplayedViews === views'):
            self.assertIn(fragment, switch)
        for forbidden in ('call.execute', 'newCall(', 'Thread', 'decodeByteArray', 'capture(', 'repeaterEditor', 'sendRepeaterRequest',
                          'http://', 'https://', 'HttpURLConnection', 'WebView(', 'loadUrl(', 'Html.fromHtml(',
                          'NumberFormat', '.format(', 'StringBuilder', 'SpannableString(', 'SpannedString(', 'android.text.', 'setSpan(', 'getSpans(', 'Regex(',
                          '.split(', '.substring', 'imageBytes(', 'highlightHttp(', '${'):
            self.assertNotIn(forbidden, switch)
        send = UI[UI.index('    private fun sendRepeaterRequest()'):UI.index('    private fun setRepeaterState(')]
        self.assertEqual(send.count('call.executeResponse(spoolDirectory)'), 1)
        self.assertLess(send.index('Thread {'), send.index('prepareResponseViews('))
        self.assertLess(send.index('prepareResponseViews('), send.index('handler.post {'))
        for fragment in ('tab.mode = views?.defaultMode', 'tab.views = views', 'tab.call === call', '!activity.isDestroyed',
                         'activity.bindRepeaterTab(refreshEditor = false)'):
            self.assertIn(fragment, send)
        prepare = UI[UI.index('    private fun prepareResponseViews('):UI.index('    /** Read response-head metadata')]
        for fragment in ('bitmap != null -> ResponseMode.RENDER', 'response.isBinary -> ResponseMode.HEX', 'else -> ResponseMode.PRETTY',
                         'NumberFormat.getIntegerInstance', 'Captured response image, $width by $height pixels',
                         'Binary payload cannot be rendered visually — switch to Hex'):
            self.assertIn(fragment, prepare)
        self.assertIn('actionButton("Switch to Hex") { selectResponseMode(ResponseMode.HEX) }', UI)
        self.assertIn('repeaterRenderImage?.setImageDrawable(null)', UI)

    def test_response_render_is_native_bounded_static_and_network_free(self):
        prepare = UI[UI.index('    private fun prepareResponseViews('):UI.index('    /** Read response-head metadata')]
        for fragment in ('inJustDecodeBounds = true', 'responseImageSampleSize(width, height)', 'inSampleSize = sample',
                         'Bitmap.Config.ARGB_8888', 'inScaled = false', 'catch (_: OutOfMemoryError)', '!response.truncated',
                         'RepeaterClient.staticHtml(source)', 'Html.fromHtml(staticHtml', 'Html.ImageGetter { null }', 'getSpans(0, length, Any::class.java)',
                         'if (it !is android.text.style.StyleSpan) removeSpan(it)', 'RepeaterClient.MAX_DISPLAY'):
            self.assertIn(fragment, prepare)
        bounds_call = prepare.index('decodeByteArray(bytes, 0, bytes.size, bounds)')
        guard = prepare.index('responseImageSampleSize(width, height)')
        decode_call = prepare.index('decodeByteArray(bytes, 0, bytes.size, options)')
        self.assertLess(bounds_call, guard)
        self.assertLess(guard, decode_call)
        for forbidden in ('WebView(', 'loadUrl(', 'loadData', 'javaScriptEnabled', 'evaluateJavascript', 'HttpURLConnection',
                          'URL(', 'Socket(', 'LinkMovementMethod.getInstance', 'Intent(', 'startActivity('):
            self.assertNotIn(forbidden, prepare)
        page = UI[UI.index('        val responsePanel ='):UI.index('        panels.addView(responsePanel,')]
        for fragment in ('ImageView.ScaleType.FIT_CENTER', 'liquid.responseCheckerboard()', 'linksClickable = false',
                         'setTextIsSelectable(true)', 'repeaterRenderScroll', 'maxHeight = dp(480)'):
            self.assertIn(fragment, page)
        self.assertNotIn('WebView(', page)
        self.assertNotIn('MovementMethod(', page)

    def test_workbench_tabs_retain_ownership_and_history_does_not_overwrite_drafts(self):
        for token in ('class RepeaterTab(val id: Int)', 'var raw = ""; var scheme = "https"',
                      'var views: ResponseViews?', 'var mode: ResponseMode?', 'var call: RepeaterClient.Call?',
                      'workbench.tabs.size >= 8', 'lastNonConfigurationInstance as? WorkbenchState',
                      'override fun onRetainNonConfigurationInstance()', 'java.lang.ref.WeakReference(this)',
                      'if (!isChangingConfigurations) workbench.tabs.forEach',
                      'SCREEN_ORIENTATION_LANDSCAPE', 'SCREEN_ORIENTATION_UNSPECIFIED',
                      'resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE',
                      'tab in ownerState.tabs && tab.call === call', 'ownerState.owner?.get()',
                      'repeaterPill("×") { close() }'):
            self.assertIn(token, UI + LIQUID)
        replay = HISTORY[HISTORY.index('    private fun sendToRepeater('):] + UI[UI.index('    private fun openRepeaterDraft('):UI.index('    private fun showResponseInBrowser(')]
        for token in ('saveRepeaterDraft()', 'it.raw.isBlank() && it.call == null && it.views == null',
                      '?: addRepeaterTab() ?: return', 'openRepeaterDraft(historyRequestForRepeater(exchange)',
                      'tab.raw = rawRequest', 'selectRepeaterPanel(false)'):
            self.assertIn(token, replay)
        self.assertNotIn('sendRepeaterRequest()', replay)

    def test_repeater_header_only_normalizes_before_validation_and_starter_never_overwrites(self):
        editor = (ROOT / 'src/dev/t4xsuite/proxy/HttpMessageEditor.kt').read_text()
        self.assertIn('if (original == null) normalizeHeaderOnlyRequest(text) else text', editor)
        send = UI[UI.index('    private fun sendRepeaterRequest()'):UI.index('    private fun setRepeaterState(')]
        self.assertLess(send.index('HttpMessageEditor.normalizeHeaderOnlyRequest('), send.index('HttpMessageEditor.request(input,'))
        self.assertEqual(UI.count(REPEATER_STARTER_BLOCK), 1)
        request = UI[UI.index('        repeaterEditor = EditText(this)'):UI.index('        requestPanel.addView(repeaterEditor,')]
        self.assertIn(REPEATER_STARTER_BLOCK, request)
        starter = request[request.index('            setOnClickListener {'):request.index('            addTextChangedListener(')]
        for forbidden in ('sendRepeaterRequest', 'newCall(', 'execute(', 'proxy.', 'main.post'):
            self.assertNotIn(forbidden, starter)
        self.assertIn('if (text.isEmpty())', starter)
        self.assertIn('setSelection(text.length)', starter)

    def test_response_worker_keeps_metadata_and_builds_bounded_page_spans(self):
        prepare = UI[UI.index('    private fun prepareResponseViews('):UI.index('    /** Read response-head metadata')]
        for fragment in ('response.metadataOnly()', 'responseHasImageMagic(entity)', 'response.contentType.startsWith("image/")',
                         'response.largePayload -> ResponseMode.PRETTY'):
            self.assertIn(fragment, prepare)
        self.assertNotIn('response.hexText()', prepare)
        model = UI[UI.index('    private class ResponseViews('):UI.index('    private var repeaterResponseViews:')]
        self.assertIn('val renderSpannable: android.text.SpannedString', model)
        for field in ('prettySpannable', 'rawSpannable', 'hexSpannable'):
            self.assertNotIn(field, model)
        self.assertNotIn('var ', model)
        span_guard = UI[UI.index('    private fun responseSpanEnd('):UI.index('    /** One bounded worker page')]
        self.assertIn('minOf(value.length, 16 * 1024)', span_guard)
        viewer = UI[UI.index('    private inner class ChunkViewer('):UI.index('    /** Runs only inside the send worker.')]
        for fragment in ('toolWorker.execute', 'WorkbenchTools.page(data, offset', 'pageWindow.append(',
                         'responseSpanEnd(rendered)', 'liquid.highlightHttp(prefix)', 'android.text.SpannedString(complete)',
                         'generation != token', '!valid()', 'main.postDelayed(next, 100)', 'setOnScrollChangeListener',
                         'isNestedScrollingEnabled = true', 'requestDisallowInterceptTouchEvent(true)',
                         'WorkbenchTools.rangeNotice', 'if (evicted) container.scrollTo(0, 0)'):
            self.assertIn(fragment, viewer)
        self.assertLess(viewer.index('toolWorker.execute'), viewer.index('WorkbenchTools.page('))
        sampling = UI[UI.index('    private fun responseImageSampleSize('):UI.index('    private fun responseHasImageMagic(')]
        self.assertIn('/ sample > 2048', sampling)
        self.assertEqual(UI.count('prepareResponseViews('), 2, 'Only call preparation inside the send worker.')

    def test_repeater_vectors_are_attributed_solid_and_state_tinted(self):
        ns = '{http://schemas.android.com/apk/res/android}'
        for name, source in (('req_up', 'arrow-up-wide-short'), ('resp_down', 'arrow-down-wide-short')):
            path = ROOT / f'res/drawable/ic_liquid_{name}.xml'
            vector = ET.parse(path).getroot()
            self.assertEqual(vector.get(ns + 'width'), '20dp')
            self.assertEqual(vector.get(ns + 'height'), '20dp')
            self.assertEqual(vector.get(ns + 'viewportWidth'), '576')
            self.assertEqual(vector.get(ns + 'viewportHeight'), '512')
            self.assertEqual(vector.find('path').get(ns + 'fillColor'), '#FFFFFFFF')
            self.assertFalse(any(('stroke' in key for key in vector.find('path').attrib)))
            self.assertIn(f'6.7.2/svgs/solid/{source}.svg', path.read_text())
            self.assertIn('CC BY 4.0', path.read_text())
            self.assertIn(f'`res/drawable/ic_liquid_{name}.xml`', (ROOT / 'architecture.md').read_text())
        switcher = LIQUID[LIQUID.index('fun repeaterSwitcher()'):LIQUID.index('private class HttpInk')]
        for fragment in ('colors.accent else colors.secondary', 'minHeight = dim("touch_target")',
                         'view.isSelected = selected', 'compoundDrawablesRelative[0]?.setTint(ink)', 'RippleDrawable'):
            self.assertIn(fragment, switcher)

    def test_history_uses_snapshot_byte_accounting_and_no_live_capture_resurrection(self):
        model = (ROOT / 'src/dev/t4xsuite/proxy/ProxyModel.kt').read_text()
        for fragment in ('MAX_EXCHANGES = 10_000', 'MAX_BYTES = 48L * 1024 * 1024',
                         '2L * (method.length.toLong()', 'responseBody.size', 'row.copy()',
                         'if (!entries.containsKey(row.id)) return', 'entries.size > MAX_EXCHANGES || retainedBytes > MAX_BYTES',
                         'retainedBytes -= oldest.next().value.retainedBytes()', 'oldest.remove()'):
            self.assertIn(fragment, model)
        for fragment in ('history.update(row)', 'history.snapshot()', 'history.retainedBytes',
                         'historyGeneration != expectedGeneration', 'serial.incrementAndGet()', 'history = restored'):
            self.assertIn(fragment, PROXY)
        self.assertNotIn('history.size == 500', PROXY)

    def test_history_paging_inflates_only_on_list_demand_and_releases_off_page_capture_references(self):
        render = HISTORY[HISTORY.index('    private fun renderHistory()'):HISTORY.index('    /** Stable timeline rows')] + HISTORY_HOST
        card = HISTORY[HISTORY.index('    private inner class HistoryViewHolder('):]
        for fragment in ('filtered.take(limit)', 'HistoryAdapter : BaseAdapter()', 'override fun getView(',
                         'convertView?.tag as? HistoryViewHolder ?: HistoryViewHolder()', 'page = next',
                         'override fun getViewTypeCount() = 2', 'getItemViewType(position: Int) = if (position == page.size) 1 else 0',
                         'historyExpanded.retainAll(ids)', 'val footer = next.isNotEmpty() && more',
                         'page.size + if (hasFooter) 1 else 0', 'return convertView ?: olderFooter()',
                         'page == next && hasFooter == footer', 'notifyDataSetChanged()'):
            self.assertIn(fragment, render)
        self.assertEqual(render.count('HistoryViewHolder()'), 1)
        self.assertNotIn('historyCards', HISTORY)
        self.assertIn('setRecyclerListener { (it.tag as? HistoryViewHolder)?.onScrapped() }', HISTORY)
        self.assertIn('if ((historyRows?.indexOfChild(root) ?: -1) < 0) cancelDetails()', card)
        self.assertIn('detailViewer.cancel()', card)
        self.assertIn('visibleHistoryLimit = 30', HISTORY)

        clear = PROXY[PROXY.index('    fun clearHistory()'):PROXY.index('    private fun handle(')]
        model = (ROOT / 'src/dev/t4xsuite/proxy/ProxyModel.kt').read_text()
        self.assertIn('history.clear(); historyGeneration++; bodySpool?.clearAsync()', clear)
        self.assertIn('fun clearAsync() = clearSegmentsLocked()', model)
        self.assertIn('it.setLength(0)', model)
        select = UI[UI.index('    private fun select(next: Route)'):UI.index('    private fun toggleProxy()')]
        select += HISTORY[HISTORY.index('    fun onRouteChange('):HISTORY.index('    fun passesFilter(')]
        for fragment in ('if (!changed) return', 'historyRenderEpoch.incrementAndGet()',
                         'forEachHolder { it.cancelDetails() }', 'historyRenderFuture?.cancel(true)'):
            self.assertIn(fragment, select)
        self.assertIn('historyRenderEpoch.get() == epoch && route == Route.HISTORY', render)
        self.assertIn('visibleHistoryLimit + 100', HISTORY)
        self.assertIn('actionButton("Load older exchanges")', HISTORY)
        self.assertIn('if (id != exchange.id)', card)
        self.assertIn('id = exchange.id', card)
        for fragment in ('layoutParams = AbsListView.LayoutParams(MATCH, CONTENT)',
                         '(root.layoutParams as AbsListView.LayoutParams).height = CONTENT',
                         'resetView(backdrop, View.GONE)', 'backdrop.layoutParams.height = 0',
                         'resetView(detailPanel, if (expanded) View.VISIBLE else View.GONE)',
                         'if (id != swipedId || activeSwipe !== this) return'):
            self.assertIn(fragment, card)
        self.assertNotIn('private val exchange: ProxyExchange', card)
        self.assertIn('proxy.historyExchange(id)', card)
        self.assertIn('historyExpanded.add(id)', card)
        filter_ui = HISTORY_DIALOG
        self.assertGreaterEqual(filter_ui.count('resetHistoryPage()'), 2)
        self.assertIn('resetHistoryPage(clearCards = true)\n            proxy.clearHistory()', HISTORY)
        self.assertIn('renderPending.compareAndSet(false, true)', UI)
        self.assertIn('main.postDelayed(renderUpdate, 120L)', UI)

    def test_session_saf_actions_use_single_worker_and_never_add_permissions_or_send_requests(self):
        session = HISTORY[HISTORY.index('    private fun chooseSessionDocument('):HISTORY.index('    /** Session-local display predicate')]
        picker = session[:session.index('    private fun setSessionBusy(')]
        for mime in ('application/json', 'application/har+json', 'text/xml', 'application/xml',
                     'text/plain', 'application/octet-stream'):
            self.assertIn('"' + mime + '"', picker)
        for fragment in ('Intent.ACTION_CREATE_DOCUMENT', 'Intent.ACTION_OPEN_DOCUMENT', 'Intent.CATEGORY_OPENABLE',
                          'type = if (save) "application/json" else "*/*"', 'putExtra(Intent.EXTRA_MIME_TYPES,',
                          'DocumentsContract.EXTRA_INITIAL_URI', 'primary%3ADownload',
                          'Intent.EXTRA_TITLE', 'uri?.scheme != "content"',
                         'sessionWorker.execute', 'contentResolver.openOutputStream(uri, "wt")',
                         'contentResolver.openInputStream(uri)', 'output.use { ProxySession.write',
                          'input.use { SessionImporter.read', 'proxy.restoreHistory(restored, generation)',
                         'if (loaded) { resetHistoryPage(clearCards = true); renderHistory() }',
                         'History was not replaced', 'incomplete file', 'unredacted', 'setSessionBusy(false)'):
            self.assertIn(fragment, session)
        for forbidden in ('loadUrl(', 'newCall(', 'proxy.start(', 'proxy.stop(', 'setTlsInspection(', 'historyFilter ='):
            self.assertNotIn(forbidden, session)
        self.assertLess(session.index('SessionImporter.read(it)'), session.index('proxy.restoreHistory('))
        destroy = UI[UI.index('    override fun onDestroy()'):UI.index('    override fun changed()')]
        destroy += HISTORY[HISTORY.index('    fun close()'):HISTORY.index('    private fun buildHistoryPage(')]
        for fragment in ('sessionAlive.set(false)', 'sessionWorker.shutdownNow()', 'sessionStream.getAndSet(null)?.close()',
                         'main.removeCallbacks(renderUpdate)', 'main.removeCallbacks(historyPageUpdate)'):
            self.assertIn(fragment, destroy)
        android = '{http://schemas.android.com/apk/res/android}'
        manifest = ET.parse(ROOT / 'AndroidManifest.xml').getroot()
        self.assertEqual([p.get(android + 'name') for p in manifest.findall('uses-permission')], [
            'android.permission.INTERNET',
            'android.permission.ACCESS_NETWORK_STATE',
            'android.permission.FOREGROUND_SERVICE',
            'android.permission.FOREGROUND_SERVICE_SPECIAL_USE',
            'android.permission.POST_NOTIFICATIONS',
        ])

    def test_session_codec_is_streaming_bounded_versioned_and_byte_safe(self):
        model = (ROOT / 'src/dev/t4xsuite/proxy/ProxyModel.kt').read_text()
        codec = model[model.index('internal object ProxySession'):model.index('class InterceptedRequest(')]
        for fragment in ('com.google.gson.Gson()', 'gson.newJsonWriter', 'gson.newJsonReader', 't4xsuite-session',
                         'Strictness.STRICT', 'MAX_FILE = 96L * 1024 * 1024', 'length <= MAX_TOKEN',
                         'count <= ExchangeHistory.MAX_EXCHANGES', 'CodingErrorAction.REPORT', 'Base64.getEncoder()',
                         'Base64.getDecoder()', 'Charsets.ISO_8859_1', 'PlainHttpRequest.parse(',
                         'parsed.method == method && parsed.target == target', 'JsonToken.END_DOCUMENT', 'ExchangeHistory()'):
            self.assertIn(fragment, codec)
        for field in ('method', 'target', 'isHttps', 'status', 'elapsedMs', 'time', 'state', 'requestBase64',
                      'responseHeadersBase64', 'responseBodyBase64', 'responseMime'):
            self.assertIn('"' + field + '"', codec)
        for forbidden in ('readText(', 'readBytes(', 'JsonParser', 'fromJson(', 'CertificateAuthority', 'AndroidCaVault', 'Socket(', 'URL('):
            self.assertNotIn(forbidden, codec)

    def test_session_importer_uses_android_free_bounded_streams_and_mandatory_xml_backstops(self):
        importer = (ROOT / 'src/dev/t4xsuite/proxy/SessionImporter.kt').read_text()
        for fragment in ('MAX_FILE = 100_663_296L', 'PEEK = 65_536', 'BufferedInputStream(counted, PEEK)',
                         'stream.mark(PEEK)', 'stream.reset()', 'ProxySession.read(stream)', 'JsonReader(',
                         'Strictness.STRICT', 'CodingErrorAction.REPORT', 'MAX_DEPTH = 24',
                         'ExchangeHistory.MAX_EXCHANGES', 'ExchangeHistory()', 'PlainHttpRequest.parse(',
                         'SAXParserFactory.newInstance()', 'XMLConstants.FEATURE_SECURE_PROCESSING',
                         'disallow-doctype-decl', 'external-general-entities', 'external-parameter-entities',
                         'runCatching { factory.setFeature', 'runCatching { parser.setFeature',
                         'override fun startDTD(', 'override fun resolveEntity(', 'lexical-handler',
                         'Base64.getDecoder()', 'URI(url)', 'checkpoint()'):
            self.assertIn(fragment, importer)
        for forbidden in ('import android.', 'readText(', 'readBytes(', 'JsonParser', 'fromJson(', 'Socket(', 'URL('):
            self.assertNotIn(forbidden, importer)
        self.assertLess(importer.index('parser.setProperty("http://xml.org/sax/properties/lexical-handler"'),
                        importer.index('parser.parse('))

    def test_welcome_native_tap_focus_is_initial_local_only_and_external_pages_are_never_intercepted(self):
        touch = UI[UI.index('        // Only the initial local document owns this native focus action.'):UI.index('        webView.settings.apply {')]
        for fragment in ('welcomeActive && webView.url == "about:blank" && browserDataReset == null',
                         '!welcomeActive || webView.url != "about:blank" || browserDataReset != null) false',
                         'MotionEvent.ACTION_UP', 'view.performClick()', 'scaledTouchSlop', 'focusBrowserAddress()'):
            self.assertIn(fragment, touch)
        focus = UI[UI.index('    private fun focusBrowserAddress()'):UI.index('    private fun buildAboutPage()')]
        self.assertIn('input.requestFocus()', focus)
        self.assertIn('.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)', focus)
        for name, end in (('loadBrowserUrl', '    /** Stable cards'), ('showResponseInBrowser', '    private fun manageCa()')):
            region = UI[UI.index('    private fun ' + name):UI.index(end, UI.index('    private fun ' + name))]
            self.assertIn('welcomeActive = false', region)
        self.assertIn('if (external) welcomeActive = false', UI)
        self.assertEqual(UI.count('welcomeActive = true'), 3)  # launch, reset midpoint and restored welcome
        self.assertNotIn('addJavascriptInterface', UI)
        self.assertNotIn('evaluateJavascript', touch)

    def test_browser_address_has_no_shimmer_and_progress_is_capsule_clipped(self):
        capsule = LIQUID[LIQUID.index('    class AddressCapsule('):LIQUID.index('    // Workbench controls reuse')]
        for token in ('clipToOutline = true', 'outline.setRoundRect(0, 0, view.width, view.height, radius)',
                      'surface.setStroke(stroke, border)', 'surface.invalidateSelf()'):
            self.assertIn(token, capsule)
        for forbidden in ('ValueAnimator', 'repeatCount', 'postDelayed', 'postInvalidateOnAnimation',
                          'RenderEffect', 'loadUrl', 'requestLayout', 'Paint.Style.STROKE'):
            self.assertNotIn(forbidden, capsule)
        row = UI[UI.index('val addressRow = liquid.addressCapsule()'):UI.index('fun textWidth(label: TextView')]
        self.assertIn('addressRow.addView(browserProgress, FrameLayout.LayoutParams(MATCH, dp(2), Gravity.BOTTOM))', UI)
        self.assertIn('progressTintList = android.content.res.ColorStateList.valueOf(0xFFC9A227.toInt())', UI)
        self.assertIn('alpha = if (progress < 100) 1f else 0f', UI)
        self.assertIn('setProgress(progress, LiquidMotion.enabled(this))', UI)

    def test_browser_go_starts_only_loopback_proxy_even_in_external_vpn_mode(self):
        start = UI[UI.index('    private fun startBrowserProxy('):UI.index('    private fun requestNotificationPermissionIfNeeded()')]
        for token in ('ProxyRuntime.startProxy(applicationContext, inspectionCa)', 'installWebProxy(proxy.port)',
                      'pendingUrl = url', 'refreshCaState()', 'clearWebProxy()'):
            self.assertIn(token, start)
        for forbidden in ('appScope.captureMode', 'toggleProxy()', 'toggleCapture()', 'startExternalCapture(',
                          'startExternalVpn(', 'VpnService.prepare', 'VPN_CONSENT_REQUEST',
                          'T4xVpnService', 'ProxyRuntime.startVpn(', 'ProxyRuntime.stopVpn(',
                          'ProxyRuntime.stopProxy('):
            self.assertNotIn(forbidden, start)
        navigate = UI[UI.index('    private fun navigate()'):UI.index('    private fun loadBrowserUrl(')]
        self.assertIn('title = "Start your local proxy?"', navigate)
        self.assertIn('positiveLabel = "Start & continue"', navigate)
        self.assertIn('startBrowserProxy(normalized)', navigate)
        self.assertNotIn('toggleProxy()', navigate)
        self.assertNotIn('startExternalCapture(', navigate)
        # Proxy-tab behavior intentionally remains the separate mode-aware action.
        proxy_toggle = UI[UI.index('    private fun toggleProxy()'):UI.index('    /** Browser Go starts only')]
        self.assertIn('appScope.captureMode == CaptureMode.EXTERNAL_VPN', proxy_toggle)
        self.assertIn('startExternalCapture()', proxy_toggle)

    def test_browser_welcome_card_remains_local_and_native_tap_focus_is_scoped(self):
        start = UI[UI.index('webView.loadDataWithBaseURL("about:blank"'):UI.index('val proxyPage = buildProxyPage()')]
        for token in ('html,body{background:transparent!important}', '.search-prompt{',
                      'Tap anywhere to search or enter URL', 'Authorized Testing Only',
                      'document.getElementById(\'js-status\').textContent=\'JS Engine Ready\''):
            self.assertIn(token, start)
        for forbidden in ('fetch(', 'XMLHttpRequest', 'WebSocket(', 'location.href', 'https://'):
            self.assertNotIn(forbidden, start)
        touch = UI[UI.index('        // Only the initial local document owns this native focus action.'):UI.index('        webView.settings.apply {')]
        self.assertIn('welcomeActive && webView.url == "about:blank"', touch)
        self.assertIn('focusBrowserAddress()', touch)

    def test_desktop_frame_chrome_is_reversible_browser_only_and_never_reloads_from_layout(self):
        viewport = LIQUID[LIQUID.index('    class DockBrowserViewport('):LIQUID.index('    fun addressCapsule()')]
        for fragment in ('repeat(3)', 'DESKTOP VIEWPORT', 'private var desktop = false', 'visibility = View.GONE',
                         'if (desktop == enabled) return', 'chrome.visibility = if (enabled) View.VISIBLE else View.GONE',
                         'window.background = if (enabled)', 'else null', 'val inset = if (enabled) ui.dp(3) else 0',
                         'content.clipToOutline = enabled', 'setPadding(0, 0, 0, clearance)'):
            self.assertIn(fragment, viewport)
        for forbidden in ('WebView', '.reload(', 'onLayout(', 'onMeasure(', 'addOnLayoutChangeListener(', 'post(', 'scaleX', 'removeView('):
            # Comments explicitly explain the no-WebView-reparent contract.
            code = '\n'.join(line for line in viewport.splitlines() if not line.strip().startswith('/**'))
            self.assertNotIn(forbidden, code)
        self.assertEqual(UI.count('browserViewport.setDesktopMode(desktopMode)'), 1)
        about = UI[UI.index('    private fun buildAboutPage()'):UI.index('    private fun confirmBrowserDataReset(')]
        self.assertNotIn('setDesktopMode', about)

    def test_session_slim_is_limited_to_session_strip_visuals(self):
        session = LIQUID[LIQUID.index('    fun workbenchTab('):LIQUID.index('    fun diffText(')]
        for token in ('minWidth = dp(28)', 'setPadding(dp(12), 0, dp(8), 0)',
                      'setPadding(dp(8), 0, dp(8), 0)', 'maxOf(dp(48)',
                      'LinearLayout.LayoutParams(numberWidth, dp(48))', 'LinearLayout.LayoutParams(dp(48), dp(48))',
                      'fun repeaterSessionAdd(', 'textSize = 13f', 'setPadding(dp(10), 0, dp(10), 0)',
                      'cornerRadius = dp(14)', 'left, dp(10), right, dp(10)',
                      'override fun getPadding(padding: Rect): Boolean { padding.setEmpty(); return false }',
                      'number.paint.measureText(label)', 'background = sessionPillBackground(selected, 0, 0)',
                      'setSingleLine(true); includeFontPadding = false'):
            self.assertIn(token, session)
        self.assertIn('repeaterPill(label, if (selected) "selected" else "normal", click)', session)
        self.assertIn('repeaterPill("×") { close() }', session)
        self.assertIn('repeaterPill("+", click = click)', session)
        self.assertIn('text(label, 12, colors.foreground, true)', LIQUID)
        self.assertIn('minWidth = dp(48) // Compact visual pill', UI)
        self.assertIn('marginEnd = dp(5)', UI[UI.index('    private fun renderRepeaterTabs()'):UI.index('    private fun addRepeaterTab()')])
        self.assertEqual(48 - 2 * 10, 28)
        for color in ('#D6B56D', '#1E2733', '#080A0E', '#F2F4F7'):
            self.assertIn(color, session)

    def test_session_spacing_and_disjoint_select_close_ownership(self):
        session = LIQUID[LIQUID.index('    fun workbenchTab('):LIQUID.index('    fun repeaterSessionAdd(')]
        body, close = session.split('        val closeButton = ', 1)
        self.assertIn('setOnClickListener { click() }', body)
        self.assertIn('repeaterPill(label, if (selected) "selected" else "normal", click)', body)
        self.assertIn('setPadding(dp(12), 0, dp(8), 0)', body)
        self.assertIn('importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO', body)
        self.assertIn('LinearLayout.LayoutParams(numberWidth, dp(48))', body)
        self.assertNotIn('close()', body)
        self.assertIn('repeaterPill("×") { close() }', close)
        self.assertIn('isClickable = true', close)
        self.assertIn('alpha = 0.75f', close)
        self.assertIn('setPadding(dp(8), 0, dp(8), 0)', close)
        self.assertIn('LinearLayout.LayoutParams(dp(48), dp(48))', close)
        self.assertNotIn('click()', close)
        self.assertLess(session.index('addView(number,'), session.index('addView(closeButton,'))
        for token in ('setOnLongClickListener', 'TouchDelegate', 'translationX', 'setOnTouchListener'):
            self.assertNotIn(token, session)  # No long-press close, overlapping expansion or forwarding.
        self.assertIn('layoutDirection = View.LAYOUT_DIRECTION_LTR', session)
        self.assertIn('background = sessionPillBackground(selected, 0, 0)', session)
        add = LIQUID[LIQUID.index('    fun repeaterSessionAdd('):LIQUID.index('    // Session-strip only:')]
        self.assertIn('background = sessionPillBackground(false, 0, 0)', add)
        tabs = UI[UI.index('    private fun renderRepeaterTabs()'):UI.index('    private fun addRepeaterTab()')]
        self.assertIn('marginEnd = dp(5); topMargin = dp(2); bottomMargin = dp(2)', tabs)
        self.assertEqual(tabs.count('topMargin = dp(2); bottomMargin = dp(2)'), 2)
        self.assertIn('{ saveRepeaterDraft(); workbench.selected = tab.id; bindRepeaterTab() }, '
                      '{ closeRepeaterTab(tab, confirmDiscard = false) }', tabs)

    def test_visible_session_close_executes_adjacent_selection_and_cancellation(self):
        tab_ui = LIQUID[LIQUID.index('    fun workbenchTab('):LIQUID.index('    fun diffText(')]
        for token in ('showClose: Boolean', 'if (showClose)', 'repeaterPill("×") { close() }',
                      'contentDescription = "Close Repeater tab $label"', 'LinearLayout.LayoutParams(dp(48), dp(48))',
                      'number.background = null', 'sessionPillBackground(selected,'):
            self.assertIn(token, tab_ui)
        close = UI[UI.index('    private fun closeRepeaterTab('):UI.index('    private fun bindRepeaterTab(')]

    def test_repeater_portrait_has_only_two_compact_solid_toolbar_rows(self):
        build = UI[UI.index('    private fun buildRepeaterPage()'):UI.index('    private fun updateRepeaterClearance(')]
        toolbar = UI[UI.index('    private fun rebuildRepeaterToolbar()'):UI.index('    private fun showRepeaterToolbarTools()')]
        tabs = UI[UI.index('    private fun renderRepeaterTabs()'):UI.index('    private fun addRepeaterTab()')]
        self.assertNotIn('repeaterHeader?.addView(', build)
        self.assertEqual(toolbar.count('header.addView('), 2)
        self.assertEqual(build.count('workspace.addView(repeaterHeader,'), 1)
        self.assertNotIn('requestPanel.addView(liquid.workbenchStrip', build)
        self.assertEqual(tabs.count('strip.addView('), 2)  # numbered forEach + Add only
        self.assertIn('liquid.workbenchTab("${tab.id}"', tabs)
        self.assertIn('liquid.repeaterSessionAdd { addRepeaterTab() }', tabs)
        self.assertIn('workbench.tabs.size > 1', tabs)
        self.assertIn('closeRepeaterTab(tab, confirmDiscard = false)', tabs)
        actions = ['add(sendButton)', 'add(repeaterSchemeButton); add(rotateChip)', 'pill("Copy")',
                   'pill("Decoder")', 'pill("Comparer")', 'pill("Intruder")', 'pill("Float KB")', 'pill("Hide KB")']
        positions = [toolbar.index(token) for token in actions]
        self.assertEqual(positions, sorted(positions))
        self.assertIn('repeaterControlScroll = HorizontalScrollView', build)
        self.assertIn('repeaterTabScroll = HorizontalScrollView', build)
        pills = LIQUID[LIQUID.index('    fun repeaterPill('):LIQUID.index('    data class HttpPadGeometry')]
        for token in ('minWidth = dp(48); minHeight = dp(48)', 'Typeface.BOLD', '"android.widget.Button"',
                      'InsetDrawable', 'dp(6), 0, dp(6)', 'cornerRadius = dp(8)', 'view.elevation = 0f',
                      '#D6B56D', '#080A0E', '#E06C75', '#223042', '#78B9E8', '#1E2733', '#F2F4F7'):
            self.assertIn(token, pills)
        self.assertNotIn('setStroke', pills)
        self.assertNotIn('styleButton(', pills)

    def test_repeater_toolbar_detaches_reused_views_before_each_layout(self):
        build = UI[UI.index('    private fun buildRepeaterPage()'):UI.index('    private fun updateRepeaterClearance(')]
        toolbar = UI[UI.index('    private fun rebuildRepeaterToolbar()'):UI.index('    private fun showRepeaterToolbarTools()')]
        branch = toolbar.index('        if (split) {')
        for child in ('repeaterTabScroll', 'repeaterTabStrip', 'repeaterAiButton'):
            detach = f'({child}?.parent as? ViewGroup)?.removeView({child})'
            self.assertEqual(toolbar.count(detach), 1)
            self.assertLess(toolbar.index(detach), branch)
            self.assertNotRegex(build, rf'addView\({child}\b')
            for attachment in re.finditer(rf'addView\({child}\b', toolbar):
                self.assertLess(toolbar.index(detach), attachment.start())
        split, portrait = toolbar[branch:].split('        } else {', 1)
        self.assertIn('controls.addView(repeaterTabStrip, LinearLayout.LayoutParams(CONTENT, CONTENT))', split)
        self.assertIn('controls.addView(repeaterAiButton, LinearLayout.LayoutParams(dp(48), dp(48)))', split)
        self.assertEqual(portrait.count('repeaterTabScroll?.addView(repeaterTabStrip)'), 1)
        self.assertEqual(portrait.count('sessionRow.addView(repeaterTabScroll, LinearLayout.LayoutParams(0, CONTENT, 1f))'), 1)
        self.assertEqual(portrait.count('sessionRow.addView(repeaterAiButton, LinearLayout.LayoutParams(dp(48), dp(48)))'), 1)
        self.assertEqual(portrait.count('header.addView(sessionRow, layout())'), 1)
        self.assertNotIn('header.addView(repeaterTabScroll', toolbar)
        self.assertEqual(toolbar.count('header.addView(repeaterControlScroll, layout())'), 1)
        self.assertIn('rebuildRepeaterToolbar()', build)
        layout = UI[UI.index('    private fun updateRepeaterLayout()'):UI.index('    private fun toggleRepeaterRotate()')]
        self.assertIn('if (repeaterToolbarSplit != split) rebuildRepeaterToolbar()', layout)

    def test_repeater_actions_use_consistent_radius_and_hit_targets(self):
        style = LIQUID[LIQUID.index('    fun styleRepeaterPill('):LIQUID.index('    data class HttpPadGeometry')]
        for name, fill in (('solid', 'fill'), ('mask', 'Color.WHITE')):
            self.assertIn(f'val {name} = GradientDrawable().apply {{ setColor({fill}); cornerRadius = dp(8).toFloat() }}', style)
        self.assertEqual(style.count('cornerRadius = dp(8).toFloat()'), 2)
        self.assertNotIn('cornerRadius = dp(18)', style)
        session = LIQUID[LIQUID.index('    private fun sessionPillBackground('):LIQUID.index('    fun repeaterPill(')]

    def test_repeater_rotate_hides_chrome_and_restores_portrait(self):
        layout = UI[UI.index('    private fun isRepeaterLandscape()'):UI.index('    private fun showRepeaterToolbarTools()')]
        chrome = UI[UI.index('        // Repeater alone may expand'):UI.index('        page.setOnApplyWindowInsetsListener')]
        for token in ('!workbench.exitLandscape && (workbench.rotated || isRepeaterLandscape())',
                      'LinearLayout.LayoutParams(0, MATCH, 1f)', 'if (split) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL',
                      'repeaterSwitcher?.visibility = if (split) View.GONE else View.VISIBLE',
                      'liquid.glass(dp(22).toFloat())', 'val edge = if (split) dp(8) else 0',
                      'params.setMargins(edge, edge, edge, edge)', '"Exit Rotate" else "Rotate"',
                      'workbench.exitLandscape = exit && isRepeaterLandscape()',
                      'SCREEN_ORIENTATION_UNSPECIFIED', 'SCREEN_ORIENTATION_LANDSCAPE',
                      'header.removeAllViews(); controls.removeAllViews()',
                      '(repeaterTabStrip?.parent as? ViewGroup)?.removeView(repeaterTabStrip)',
                      'controls.addView(repeaterTabStrip', 'pill("Tools")', 'pill("KB Mode")'):
            self.assertIn(token, layout)
        for token in ('top.visibility = if (fullscreen || editing) View.GONE else View.VISIBLE',
                      'tabs.visibility = if (fullscreen || editing) View.GONE else View.VISIBLE',
                      'val pad = if (fullscreen) 0 else liquid.dim("screen_padding")',
                      'val gap = if (fullscreen) 0 else dp(8)', 'updateDockClearance()'):
            self.assertIn(token, chrome)
        self.assertIn('next != Route.REPEATER) { hideRepeaterKeyboard(); repeaterChrome?.invoke(false, null) }', UI)
        self.assertIn('if (next == Route.REPEATER) updateRepeaterLayout()', UI)
        self.assertIn('syncRepeaterOrientation()', UI)

    def test_repeater_floating_pad_is_local_retained_independent_overlay(self):
        pad = LIQUID[LIQUID.index('    data class HttpPadGeometry'):LIQUID.index('    // End Repeater-only solid chrome/input pad.')]
        input_ui = UI[UI.index('    private fun setRepeaterKeyboard('):UI.index('    private fun handleRepeaterShortcut(')]
        for token in ('widthDp: Int = 540', 'heightDp: Int = 280', 'x: Float = .5f', 'y: Float = 1f',
                      'setOnTouchListener', 'event.rawX - startX', 'event.rawY - startY',
                      'geometry.x =', 'geometry.y =', 'coerceIn(240, 1200)', 'coerceIn(144, 640)',
                      'drag(handle, false); drag(resize, true)', 'Width −', 'Width +', 'Height −', 'Height +',
                      '"1234567890"', '"qwertyuiop"', '"asdfghjkl"', '"zxcvbnm"',
                      '"Shift"', '"Space", "Tab", "Enter", "Backspace", "Paste", "Clear"',
                      'requestDisallowInterceptTouchEvent(true)', 'LinearLayout.LayoutParams(0, -1, 1f)',
                      'LinearLayout.LayoutParams(-1, 0, 1f)', 'minWidth = 0; minHeight = 0',
                      'RepeaterPadMath.textSize(pad.width / density, pad.height / density)',
                      'keys.forEach { it.textSize = size }', 'lastTextSize != size',
                      'width = (pad.width / context.resources.displayMetrics.density).toInt()'):
            self.assertIn(token, pad)
        self.assertIn(r'''"/:?&={}[]\"'\\-_"''', pad)
        for token in ('val padGeometry = LiquidUi.HttpPadGeometry()', 'showSoftInputOnFocus = !workbench.floatKb',
                      'repeaterPad = liquid.httpPad(workbench.padGeometry', 'padOverlay.addOnLayoutChangeListener',
                      'repeaterPadHost = padOverlay', 'page.addView(padOverlay, FrameLayout.LayoutParams(MATCH, MATCH))',
                      'padOverlay.addView(repeaterPad, FrameLayout.LayoutParams(0, 0))',
                      'isClickable = false; isFocusable = false'):
            self.assertIn(token, UI)
        for token in ('showSoftInputOnFocus = !floating', 'hideSoftInputFromWindow', 'showSoftInput(this',
                      'RepeaterPadMath.fit(host.width, host.height',
                      'params.leftMargin = bounds.x; params.topMargin = bounds.y',
                      'connection.beginBatchEdit()', 'connection.endBatchEdit()', 'finishComposingText()',
                      'deleteSurroundingTextInCodePoints(1, 0)', 'editor.selectionStart != editor.selectionEnd',
                      'editor.onTextContextMenuItem(android.R.id.paste)', 'setTitle("Clear this request?")'):
            self.assertIn(token, input_ui)
        update = input_ui[input_ui.index('    private fun updateRepeaterPad()'):input_ui.index('    private fun keepRepeaterCursorVisible()')]
        for forbidden in ('repeaterPanels', 'repeaterRequestPanel', 'repeaterResponsePanel', 'repeaterWorkspace',
                          'setPadding(', 'requestLayout(', 'keepRepeaterCursorVisible()', 'topInset', 'bottomInset'):
            self.assertNotIn(forbidden, update)
        for forbidden in ('ScrollView', 'workbenchStrip', 'setHorizontallyScrolling(true)'):
            self.assertNotIn(forbidden, pad)
        build = UI[UI.index('    private fun buildRepeaterPage()'):UI.index('    private fun updateRepeaterClearance(')]
        self.assertGreater(build.index('page.addView(padOverlay'), build.index('page.addView(switcher'))
        self.assertNotIn('bodyHost.addView(repeaterPad', build)
        for forbidden in ('Socket(', 'WebView(', 'getSharedPreferences', 'writeText(', 'Runtime.getRuntime', 'setInputMethod'):
            self.assertNotIn(forbidden, pad + input_ui)

    def test_repeater_system_ime_and_hardware_shortcuts_are_scoped(self):
        shortcuts = UI[UI.index('    private fun handleRepeaterShortcut('):UI.index('    private fun saveRepeaterDraft(')]
        for token in ('if (route != Route.REPEATER) return false', 'KEYCODE_F5', 'KEYCODE_ENTER && event.isCtrlPressed',
                      'KEYCODE_TAB && event.isCtrlPressed', 'KEYCODE_ESCAPE', 'event.repeatCount == 0',
                      'escape -> hideRepeaterKeyboard()', 'saveRepeaterDraft()', '% workbench.tabs.size',
                      'send -> if (currentTab.call == null) sendRepeaterRequest()'):
            self.assertIn(token, shortcuts)
        for token in ('setOnKeyListener { _, keyCode, event -> handleRepeaterShortcut(keyCode, event) }',
                      'override fun dispatchKeyEvent', 'override fun dispatchTouchEvent',
                      'toolDialogs.none { it.isShowing }', '!contains(repeaterEditor) && !contains(repeaterPad) && !contains(repeaterHeader)',
                      'scaledTouchSlop', 'WindowInsetsAnimation.Callback', 'animation.typeMask and android.view.WindowInsets.Type.ime()',
                      'if (!repeaterImeAnimating) repeaterChrome?.invoke', 'editor.bringPointIntoView',
                      'IME_FLAG_NO_EXTRACT_UI'):
            self.assertIn(token, UI + LIQUID)
        for forbidden in ('com.google.android.inputmethod', 'com.samsung.android.honeyboard', 'com.touchtype.swiftkey'):
            self.assertNotIn(forbidden, UI + LIQUID)

    def test_workbench_actions_are_local_bounded_and_lifecycle_owned(self):
        tools = UI[UI.index('    // Workbench dialogs/actions.'):UI.index('    // End workbench dialogs/actions.')]
        for token in ('getSystemService(CLIPBOARD_SERVICE)', 'ClipData.newPlainText',
                      'android.content.extra.IS_SENSITIVE', 'value.length > 256 * 1024',
                      'Copy as cURL', 'Copy as Python', 'Send to Decoder', 'Send to Comparer',
                      'Slot A', 'Slot B', 'Send to Intruder', 'Unsigned (alg: none)', 'Keep header',
                      'toolWorker.submit', 'toolJobs.remove(dialog)?.cancel(true)',
                      'input.text.toString().trim() == token', 'main.postDelayed(this, 120)',
                      'Intent.ACTION_OPEN_DOCUMENT', 'uri?.scheme != "content"',
                      'bytes.size() + n <= 256 * 1024', 'newDecoder()',
                      'intruderRun?.cancel()', 'run.execute { row -> main.post',
                      'cardTextButton("Start", primary = true, workbench = true)', 'cardTextButton("Stop", danger = true, workbench = true)',
                      'template.text.replace(a, b, "§${template.text.substring(a, b)}§")'):
            self.assertIn(token, tools)
        self.assertNotIn('RepeaterClient.newCall', tools)
        self.assertNotIn('verify=False', tools)
        for token in ('ArrayBlockingQueue<Runnable>(2)', 'ArrayBlockingQueue<Runnable>(1)',
                      'searchWorker.shutdownNow(); toolWorker.shutdownNow()', 'wordlistStream.getAndSet(null)?.close()'):
            self.assertIn(token, UI)
        search = HISTORY[HISTORY.index('    private fun renderHistory('):HISTORY.index('    private fun applyHistoryRender(')]
        for token in ('historyRenderEpoch.incrementAndGet()', 'historyRenderEpoch.get() != epoch',
                      'searchWorker.queue.clear()', 'WorkbenchTools.matches(query, it)', 'proxy.searchHistoryBodies('):
            self.assertIn(token, search)
        self.assertNotIn('WorkbenchTools.matches(query, proxy.materialize(row))', search)
        self.assertIn('if (proxy.historyGeneration == generation) applyHistoryRender(history, visible, filtered.size)', search)
        self.assertEqual(HISTORY.count('if (activeSwipe != null) { pendingRefresh = true; return }'), 2)
        self.assertIn('if (pendingRefresh) main.post(historyPageUpdate)', HISTORY)
        helpers = LIQUID[LIQUID.index('    // Workbench controls'):LIQUID.index('    // End workbench controls.')]
        for token in ('minHeight = dp(48)', 'InputFilter.LengthFilter(limit)', 'repeaterPill(label, if (selected)',
                      'colors.success else colors.error', 'SPAN_EXCLUSIVE_EXCLUSIVE'):
            self.assertIn(token, helpers)
        for forbidden in ('Socket(', 'URL(', 'WebView(', 'Animator', 'Timer('):
            self.assertNotIn(forbidden, helpers)

class HistoryInspectorTaskContracts(unittest.TestCase):

    def test_history_connect_method_is_single_line_in_a_wider_aligned_column(self):
        card = HISTORY[HISTORY.index('    private inner class HistoryViewHolder('):HISTORY.index('        fun bind(exchange: ProxyExchange)')]
        method = card[card.index('private val method ='):card.index('        private val status =')]
        for token in ('isSingleLine = true', 'maxLines = 1', 'textSize = 9.5f',
                      'typeface = Typeface.DEFAULT_BOLD', 'setPadding(dp(4), dp(2), dp(4), dp(2))'):
            self.assertIn(token, method)
        self.assertIn('cells.addView(methodCell, LinearLayout.LayoutParams(dp(58), CONTENT)', card)

    def test_history_action_background_matches_proxy(self):
        helper = LIQUID[LIQUID.index('    fun historyCardButton('):LIQUID.index('    /** Two-way History inspector segment:')]
        self.assertEqual(helper, '    fun historyCardButton(label: String, click: () -> Unit) = inlineToolbarButton(label, inset = 9, click = click).apply {\n        val fill = StateListDrawable().apply {\n            addState(intArrayOf(-android.R.attr.state_enabled), shape(colors.background, 6, colors.stroke))\n            addState(intArrayOf(), shape(colors.background, 6, colors.stroke))\n        }\n        background = object : InsetDrawable(RippleDrawable(ColorStateList.valueOf(colors.ripple), fill, shape(Color.WHITE, 6)),\n            0, dp(9), 0, dp(9)) {\n            override fun getPadding(padding: Rect): Boolean { padding.setEmpty(); return false }\n        }\n    }\n\n')
        shape = LIQUID[LIQUID.index('    fun shape('):LIQUID.index('    /** Original JPEG,')]
        self.assertIn('setStroke(dp(1), it)', shape)
        inline = LIQUID[LIQUID.index('    private fun inlineToolbarButton('):LIQUID.index('    /** Sibling of the route host:')]
        for token in ('minWidth = dim("touch_target"); minHeight = dim("touch_target")', 'textSize = 12f'):
            self.assertIn(token, inline)
        self.assertNotIn('setTextColor', helper)

    def test_pending_chip_uses_cool_strip_color_without_changing_text(self):
        self.assertIn('pendingLabel = chip("0 PAUSED", p.secondary, liquid.methodStripColor)', UI)
        self.assertNotIn('pendingLabel = chip("0 PAUSED", p.secondary, p.selected)', UI)

    def test_history_table_header_and_status_use_scoped_opaque_backgrounds(self):
        drawable = LIQUID[LIQUID.index('    fun historyHeaderBackground()'):LIQUID.index('    fun methodColor(')]
        self.assertEqual(drawable, '''    fun historyHeaderBackground() = GradientDrawable().apply {
        setColor(0xFF1E242D.toInt())
        cornerRadius = dp(10).toFloat()
        setStroke(dp(1), 0xFF2D3542.toInt())
    }

''')
        history = HISTORY[HISTORY.index('    private inner class HistoryViewHolder('):HISTORY.index('        fun bind(exchange:', HISTORY.index('    private inner class HistoryViewHolder('))]
        page = HISTORY[HISTORY.index('    private fun buildHistoryPage()'):HISTORY.index('    private fun resetHistoryPage(')]
        for token in ('liquid.shape(0xFF0F141D.toInt(), 10, 0xFF232B38.toInt())',
                      'setPadding(dp(1), dp(1), dp(1), dp(1))', 'clipToOutline = true',
                      'setBackgroundColor(0xFF141922.toInt())', 'setBackgroundColor(0xFF232B38.toInt())',
                      '"METHOD" to 58, "STATUS" to 34, "HOST / PATH" to 0, "TAP >" to 14',
                      'text(caption, 10, 0xFF8E9BAE.toInt())', 'typeface = Typeface.DEFAULT_BOLD',
                      'table.addView(columns)', 'table.addView(historyRows, LinearLayout.LayoutParams(MATCH, 0, 1f))',
                      'content.addView(table, LinearLayout.LayoutParams(MATCH, 0, 1f))', 'historyRows = ListView(this)',
                      'divider = null', 'dividerHeight = 0', 'selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)',
                      'emptyView = historyEmpty', 'adapter = historyAdapter'):
            self.assertIn(token, page)
        self.assertIn('private val status = text("—", 11, colors().secondary)', history)
        self.assertIn('Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)', history)
        self.assertIn('cells.addView(status, LinearLayout.LayoutParams(dp(34), CONTENT).apply { marginEnd = dp(6) })', history)
        self.assertNotIn('colors().selected', history)
        self.assertIn('status.setTextColor(liquid.statusColor(exchange.status))', HISTORY)

    def test_history_table_widens_to_six_dp_edge_and_session_export_preserves_retained_connect(self):
        page = HISTORY[HISTORY.index('    private fun buildHistoryPage()'):HISTORY.index('    private fun resetHistoryPage(')]
        for token in ('val content = liquid.column()',
                      'fun controlsLayout(top: Int = 0) = layout(top).apply {\n'
                      '            leftMargin = dp(14)\n            rightMargin = dp(14)',
                      'content.addView(table, LinearLayout.LayoutParams(MATCH, 0, 1f))',
                      'content.addView(header, controlsLayout())',
                      'content.addView(searchCapsule, controlsLayout(top = 4))', 'content.addView(historyCount, controlsLayout(top = 4))',
                      'content.addView(toolbar, controlsLayout())',
                      'content.addView(protocolScroll, controlsLayout())', 'return content'):
            self.assertIn(token, page)
        self.assertEqual(page.count('clipToPadding = false'), 1)
        self.assertIn('clipToPadding = false', page[page.index('historyRows = ListView(this)'):page.index('table.addView(historyRows,')])
        for obsolete in ('-dp(14)', 'clipChildren = false', 'return scroll(content)', 'table.layoutParams'):
            self.assertNotIn(obsolete, page)
        width = UI[UI.index('        updateAboutRouteWidth = {'):UI.index('        fun updateDockClearance()')]
        for token in ('val pad = if (route == Route.HISTORY) dp(6) else if (wideRoute) 0 else gutter',
                      'page.setPadding(pad + (safe?.left ?: 0), page.paddingTop, pad + (safe?.right ?: 0), page.paddingBottom)'):
            self.assertIn(token, width)
        self.assertEqual(width.count('params.leftMargin = gutter - pad'), 2)  # Header and dock remain at 20dp.
        self.assertEqual(width.count('params.rightMargin = params.leftMargin'), 2)
        self.assertIn('if (route == Route.ABOUT || route == Route.HUB || route == Route.HISTORY) updateAboutRouteWidth?.invoke()', UI)
        select = UI[UI.index('    private fun select(next: Route)'):UI.index('        val frame = contentFrame ?: return', UI.index('    private fun select(next: Route)'))]
        self.assertIn('route == Route.HISTORY || next == Route.HISTORY', select)
        layout = UI[UI.index('    private fun layout('):]
        self.assertIn('LinearLayout.LayoutParams(MATCH, CONTENT).apply { topMargin = dp(top) }', layout)
        session = HISTORY[HISTORY.index('    private fun chooseSessionDocument('):HISTORY.index('    /** Session-local display predicate')]
        saving_start = session.index('if (requestCode == 6101) {')
        saving = session[saving_start:session.index('                } else {', saving_start)]
        self.assertIn('output.use { ProxySession.write(it, proxy.history(), proxy::materialize) }', saving)
        for forbidden in ('.filter', 'historyFilter', 'historyQuery', 'visibleHistoryLimit'):
            self.assertNotIn(forbidden, saving)

    def test_compact_history_rows_toggle_lazy_split_inspector_and_preserve_actions(self):
        card = HISTORY[HISTORY.index('    private inner class HistoryViewHolder('):HISTORY.index('    private fun historyExchangeDetails(')]
        for token in ('val card = liquid.column()', 'minimumHeight = dp(48)',
                      'FrameLayout.LayoutParams(dp(3), dp(48), Gravity.START)',
                      'setBackgroundColor(0xFFD6B56D.toInt())', '0xFF191712.toInt()',
                      'rowIndex % 2 == 1', '0xFF0B0F16.toInt()', 'Color.TRANSPARENT',
                      'setBackgroundColor(0xFF1F2633.toInt())', 'LinearLayout.LayoutParams(MATCH, dp(1))',
                      'private val method = methodPill("", colors().secondary)',
                      'method.setTextColor(liquid.methodColor(exchange.method))',
                      'private val hostPath = text("", 12, 0xFF8E9BAE.toInt())',
                      'maxLines = 1', 'ellipsize = TextUtils.TruncateAt.END',
                      'ForegroundColorSpan(0xFFF2F4F7.toInt())', 'StyleSpan(Typeface.BOLD)',
                      'append(" $fullPath")', 'exchange.state == ExchangeState.PAUSED',
                      'trafficRow.setOnClickListener', 'expanded = !expanded',
                      'historyExpanded.add(id) else historyExpanded.remove(id)',
                      'accent.visibility = if (expanded) View.VISIBLE else View.INVISIBLE',
                      'LiquidMotion.expand(detailPanel, expanded)', 'card.addView(trafficRow)',
                      'card.addView(detailPanel)', 'selectHistoryDetail(true)',
                      'historyInspectorTab("Request", false) { selectHistoryDetail(true) }',
                      'historyInspectorTab("Response", false) { selectHistoryDetail(false) }',
                      'detailPanel.addView(replay', 'detailPanel.addView(tunnelNote',
                      'liquid.historyCardButton("Send to Repeater") { withHistoryExchange(id) { sendToRepeater(it) } }',
                      'exchange.request.isNotBlank() && exchange.method != "CONNECT"',
                      'liquid.cardTextButton("Export / Copy · Tools") { withHistoryExchange(id) { showExchangeTools(it) } }'):
            self.assertIn(token, card)
        self.assertNotIn('liquid.panel()', card)
        self.assertNotIn('Details +', card)
        self.assertNotIn('View response', card)
        self.assertNotIn('private val preview', card)
        self.assertNotIn('detailPanel.addView(preview', card)
        loader = card[card.index('        private fun loadHistoryDetails()'):]
        self.assertLess(loader.index('if (!expanded) return'), loader.index('detailViewer.start'))
        for token in ('historyDetailSource(id, request)', 'val request = requestSelected',
                       'detailGeneration == detailToken', 'expanded &&', 'val id = this.id', 'this.id == id',
                       'historySearchEpoch.get() == generation'):
            self.assertIn(token, loader)
        replay = HISTORY[HISTORY.index('    private fun sendToRepeater('):] + UI[UI.index('    private fun openRepeaterDraft('):UI.index('    private fun showResponseInBrowser(')]
        self.assertIn('Encrypted tunnels have no captured request.', replay)
        self.assertIn('openRepeaterDraft(historyRequestForRepeater(exchange)', replay)
        self.assertNotIn('sendRepeaterRequest(', replay)

    def test_method_pill_drawable_is_flat_opaque_neutral_for_both_cards(self):
        drawable = LIQUID[LIQUID.index('    fun methodPillBackground()'):LIQUID.index('    /** History header/status only:')]
        self.assertEqual(drawable, '''    fun methodPillBackground() = GradientDrawable().apply {
        setColor(0xFF1E242D.toInt())
        cornerRadius = dp(10).toFloat()
        setStroke(dp(1), 0xFF2D3542.toInt())
    }

''')
        wrapper = UI[UI.index('    private fun methodPill('):UI.index('    private fun chip(')]
        self.assertIn('chip(value, foreground, liquid.methodStripColor)', wrapper)
        self.assertIn('backgroundTintList = null', wrapper)
        self.assertIn('background = liquid.methodPillBackground()', wrapper)
        self.assertEqual(UI.count('liquid.methodPillBackground()'), 1)
        self.assertIn('summary.addView(methodPill(exchange.method, liquid.methodColor(exchange.method)))', UI)
        self.assertIn('private val method = methodPill("", colors().secondary)', HISTORY)
        self.assertIn('method.setTextColor(liquid.methodColor(exchange.method))', HISTORY)

    def test_slim_card_actions_keep_touch_bounds_and_selected_style(self):
        baseline = LIQUID
        slim = baseline[baseline.index('    /** Two-way History inspector segment:'):baseline.index('    /** Proxy-only compact solid controls:')]
        for token in ('cardTextButton(label, click = click)', 'inlineToolbarButton(label, inset = 10, click = click)',
                      'styleCardTextButton(this, selected = selected)', 'view.isSelected = selected',
                      'shape(if (selected) { if (workbench) 0xFF0F141D.toInt() else colors.panel } else colors.background, 6, stroke)',
                      '0, dp(10), 0, dp(10)', 'padding.setEmpty(); return false', 'RippleDrawable',
                      '-android.R.attr.state_enabled', 'colors.muted'):
            self.assertIn(token, slim)
        self.assertNotIn('buttonBackground(', slim)
        inline = LIQUID[LIQUID.index('    private fun inlineToolbarButton('):LIQUID.index('    /** Sibling of the route host:')]
        for token in ('minWidth = dim("touch_target"); minHeight = dim("touch_target")', 'textSize = 12f',
                      'setPadding(dp(8), 0, dp(8), 0)', 'elevation = 0f'):
            self.assertIn(token, inline)
        self.assertEqual(48 - 2 * 10, 28)
        card = UI[UI.index('    private fun interceptionCard('):UI.index('    private fun sendRepeaterRequest()')]
        self.assertIn('liquid.cardTextButton("Edit")', card)
        self.assertIn('liquid.cardTextButton("Forward", primary = true)', card)
        self.assertIn('liquid.cardTextButton("Export / Copy · Tools")', HISTORY)
        select = HISTORY[HISTORY.index('        private fun selectHistoryDetail('):HISTORY.index('        private fun loadHistoryDetails()')]
        self.assertEqual(select.count('liquid.styleCardTextButton('), 2)
        self.assertNotIn('buttonBackground(', select)

    def test_proxy_controls_and_workbench_actions_use_scoped_flat_slim_styles(self):
        proxy = UI[UI.index('    private fun buildProxyControls()'):UI.index('    private inner class HistoryHost')]
        for label in ('Start proxy', 'Request interception · Off', 'Response interception · Off',
                      'HTTPS inspection · Off', 'Export CA certificate', 'Delete CA'):
            self.assertIn(label, proxy)
        self.assertIn('liquid.proxyControlButton("Start proxy"', proxy)
        self.assertIn('liquid.proxyControlButton("Request interception · Off"', proxy)
        self.assertIn('liquid.proxyControlButton("Response interception · Off"', proxy)
        self.assertIn('liquid.proxyControlButton("HTTPS inspection · Off"', proxy)
        self.assertIn('background = android.graphics.drawable.LayerDrawable(arrayOf(base, smoke, edge))', proxy)
        self.assertIn('if (running) "pause" else "play"', UI)
        self.assertIn('liquid.styleProxyControlButton(this, selected = enabled, toggle = true)', UI)
        helper = LIQUID[LIQUID.index('    /** Proxy-only compact solid controls:'):LIQUID.index('    /** Sibling of the route host:')]
        for token in ('inset = 4', 'dp(4)', '0xFF0F141D', '0xFF080A0E', '0xFF232B38',
                      'dp(1)', 'minWidth = dim("touch_target"); minHeight = dim("touch_target")'):
            self.assertIn(token, helper)
        for method in ('showDecoder(', 'showComparer(', 'showIntruder('):
            a = UI.index('    private fun ' + method)
            b = UI.find('\n    private fun ', a + 10)
            dialog = UI[a:b if b >= 0 else None]
            # Captured Intruder result rows are not setup/action controls.
            self.assertNotIn('actionButton(', dialog.split('        start.setOnClickListener {')[0])
            self.assertIn('liquid.cardTextButton(', dialog)
        self.assertIn('cardTextButton(item.label, workbench = true)', UI)
        for label in ('Encode', 'Decode', 'Copy output', 'Unsigned (alg: none)', 'Keep header', 'Response',
                      'Line-by-line', 'Compare', 'Add § Marker', 'Number Range',
                      'Wordlist', 'Delay: 150 ms', 'Load .txt wordlist', 'Start', 'Stop'):
            self.assertIn(f'cardTextButton("{label}",', UI)
        self.assertIn('liquid.styleCardTextButton(button, selected = WorkbenchTools.Codec.entries[index] == item, workbench = true)', UI)
        self.assertIn('cardTextButton("Stop", danger = true, workbench = true)', UI)

    def test_gold_smoke_surface_is_exclusive_to_top_proxy_controls(self):
        controls = UI[UI.index('    private fun buildProxyControls()'):UI.index('    // Phase 2 capture-scope controls.')]
        for token in ('proxyCard = liquid.panel()', 'liquid.dim("panel_radius")',
                      'setColor(0xFF0B0E14.toInt())', 'GradientDrawable.Orientation.TL_BR',
                      'intArrayOf(0x28D6B56D, 0x0FD6B56D, 0x04080A0E)',
                      'setColor(Color.TRANSPARENT)', 'setStroke(dp(1), 0x78D6B56D)',
                      'LayerDrawable(arrayOf(base, smoke, edge))', 'elevation = 0f'):
            self.assertIn(token, controls)
        self.assertEqual(UI.count('intArrayOf(0x28D6B56D, 0x0FD6B56D, 0x04080A0E)'), 1)
        section = UI[UI.index('    private fun proxySection('):UI.index('    private fun scroll(')]
        self.assertIn('background = liquid.proxySurface()', section)
        self.assertNotIn('LayerDrawable', section)
        match = UI[UI.index('    private fun buildMatchReplaceCard()'):UI.index('    private fun renderMatchReplace()')]
        self.assertIn('background = liquid.shape(0xFF0F141D.toInt(), 16, 0xFF232B38.toInt())', match)
        page = UI[UI.index('    private fun buildProxyPage()'):UI.index('    private fun matchReplaceButton(')]
        self.assertIn('proxySection("Interception"', page)
        self.assertIn('proxySection("Certificate / HTTPS lab"', page)
        self.assertNotIn('LayerDrawable', page + match)

    def test_payload_row_actions_are_slim_without_changing_pack_actions_or_handoffs(self):
        pack = HUB_UI[HUB_UI.index('    private fun showPayloadPack('):HUB_UI.index('    private fun openStore()')]
        for token in ('actionButton("Copy all", true)', 'actionButton("Load in Intruder", false)',
                      'payloadActionButton("Copy", false) { copyText("Payload ${index + 1}", payload) }',
                      'payloadActionButton("To Repeater", true) { closePack?.invoke(); onRepeaterPayload(payload) }',
                      'LinearLayout.LayoutParams(0, dp(48), 1f)', 'marginEnd = dp(5)',
                      'actionButton(text, false, action)', 'setTextColor(if (repeater) GOLD else SECONDARY)',
                      'backgroundTintList = null', 'android.graphics.drawable.InsetDrawable(',
                      'shape(if (repeater) 0xFF1C1A14.toInt() else 0xFF141922.toInt(), 8,',
                      'if (repeater) 0x66D6B56D else 0xFF232B38.toInt()', '0, dp(9), 0, dp(9)',
                      'padding.setEmpty(); return false', 'minimumHeight = dp(48)', 'elevation = 0f'):
            self.assertIn(token, pack)
        shared = HUB_UI[HUB_UI.index('    private fun actionButton('):HUB_UI.index('    private fun copyText(')]
        for token in ('label(text, 12,', 'bold = true', 'minHeight = dp(48)', 'setOnClickListener { action() }'):
            self.assertIn(token, shared)
        self.assertEqual(48 - 2 * 9, 30)
        self.assertEqual(HUB_UI.count('payloadActionButton('), 3)  # Only the two per-item actions.

    def test_play_pause_vectors_are_native_24dp_tintable_drawables(self):
        ns = '{http://schemas.android.com/apk/res/android}'
        for icon_name, offset in (('play', 3), ('pause', 4.5)):
            path = ROOT / f'res/drawable/ic_liquid_{icon_name}.xml'
            self.assertTrue(path.is_file())
            vector = ET.parse(path).getroot()
            self.assertEqual(vector.tag, 'vector')
            self.assertEqual(vector.get(ns + 'width'), '24dp')
            self.assertEqual(vector.get(ns + 'height'), '24dp')
            self.assertEqual(vector.get(ns + 'tint'), '?android:attr/colorControlNormal')
            self.assertEqual(vector.find('group/path').get(ns + 'fillColor'), '#FFFFFFFF')
            self.assertEqual(float(vector.find('group').get(ns + 'scaleX')), 24 / 512)
            self.assertEqual(float(vector.find('group').get(ns + 'scaleY')), 24 / 512)
            self.assertEqual(float(vector.find('group').get(ns + 'translateX')), offset)
            self.assertIn('Font Awesome Free 6.7.2', path.read_text())
            self.assertIn('CC BY 4.0', path.read_text())
            self.assertIn(f'`res/drawable/ic_liquid_{icon_name}.xml`', (ROOT / 'architecture.md').read_text())

    def test_universal_http_colors_charcoal_strips_and_display_only_url_cap(self):
        self.assertIn('val methodStripColor = 0xFF1E242D.toInt()', LIQUID)
        self.assertIn('HttpMessageEditor.methodColorHex(method)', LIQUID)
        self.assertIn('HttpMessageEditor.statusColorHex(status)', LIQUID)
        self.assertIn('methodColor(method.value), true)', LIQUID)
        self.assertIn('val color = statusColor(code)', LIQUID)
        self.assertIn('status.setTextColor(liquid.statusColor(exchange.status))', HISTORY)
        self.assertIn('statusCode in 200..599) liquid.statusColor(statusCode) else state.second', UI)
        self.assertIn('methodPill("", colors().secondary)', HISTORY)
        card = UI[UI.index('    private fun interceptionCard('):UI.index('    private fun sendRepeaterRequest()')]
        self.assertIn('methodPill(exchange.method, liquid.methodColor(exchange.method))', card)
        self.assertIn('text(interceptTargetLabel(exchange.target), 13', card)
        self.assertIn('maxLines = 2', card)
        self.assertIn('ellipsize = TextUtils.TruncateAt.END', card)
        self.assertIn('setText(if (editorsPopulated) raw else "")', card)
        self.assertIn('takeIf { it != initialEditorText }', card)
        self.assertIn('forward(edited)', card)
        self.assertNotIn('exchange.target =', card)
        self.assertNotIn('interceptTargetLabel(raw)', card)

    def test_proxy_start_requires_detected_installed_ca_for_inspection(self):
        start = UI[UI.index('    private fun toggleProxy()'):UI.index('    private fun installWebProxy(')]
        self.assertLess(start.index('refreshCaState()'), start.index('if (caInstalled) caVault.load()'))
        self.assertIn('ProxyRuntime.startProxy(applicationContext, inspectionCa)', start)
        self.assertIn('inspectionCa == null', start)
        local_start = PROXY[PROXY.index('@Synchronized fun start('):PROXY.index('@Synchronized fun stop(')]
        self.assertIn('tlsInspection = inspectionCa != null', local_start)
        self.assertIn('caIdentity = inspectionCa', local_start)

    def test_phase3_manifest_keeps_launcher_visibility_and_registers_consent_vpn(self):
        manifest = ET.parse(ROOT / 'AndroidManifest.xml').getroot()
        android = '{http://schemas.android.com/apk/res/android}'
        queries = manifest.findall('queries')
        self.assertEqual(len(queries), 1)
        self.assertEqual([item.tag for item in queries[0]], ['intent'])
        intent = queries[0].find('intent')
        self.assertEqual([(item.tag, item.attrib) for item in intent], [
            ('action', {android + 'name': 'android.intent.action.MAIN'}),
            ('category', {android + 'name': 'android.intent.category.LAUNCHER'})])
        self.assertNotIn('QUERY_ALL_PACKAGES', (ROOT / 'AndroidManifest.xml').read_text())
        vpn = manifest.find('application/service[@' + android + 'name=".proxy.T4xVpnService"]')
        self.assertIsNotNone(vpn)
        self.assertEqual(vpn.get(android + 'permission'), 'android.permission.BIND_VPN_SERVICE')
        self.assertEqual(vpn.get(android + 'exported'), 'false')
        self.assertIn('android.net.VpnService', (ROOT / 'AndroidManifest.xml').read_text())

    def test_phase2_scope_store_private_thread_safe_discovery_contract(self):
        for token in ('enum class CaptureMode { IN_APP_BROWSER, EXTERNAL_VPN }',
                      'getSharedPreferences("t4x_vpn_scope", Context.MODE_PRIVATE)',
                      'getOrDefault(CaptureMode.IN_APP_BROWSER)', 'synchronized(lock)',
                      'packages.toSet()', 'putStringSet("target_packages", owned.toSet())',
                      '@Volatile private var instance', 'context.applicationContext',
                      'includeSystemApps: Boolean = false', 'getInstalledApplications(0)',
                      'getLaunchIntentForPackage(pkg)', 'pkg == app.packageName',
                      'ApplicationInfo.FLAG_SYSTEM', '!includeSystemApps && system && !browser',
                      'if (it.isBrowser) 0 else 1', 'it.label.lowercase(Locale.ROOT)',
                      '"com.brave.browser"', '"com.android.chrome"', '"org.mozilla.firefox"',
                      '"com.kiwibrowser.browser"', '"com.opera.browser"', '"com.microsoft.emmx"'):
            self.assertIn(token, APP_SCOPE)
        for forbidden in ('ProxyRuntime', 'LocalProxy', 'VpnService', 'Socket(', 'startActivity', 'startService'):
            self.assertNotIn(forbidden, APP_SCOPE)
        build = (ROOT / 'build.sh').read_text()
        exclusions = build[build.index('    android_proxy=('):build.index('    filtered=()')]
        self.assertNotIn('AppScopeStore.kt', exclusions)
        self.assertIn('proxy_sources=(src/dev/t4xsuite/proxy/*.kt)', build)

    def test_phase3_switcher_picker_and_start_guard_require_consent_and_selected_scope(self):
        controls = UI[UI.index('    // Phase 2 capture-scope controls.'):UI.index('    private fun buildProxyPage()')]
        build = UI[UI.index('    private fun buildProxyControls()'):UI.index('    // Phase 2 capture-scope controls.')]
        self.assertLess(build.index('addView(buildCaptureModeControls()'), build.index('val state = liquid.row()'))
        for token in ('liquid.cardTextButton("In-App Browser")', 'liquid.cardTextButton("External Apps (VPN)")',
                      'setColor(0xFF131923.toInt())', 'setStroke(dp(1), 0xFF263040.toInt())',
                      'liquid.cardTextButton("Select Apps")', '"No target apps selected"',
                      'if (external) View.VISIBLE else View.GONE', 'liquid.workbenchField(',
                      'it.label.contains(query, ignoreCase = true)', 'it.packageName.contains(query, ignoreCase = true)',
                      '"Show system apps"', 'system.isChecked || !it.isSystem || it.isBrowser',
                      'LinearLayout.LayoutParams(dp(28), dp(28))', 'setImageDrawable(app.icon)',
                      'text(app.label,', 'text(app.packageName,', 'android.widget.CheckBox(this)',
                      'apps.filter { it.isBrowser }', 'liquid.cardTextButton(app.label)',
                      'setNegativeButton("Clear", null)', 'setPositiveButton("Done", null)',
                      'setBackgroundDrawable(round(0xFF0F141D.toInt(), 22))',
                      'appScope.selectedPackages = emptySet()', 'toolWorker.submit',
                      'if (!sessionAlive.get() || !dialog.isShowing) return@post',
                      'toolJobs.remove(dialog)?.cancel(true)', 'toolDialogs.add(dialog)'):
            self.assertIn(token, controls)
        toggle = controls[controls.index('    private fun toggleCapture()'):controls.index('    private fun startExternalCapture()')]
        start = controls[controls.index('    private fun startExternalCapture()'):controls.index('    private fun showTargetAppPicker()')]
        for token in ('toggleProxy()',):
            self.assertIn(token, toggle)
        for token in ('appScope.selectedPackages.isEmpty()', 'Select at least one app or browser first.',
                      'showTargetAppPicker()', 'VpnService.prepare(this)', 'VPN_CONSENT_REQUEST',
                      'if (prep != null) startActivityForResult(prep, VPN_CONSENT_REQUEST)',
                      'else startExternalVpn()', 'ProxyRuntime.startProxy(applicationContext, inspectionCa)',
                      'ProxyRuntime.startVpn(applicationContext)', 'catch (failure: Throwable)',
                      'failExternalStart(failure)'):
            self.assertIn(token, start)
        result = UI[UI.index('    override fun onActivityResult('):UI.index('        if (requestCode == 6201)')]
        self.assertIn('requestCode == VPN_CONSENT_REQUEST', result)
        self.assertIn('if (resultCode == RESULT_OK) startExternalVpn()', result)
        self.assertIn('ProxyRuntime.stopProxy(applicationContext)', result)
        self.assertIn('private const val VPN_CONSENT_REQUEST = 6301', UI)
        for token in ('ProxyRuntime.recordError(failure)', 'ProxyRuntime.lastError', 'startupError != null'):
            self.assertIn(token, UI)
        for forbidden in ('installWebProxy(', 'setTlsInspection(', 'loadUrl(', 'newCall(', 'startService('):
            self.assertNotIn(forbidden, controls)
        self.assertIn('ProxyRuntime.startVpn(applicationContext)', controls)
        self.assertIn('ProxyRuntime.startProxy(applicationContext, inspectionCa)', controls)
        self.assertIn('else if (appScope.captureMode == CaptureMode.EXTERNAL_VPN) "Start VPN & proxy" else "Start proxy"', UI)
        self.assertIn('{ toggleCapture() }', build)

    def test_ai_vector_and_history_repeater_trigger_placement(self):
        android = "{http://schemas.android.com/apk/res/android}"
        vector = ET.parse(ROOT / "res/drawable/ic_liquid_ai.xml").getroot()
        self.assertEqual(vector.tag, "vector")
        self.assertEqual(vector.get(android + "width"), "22dp")
        self.assertEqual(vector.get(android + "height"), "22dp")
        self.assertEqual(vector.get(android + "viewportWidth"), "24")
        self.assertEqual(vector.get(android + "viewportHeight"), "24")
        paths = vector.findall(".//path")
        self.assertTrue(paths)
        self.assertTrue(all(path.get(android + "fillColor") == "#FFFFFFFF" for path in paths))
        self.assertTrue(all(android + "strokeColor" not in path.attrib and android + "strokeWidth" not in path.attrib for path in paths))
        artwork = (ROOT / "res/drawable/ic_liquid_ai.xml").read_text()
        self.assertIn("CC BY 4.0", artwork)
        trigger = UI[UI.index("    private fun aiTrigger("):UI.index("    /** Snapshot-only adapters")]
        for token in ('ic_liquid_ai', '0xFFD6B56D', 'background = null', 'minimumWidth = dp(48)',
                      'minimumHeight = dp(48)', 'contentDescription = description'):
            self.assertIn(token, trigger)
        history = HISTORY[HISTORY.index("    private fun buildHistoryPage()"):HISTORY.index("    private data class HistoryFilter")] + HISTORY_HOST
        self.assertLess(history.index('header.addView(ai,'), history.index('header.addView(filter,'))
        self.assertIn('aiController?.open("history")', history)
        repeater = UI[UI.index("    private fun buildRepeaterPage()"):UI.index("    private fun updateRepeaterClearance(")]
        toolbar = UI[UI.index('    private fun rebuildRepeaterToolbar()'):UI.index('    private fun showRepeaterToolbarTools()')]
        self.assertIn('sessionRow.addView(repeaterTabScroll, LinearLayout.LayoutParams(0, CONTENT, 1f))', toolbar)
        self.assertIn('sessionRow.addView(repeaterAiButton, LinearLayout.LayoutParams(dp(48), dp(48)))', toolbar)
        self.assertIn('header.addView(sessionRow, layout())', toolbar)
        self.assertIn('aiController?.open("repeater")', repeater)

    def test_ai_send_vector_pins_fontawesome_geometry_and_license(self):
        android = '{http://schemas.android.com/apk/res/android}'
        file = ROOT / 'res/drawable/ic_liquid_send.xml'
        vector = ET.parse(file).getroot()
        for key, value in (('width', '20dp'), ('height', '20dp'),
                           ('viewportWidth', '24'), ('viewportHeight', '24')):
            self.assertEqual(vector.get(android + key), value)
        self.assertNotIn(android + 'tint', vector.attrib)
        group = vector.find('group')
        self.assertEqual(float(group.get(android + 'scaleX')), 24 / 512)
        self.assertEqual(float(group.get(android + 'scaleY')), 24 / 512)
        path = group.find('path')
        self.assertEqual(path.get(android + 'fillColor'), '#FFFFFFFF')
        self.assertEqual(len(vector.findall('.//path')), 1)
        for node in vector.iter():
            for key in ('strokeColor', 'strokeWidth', 'tint', 'translateX', 'translateY'):
                self.assertNotIn(android + key, node.attrib)
        for token in ('Font Awesome Free 6.7.2', 'fa-solid fa-paper-plane', 'Copyright 2024 Fonticons, Inc.',
                      '/6.7.2/svgs/solid/paper-plane.svg', 'CC BY 4.0', 'https://creativecommons.org/licenses/by/4.0/'):
            self.assertIn(token, file.read_text())
        self.assertIn('`res/drawable/ic_liquid_send.xml`', (ROOT / 'architecture.md').read_text())

    def test_ai_main_header_hud_and_mask_chip_visual_contract(self):
        header = AI_WINDOW[AI_WINDOW.index('    private fun buildHeader('):AI_WINDOW.index('    private fun resizeCard(')]
        for token in ('aiEmblem(activity, 36, 18)', '"AI Assistant", 15, FOREGROUND', 'selectorText(), 12, 0xFFC5D0DC',
                      'showModelPicker()', 'headerAction(activity, "+"', 'showChatMenu(it)', 'showSettings()', 'hideWindow()',
                      '"Context 0% · In 0 · Out 0", 11, MUTED', 'Typeface.MONOSPACE', 'dp(activity, 3)',
                      '0xFF1E242D', 'ClipDrawable', '"ic_liquid_lock"', 'dp(activity, 12)',
                      '"Mask Auth · ${if (on) "ON" else "OFF"}"', '0xFF13261C', '0xFF3D7A56',
                      '0xFF76C182', '0xFF2B1719', '0xFF7A3D42', '0xFFCC5652',
                      'config.copy(redactSecrets = !config.redactSecrets)', 'persistConfig(); styleMask()'):
            self.assertIn(token, header)
        actions = AI_WINDOW[AI_WINDOW.index('    private fun headerAction('):AI_WINDOW.index('    private fun smallAction(')]
        for token in ('dp(activity, 48)', 'dp(activity, 34)', '0xFF141922', '0xFF2D3542', 'contentDescription = description'):
            self.assertIn(token, actions)
        self.assertIn('shape = GradientDrawable.OVAL', AI_WINDOW)
        hud = AI_WINDOW[AI_WINDOW.index('    private fun updateHud('):AI_WINDOW.index('    private fun updateMentionSuggestions(')]
        for token in ('Context $percent% · In', 'percent >= 70', 'percent >= 90', 'else -> GOLD'):
            self.assertIn(token, hud)
        selector = AI_WINDOW[AI_WINDOW.index('    private fun selectorText('):AI_WINDOW.index('    private fun modelDisplayLabel(')]
        for token in ('Select model ▾', 'Add API Key ▾', '${modelDisplayLabel(model)} ▾'):
            self.assertIn(token, selector)

    def test_ai_empty_hero_context_cards_and_immediate_send_contract(self):
        render = AI_WINDOW[AI_WINDOW.index('    private fun renderMessages('):AI_WINDOW.index('    private fun buildAttachedContext(')]
        self.assertIn('target.removeAllViews()', render)
        self.assertIn('state.messages.isEmpty() && state.activeAssistant.isEmpty() && state.lastError.isBlank()', render)
        self.assertIn('target.gravity = if (empty) Gravity.CENTER else Gravity.TOP', render)
        self.assertIn('if (empty) buildEmptyState(activity, target)', render)
        hero = AI_WINDOW[AI_WINDOW.index('    private fun buildEmptyState('):AI_WINDOW.index('    private fun addBubble(')]
        for token in ('aiEmblem(activity, 52, 24, 1.25f)', 'Ask about this request', 'Ask about captured traffic', 'Ask AI Assistant',
                      'AI reads the attached Repeater request.', 'AI inspects filtered History exchanges without CONNECT noise.',
                      'Analyze captured HTTP traffic, Repeater requests, or paused flows.',
                      'Auth headers stay masked while Mask Auth is ON.', 'heading, 16, FOREGROUND', 'subtitle, 12, MUTED',
                      'Explain this request', 'Find vulnerabilities', 'Suggest payloads', 'Rewrite this request',
                      'Summarize traffic', 'Find auth & IDOR', 'Spot sensitive data', 'Audit API endpoints',
                      'prompts.chunked(2)', 'LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)',
                      'dp(activity, 8)', 'dp(activity, 12)', 'dp(activity, 14)', '0xFF141922', '0xFF2D3542',
                      'composer?.setText(prompt)', 'handleSend()', 'if (!state.streaming)'):
            self.assertIn(token, hero)

    def test_ai_attached_context_composer_and_session_lifecycle_contract(self):
        opened = AI_WINDOW[AI_WINDOW.index('    fun open('):AI_WINDOW.index('    fun handleBack(')]
        self.assertIn('setOf("repeater", "history", "proxy")', opened)
        self.assertNotIn('state.inputDraft =', opened)
        attached = AI_WINDOW[AI_WINDOW.index('    private fun buildAttachedContext('):AI_WINDOW.index('    private fun buildEmptyState(')]
        for token in ('0xFF1A1915', '16, 0xFF8F763C', 'Typeface.DEFAULT_BOLD', 'dp(activity, 48)',
                      'Remove attached AI context', 'state.activeContext = ""; renderMessages()'):
            self.assertIn(token, attached)
        for token in ('request attached', 'traffic index attached', 'paused flow attached',
                      'Ask AI about this request...', 'Ask AI about captured traffic...', 'Ask AI Assistant...',
                      '0xFF0B0F16.toInt(), 24, 0xFF232B38', 'dp(activity, 44)', '"ic_liquid_send"'):
            self.assertIn(token, AI_WINDOW)
        refresh = AI_WINDOW[AI_WINDOW.index('    private fun refreshComposerState('):AI_WINDOW.index('    private fun renderMessages(')]
        for token in ('Stop AI response', '0xFFCC5652', 'circle(activity, fill, fill)',
                      'GradientDrawable().apply { setColor(0xFFFFFFFF.toInt()) }', 'if (streaming) 12 else 18'):
            self.assertIn(token, refresh)
        suggestions = AI_WINDOW[AI_WINDOW.index('    private fun updateMentionSuggestions('):AI_WINDOW.index('    private fun showModelPicker(')]
        for token in ('lastIndexOf(\'@\')', 'input.setText(updated)', '"@history"', '"@repeater"', '"@proxy"'):
            self.assertIn(token, suggestions)
        hidden = AI_WINDOW[AI_WINDOW.index('    private fun hideWindow('):AI_WINDOW.index('    private fun buildWindow(')]
        self.assertNotIn('cancel()', hidden)
        self.assertNotIn('messages.clear()', hidden)
        menu = AI_WINDOW[AI_WINDOW.index('    private fun showChatMenu('):AI_WINDOW.index('    private fun showSettings(')]
        for token in ('addRow("New Session"', 'addRow("Clear Chat"', 'addRow("Compact Context"', 'if (state.streaming)', 'else action()'):
            self.assertIn(token, menu)

    def test_ai_attached_mentions_execute_production_prepend_logic(self):
        send = AI_WINDOW[AI_WINDOW.index('    private fun handleSend('):AI_WINDOW.index('    private fun appendStream(')]
        prepend = send[send.index('        val context = state.activeContext'):send.index('        state.messages +=')]
        self.assertNotIn('state.activeContext = ""', prepend)
        self.assertLess(send.index('prompt = "$context $prompt"'), send.index('state.messages += AiMessage'))

    def test_ai_assistant_bubble_label_is_ai_and_user_label_is_unchanged(self):
        bubble = AI_WINDOW[AI_WINDOW.index('    private fun addBubble('):AI_WINDOW.index('    private fun addMarkdown(')]
        self.assertIn('if (user) "YOU" else "Ai", 9, if (user) GOLD else MUTED', bubble)
        self.assertNotIn('"OBSIDIAN"', bubble)
        for token in ('Typeface.DEFAULT_BOLD', 'addMarkdown(activity, bubble, content, streaming = streaming)',
                      'if (user) 0xFF1B2430', 'else 0xFF111821', 'dp(activity, 28)', 'dp(activity, 18)'):
            self.assertIn(token, bubble)

    def test_ai_markdown_uses_one_prose_view_and_inline_spans(self):
        renderer = AI_WINDOW[AI_WINDOW.index('    private fun addMarkdown('):AI_WINDOW.index('    private fun updateHud(')]
        prose = renderer[renderer.index('    private fun addTextPart('):]
        self.assertIn('label(activity, markdownText(text), 13, FOREGROUND)', prose)
        self.assertEqual(prose.count('parent.addView('), 1)
        for token in ('SpannableStringBuilder()', 'headingPattern.matchEntire(line)',
                      'bulletPattern.replaceFirst(line, "• ")', 'StyleSpan(Typeface.BOLD)',
                      'StyleSpan(Typeface.ITALIC)', 'RelativeSizeSpan(1.16f)',
                      'TypefaceSpanCompat(Typeface.MONOSPACE)', 'ForegroundColorSpan(0xFFD6B56D.toInt())',
                      'BackgroundColorSpan(0xFF1A222D.toInt())', 'SPAN_EXCLUSIVE_EXCLUSIVE'):
            self.assertIn(token, prose)
        inline = prose[prose.index('    private fun appendInlineMarkdown('):]
        for forbidden in ('addView(', 'topMargin', 'bottomMargin', "append('\\n')", 'setPadding('):
            self.assertNotIn(forbidden, inline)
        self.assertIn('private const val FOREGROUND = 0xFFF2F4F7.toInt()', AI_WINDOW)
        self.assertNotIn('WebView', AI_WINDOW)

    def test_ai_fenced_code_keeps_original_card_copy_and_non_sending_draft(self):
        renderer = AI_WINDOW[AI_WINDOW.index('    private fun addMarkdown('):AI_WINDOW.index('    private fun addTextPart(')]
        self.assertIn('Regex("```([^\\\\n]*)\\\\n([\\\\s\\\\S]*?)```")', renderer)
        self.assertNotIn('match.groups[3]', renderer)
        for token in ('surface(activity, 0xFF080A0E.toInt(), 8, 0xFF232B38.toInt())',
                      'code.trimEnd()', 'Typeface.MONOSPACE', '"Copy"', 'newPlainText("AI code", code)',
                      'HTTP_REQUEST.containsMatchIn(code)', '"Send to Repeater"',
                      'bridge.draftToRepeater(code, secure)'):
            self.assertIn(token, renderer)
        self.assertNotIn('sendRepeaterRequest', renderer)

    def test_ai_user_bubble_context_projection_is_display_only_and_role_scoped(self):
        bubble = AI_WINDOW[AI_WINDOW.index('    private fun addBubble('):AI_WINDOW.index('    private fun addMarkdown(')]
        for token in ('if (user) {', 'val (prompt, attachments) = userBubbleDisplay(content)',
                      'addMarkdown(activity, bubble, prompt, renderTables = false)', 'attachments.joinToString("  ·  "), 10, MUTED',
                      'else addMarkdown(activity, bubble, content, streaming = streaming)', 'content.substring(0, contextStart)',
                      'AiContextBuilder.parseMentions(prompt)', '.distinct()', 'Context attached'):
            self.assertIn(token, bubble)
        self.assertNotIn('parseMentions(content)', bubble)
        self.assertNotIn('state.messages', bubble)
        self.assertNotIn('message.copy', bubble)
        client = (ROOT / 'src/dev/t4xsuite/ai/AiClient.kt').read_text()
        self.assertIn('message.copy(content = message.content + "\\n\\n[Selected T4xSuite context]\\n" + context)', client)

    def test_ai_session_popup_has_obsidian_card_four_actions_and_native_targets(self):
        menu = AI_WINDOW[AI_WINDOW.index('    private fun showChatMenu('):AI_WINDOW.index('    private fun showSettings(')]
        for token in ('PopupWindow(menuCard', 'surface(activity, 0xFF0F141D.toInt(), 12, 0xFF232B38.toInt())',
                      'clipToOutline = true', 'elevation = dp(activity, 10).toFloat()',
                      '"Session", 12, 0xFFC5D0DC', 'setBackgroundColor(0xFF141922.toInt())',
                      'setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))',
                      'minimumHeight = dp(activity, 48)', '0xFF1F2633',
                      'setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 8))',
                      'addRow("Chat", if (state.visible) GOLD else FOREGROUND, active = state.visible)',
                      'addRow("New Session", FOREGROUND, dot = true)', 'circle(activity, GOLD, GOLD)',
                      'addRow("Compact Context", 0xFFC5D0DC.toInt())', 'addRow("Clear Chat", 0xFFCC5652.toInt())',
                      'isSelected = active', 'current chat view', 'RippleDrawable', 'Gravity.END'):
            self.assertIn(token, menu)
        self.assertNotIn('AlertDialog', menu)
        self.assertNotIn('.setItems(', menu)
        self.assertLess(menu.index('addRow("Chat"'), menu.index('addRow("New Session"'))
        self.assertLess(menu.index('addRow("Compact Context"'), menu.index('addRow("Clear Chat"'))

    def test_ai_session_popup_lifecycle_and_existing_session_semantics(self):
        menu = AI_WINDOW[AI_WINDOW.index('    private fun showChatMenu('):AI_WINDOW.index('    private fun showSettings(')]
        for token in ('detached || !state.visible || activity.isFinishing || activity.isDestroyed || !anchor.isAttachedToWindow',
                      'sessionMenuPopup?.dismiss()', 'isOutsideTouchable = true',
                      'setOnDismissListener { if (sessionMenuPopup === this) sessionMenuPopup = null }',
                      'setOnClickListener { sessionMenuPopup?.dismiss(); onSelect() }',
                      'sessionMenuPopup = popup', 'popup.showAsDropDown(anchor', 'WindowManager.BadTokenException'):
            self.assertIn(token, menu)
        for start, end in (('    private fun hideWindow(', '    private fun buildWindow('),
                           ('    private fun rebuildWindow(', '    private fun loadConfig(')):
            self.assertIn('sessionMenuPopup?.dismiss()', AI_WINDOW[AI_WINDOW.index(start):AI_WINDOW.index(end)])
        detach = AI_WINDOW[AI_WINDOW.index('    fun detachUi('):AI_WINDOW.index('    private fun showWindow(')]
        self.assertIn('sessionMenuPopup?.let { runCatching { it.dismiss() } }', detach)
        self.assertIn('sessionMenuPopup = null', detach)
        self.assertIn('if (state.streaming)', menu)
        self.assertEqual(menu.count('changeSession {'), 3)
        new = menu[menu.index('addRow("New Session"'):menu.index('addRow("Compact Context"')]
        clear = menu[menu.index('addRow("Clear Chat"'):menu.index('val popup =')]
        for action in (new, clear):
            for token in ('state.messages.clear()', 'state.usage = AiUsage()', 'state.activeAssistant = ""',
                          'state.lastError = ""', 'state.status = ""', 'renderMessages()'):
                self.assertIn(token, action)
        self.assertIn('state.activeContext = ""; state.inputDraft = ""; composer?.setText("")', new)
        self.assertNotIn('state.activeContext =', clear)
        self.assertNotIn('composer?.setText', clear)
        self.assertIn('AiContextBuilder.compactHistory(state.messages.toList(), 20, 60_000)', menu)

    def test_ai_markdown_tables_are_native_selectable_obsidian_scroll_cards(self):
        table = AI_WINDOW[AI_WINDOW.index('    private fun addTablePart('):AI_WINDOW.index('    private fun addTextPart(')]
        for token in ('TableLayout(activity)', 'TableRow(activity)', 'HorizontalScrollView(activity)',
                      'surface(activity, 0xFF080A0E.toInt(), 10, 0xFF232B38.toInt())', 'clipToOutline = true',
                      'rowIndex == 0', '0xFF141922', '0xFF080A0E', '0xFF0C1018', '0xFF232B38', '0xFF1F2633',
                      'appendInlineMarkdown(this, value)', 'styled, 12, if (header) GOLD else FOREGROUND',
                      'if (header) typeface = Typeface.DEFAULT_BOLD', 'setTextIsSelectable(true)',
                      'if (header) 7 else 6', 'setPadding(dp(activity, 10), vertical, dp(activity, 10), vertical)',
                      'InsetDrawable', 'dp(activity, 1)', 'rows.maxOf { it.size }', 'cells.getOrElse(column) { "" }',
                      'maxWidth = dp(activity, 320)', 'isFillViewport = true', 'addView(table,',
                      'tableCard.addView(scroll', 'topMargin = dp(activity, 8); bottomMargin = dp(activity, 8)'):
            self.assertIn(token, table)
        self.assertNotIn('WebView', AI_WINDOW)
        self.assertNotIn('maxLines', table)

    def test_ai_markdown_table_detection_is_assistant_only_and_stream_completion_gated(self):
        parser = AI_WINDOW[AI_WINDOW.index('    private data class MarkdownTable'):AI_WINDOW.index('    private fun addTablePart(')]
        self.assertIn(r'^\s*\|?\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)+\|?\s*$', parser)
        for token in ('if (streaming) lines.size - 1 else lines.size', 'index + 2 < completeLines',
                      "'|' in lines[index]", 'separator.matches(lines[index + 1])', 'end > index + 2',
                      'fenced = !fenced', 'if (!fenced', 'startsWith("```")',
                      'addTextPart(activity, parent,', 'addTablePart(activity, parent, table.rows)'):
            self.assertIn(token, parser)
        markdown = AI_WINDOW[AI_WINDOW.index('    private fun addMarkdown('):AI_WINDOW.index('    private data class MarkdownTable')]
        self.assertIn('if (renderTables) addTableText(activity, parent, text, partial)', markdown)
        self.assertIn('else addTextPart(activity, parent, text)', markdown)
        self.assertIn('addProse(content.substring(offset), streaming)', markdown)
        self.assertNotIn('addTableText(activity, parent, code', markdown)
        self.assertIn('addBubble(activity, target, "assistant", partial, streaming = state.streaming)', AI_WINDOW)
        self.assertIn('addMarkdown(activity, bubble, prompt, renderTables = false)', AI_WINDOW)
        self.assertIn('STREAM_INTERVAL_MS = 70L', AI_WINDOW)

    def test_ai_profile_model_picker_obsidian_card_and_selection_contract(self):
        picker = AI_WINDOW[AI_WINDOW.index('    private fun showModelPicker('):AI_WINDOW.index('    private fun showChatMenu(')]
        for token in ('surface(activity, 0xFF0F141D.toInt(), 12, 0xFF232B38.toInt())',
                      'clipToOutline = true', 'elevation = dp(activity, 10).toFloat()',
                      '"AI Profile · Model", 12, 0xFFC5D0DC', 'Typeface.DEFAULT_BOLD', '0xFF141922',
                      'setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))',
                      'minimumHeight = dp(activity, 48)',
                      'setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 8))',
                      'if (active) GOLD else 0xFF4B5565', 'dp(activity, 8), dp(activity, 8)',
                      'title, 13, if (active) GOLD else 0xFFF2F4F7', '0xFF1F2633',
                      'config.activeSelection == AiSelection(profile.id, model.id)',
                      '${profile.name} · ${modelDisplayLabel(model)}',
                      'config.copy(activeSelection = AiSelection(profile.id, model.id))',
                      'persistConfig(); rebuildWindow(); updateHud()',
                      '"Add API Key / Profile", 13, 0xFFF2F4F7', 'editProfile(null)',
                      'dialog.setView(pickerCard, 0, 0, 0, 0)', 'screenHeightDp * .45f',
                      'View.MeasureSpec.AT_MOST', 'dp(activity, 420)'):
            self.assertIn(token, picker)
        self.assertNotIn('.setItems(', picker)
        self.assertIn('private const val GOLD = 0xFFD6B56D.toInt()', AI_WINDOW)
        surface = AI_WINDOW[AI_WINDOW.index('    private fun surface('):AI_WINDOW.index('    private fun String.indexOfFirstFrom(')]
        self.assertIn('setStroke(dp(activity, 1), stroke)', surface)

    def test_ai_profile_model_picker_dismissal_clears_lifecycle_reference(self):
        picker = AI_WINDOW[AI_WINDOW.index('    private fun showModelPicker('):AI_WINDOW.index('    private fun showChatMenu(')]
        for token in ('detached || !state.visible || activity.isFinishing || activity.isDestroyed',
                      'modelPickerDialog?.dismiss()', 'setOnClickListener { modelPickerDialog?.dismiss(); onSelect() }',
                      'setOnClickListener { modelPickerDialog?.dismiss(); editProfile(null) }',
                      'dialog.setCanceledOnTouchOutside(true)', 'modelPickerDialog = dialog', 'showDialog(dialog)'):
            self.assertIn(token, picker)
        for start, end in (('    private fun hideWindow(', '    private fun buildWindow('),
                           ('    private fun rebuildWindow(', '    private fun loadConfig(')):
            self.assertIn('modelPickerDialog?.dismiss()', AI_WINDOW[AI_WINDOW.index(start):AI_WINDOW.index(end)])
        detach = AI_WINDOW[AI_WINDOW.index('    fun detachUi('):AI_WINDOW.index('    private fun showWindow(')]
        self.assertIn('modelPickerDialog?.let { runCatching { it.dismiss() } }', detach)
        self.assertIn('modelPickerDialog = null', detach)
        show = AI_WINDOW[AI_WINDOW.index('    private fun showDialog('):AI_WINDOW.index('    private fun setStatus(')]
        self.assertIn('dialog.setOnDismissListener', show)
        self.assertIn('dialogs.remove(dialog)', show)
        self.assertIn('if (modelPickerDialog === dialog) modelPickerDialog = null', show)

    def test_ai_manual_mention_highlighter_owns_only_its_spans_and_preserves_input(self):
        highlighter = AI_WINDOW[AI_WINDOW.index('            var isUpdatingMentionSpans'):AI_WINDOW.index('        composer = input')]
        for token in ('val mentionSpans = mutableListOf<Any>()', 'if (isUpdatingMentionSpans) return',
                      'isUpdatingMentionSpans = true', 'finally {', 'isUpdatingMentionSpans = false',
                      'mentionSpans.forEach { editable.removeSpan(it) }', 'mentionSpans.clear()',
                      'ForegroundColorSpan(0xFFD6B56D.toInt())', 'StyleSpan(Typeface.BOLD)',
                      'mentionSpans += span', 'editable.setSpan(span, match.range.first, match.range.last + 1,',
                      'android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE', 'addTextChangedListener(object : TextWatcher',
                      's?.let { highlightMentions(it) }', 'highlightMentions(text)',
                      'updateMentionSuggestions()', 'updateHud()'):
            self.assertIn(token, highlighter)
        for forbidden in ('getSpans', 'clearSpans', 'setText(', 'setSelection(', '.replace(', '.delete(', '.insert('):
            self.assertNotIn(forbidden, highlighter)
        self.assertEqual(highlighter.count('removeSpan('), 1)

    def test_ai_manual_mention_pattern_accepts_complete_tokens_not_invalid_prefixes(self):
        # Exercise the production regex; this is not an Android span/IME rendering test.
        pattern = re.search(r'val mentionPattern = Regex\("""(.*?)"""\)', AI_WINDOW).group(1)
        for token in ('@history', '@history#0', '@history#12345', '@repeater', '@proxy',
                      '@HISTORY#42', *(f'@repeater#{i}' for i in range(1, 9))):
            for prefix in ('', ' ', '\n', '\t', 'Explain '):
                self.assertEqual(re.findall(pattern, prefix + token + ' please'), [token])
            self.assertEqual(re.findall(pattern, token + ', next'), [token])
        for token in ('mail@history', '(@proxy', '@history#', '@history#abc', '@history#12x',
                      '@repeater#0', '@repeater#9', '@repeater#10', '@repeater#1x',
                      '@proxy#1', '@proxying', '@historyExtra', '@@history', '@history.foo', '@history-id'):
            self.assertEqual(re.findall(pattern, token), [], token)
        self.assertEqual(re.findall(pattern, '@history#42 and @repeater#8\n@proxy'),
                         ['@history#42', '@repeater#8', '@proxy'])

    def test_ai_window_modal_insets_stream_privacy_and_safe_draft_contracts(self):
        for token in ('width * .90f', 'height * .85f', 'WindowInsets.Type.ime()',
                      'STREAM_INTERVAL_MS = 70L', 't4xsuite-ai-worker', 'MAX_MESSAGES = 50',
                      'Mask Auth', 'redactSecrets = flags.redactSecrets', 'AiVault(activity.applicationContext)',
                      'AiContextBuilder.parseMentions', 'showSettings', 'Compact Context',
                      'Send to Repeater', 'bridge.draftToRepeater(code, secure)', 'detachUi()',
                      'Profile Name', 'Model IDs (comma or newline separated)', 'Fetch Models',
                      'fetchModels(proto, enteredBaseUrl, enteredKey, allowHttp)',
                      'showFetchedPicker(specs)', 'modelPickerDialog?.let', 'Detected:'):
            self.assertIn(token, AI_WINDOW)
        self.assertNotIn('WebView', AI_WINDOW)
        for hint in (
            'Uses /v1/responses by default (with /chat/completions fallback)',
            'Uses /v1/chat/completions (auto-switches to /responses if required)',
            'Uses /v1/messages with prompt caching',
        ):
            self.assertIn(hint, AI_WINDOW)
        self.assertIn('label(activity, "", 11, 0xFF8E9BAE.toInt())', AI_WINDOW)
        error_branch = AI_WINDOW[AI_WINDOW.index('                } catch (error: Throwable) {'):AI_WINDOW.index('                } finally {', AI_WINDOW.index('                } catch (error: Throwable) {'))]
        self.assertIn('state.lastError = "Error: $safe"', error_branch)
        self.assertNotIn('state.messages += AiMessage(System.currentTimeMillis(), "assistant", "Error:', error_branch)
        self.assertIn('state.lastError.takeIf { it.isNotBlank() }?.let { addBubble(activity, target, "assistant", it) }', AI_WINDOW)
        self.assertIn('redactSecrets: Boolean = true', AI_VAULT)
        self.assertIn('getInstance("AndroidKeyStore")', AI_VAULT)
        self.assertIn('RetainedActivityState(workbench, aiSessionState, aiBridge)', UI[UI.index('override fun onRetainNonConfigurationInstance()'):UI.index('override fun onConfigurationChanged(')])
        self.assertIn('aiController?.detachUi()', UI[UI.index('override fun onDestroy()'):UI.index('override fun changed()')])
        history_bridge = UI[UI.index('private class AiActivityBridge'):UI.index('private fun historyHost(row: ProxyExchange)')]
        for method_name in ('listHistoryIndex', 'searchHistory', 'readHistoryExchange'):
            method = history_bridge[history_bridge.index('override fun ' + method_name):]
            if method_name != 'readHistoryExchange':
                method = method[:method.index('\n        override fun ')]
            self.assertIn('row.method.equals("CONNECT", true)', method)
        self.assertIn('AiContextBuilder.isJunkHistoryEntry', history_bridge)
        draft = UI[UI.index('internal fun aiDraftRequest('):UI.index('private class AiActivityBridge')]
        self.assertIn('addRepeaterTab()', draft)
        self.assertIn('target.raw = rawRequest', draft)
        self.assertNotIn('sendRepeaterRequest()', draft)
        self.assertIn('Drafted to Repeater Tab', draft)
        build = (ROOT / 'build.sh').read_text()
        self.assertIn('AiWindowController.kt', build[build.index('ai_sources='):build.index('kotlinc -classpath')])

    def test_android15_service_startup_and_vpn_errors_are_reported(self):
        self.assertIn('Intent(app, T4xVpnService::class.java).setAction(T4xVpnService.ACTION_START)', RUNTIME)
        self.assertIn('app.startService(intent)', RUNTIME)
        self.assertIn('ProxyRuntime.lastError', UI)
        self.assertIn('internal fun recordError(failure: Throwable)', RUNTIME)
        self.assertIn('lastError = failure.message?.takeIf { it.isNotBlank() } ?: failure.toString()', RUNTIME)
        self.assertIn('    fun notifyChanged()', RUNTIME)
        self.assertIn('startForegroundNow()', SERVICE)
        self.assertIn('startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)', SERVICE)
        self.assertIn('catch (failure: Throwable)', SERVICE)
        self.assertIn('ProxyRuntime.recordError(failure)', SERVICE)
        self.assertIn('const val ACTION_START = "dev.t4xsuite.proxy.action.START_VPN"', (ROOT / 'src/dev/t4xsuite/proxy/T4xVpnService.kt').read_text())
        vpn_service = (ROOT / 'src/dev/t4xsuite/proxy/T4xVpnService.kt').read_text()
        self.assertIn('catch (_: android.content.pm.PackageManager.NameNotFoundException)', vpn_service)
        self.assertIn('builder.establish() ?: throw java.io.IOException("VPN permission or interface unavailable")', vpn_service)
        self.assertIn('ProxyRuntime.attachVpnService(this)', vpn_service)
        self.assertIn('ProxyRuntime.notifyChanged()', vpn_service)
        self.assertIn('internal fun attachVpnService', RUNTIME)
        self.assertIn('isVpnRunning = true', RUNTIME)
        self.assertIn('ProxyRuntime.vpnStartFailed(failure)', vpn_service)
        self.assertIn('private const val VPN_STATUS = "IPv4/IPv6 TCP/UDP capture is active"', SERVICE)
        self.assertIn('"$VPN_STATUS$counters"', SERVICE)

    def test_shared_silent_notification_card_is_single_id_and_channel(self):
        vpn_service = (ROOT / 'src/dev/t4xsuite/proxy/T4xVpnService.kt').read_text()
        for token in ('internal object T4xNotification', 'const val ID = 0x5458',
                      'private const val CHANNEL_ID = "t4xsuite_proxy"',
                      'NotificationManager.IMPORTANCE_LOW', 'setSound(null, null)',
                      'enableVibration(false)', 'Notification.BigTextStyle()', 'setOnlyAlertOnce(true)',
                      'STOP_FOREGROUND_DETACH', 'STOP_FOREGROUND_REMOVE',
                      'PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE',
                      'ACTION_STOP_PROXY', '127.0.0.1:${snapshot.proxyPort}', 'snapshot.proxyPort'):
            self.assertIn(token, SERVICE)
        for token in ('T4xNotification.ensureChannel(this)', 'T4xNotification.build(this)',
                      'const val NOTIFICATION_ID = T4xNotification.ID',
                      'T4xNotification.setVpnForeground(true)'):
            self.assertIn(token, vpn_service)
        for gone in ('createNotificationChannel()', 't4xsuite_vpn', '0x5459'):
            self.assertNotIn(gone, vpn_service)
        self.assertNotIn('127.0.0.1:0', SERVICE + vpn_service)

    def test_vpn_unbound_socket_protection_and_connect_diagnostics_are_safe(self):
        vpn_service = (ROOT / 'src/dev/t4xsuite/proxy/T4xVpnService.kt').read_text()
        protect = vpn_service[vpn_service.index('    override fun protect(socket: java.net.Socket)'):
                              vpn_service.index('    @Synchronized\n    private fun startTunnel()')]
        self.assertIn('socket.channel == null && !socket.isBound && !socket.isConnected && !socket.isClosed', protect)
        self.assertLess(protect.index('socket.bind(java.net.InetSocketAddress(0))'), protect.index('super.protect(socket)'))
        self.assertIn('android.util.Log.w("T4xVpn", "protect(Socket) failed channel=${socket.channel != null} bound=${socket.isBound}")', protect)

        bridge = (ROOT / 'src/dev/t4xsuite/proxy/TransparentProxyBridge.kt').read_text()
        diagnostic = bridge[bridge.index('    private fun diagnostic('):bridge.index('    companion object {', bridge.index('    private fun diagnostic('))]
        for token in ('outcome=non_200 status=${failure.status}', 'outcome=upstream_eof',
                      'outcome=socket_io', '?: "invalid"', '[0-9]{3}',
                      'phase=$phase destinationPort=$destinationPort connected=$connected inputFinished=$inputFinished exception=${failure.javaClass.simpleName}'):
            self.assertIn(token, diagnostic + bridge)
        for secret in ('failure.message', 'failure.toString', 'destinationAddress', 'proxyHeader', 'hostname', 'payload'):
            self.assertNotIn(secret, diagnostic)
        capture_tests = (ROOT / 'tests/VpnCaptureTests.kt').read_text()
        self.assertIn('CONNECT diagnostics distinguish rejection status, clean EOF, and socket IO', capture_tests)
        self.assertIn('socket.bind(java.net.InetSocketAddress(0))', capture_tests)
        self.assertIn('check("status=502" in detail)', capture_tests)
        self.assertIn('check("status=503" in detail)', capture_tests)

    def test_vpn_dns_nio_backpressure_fin_and_shutdown_contracts(self):
        engine = (ROOT / 'src/dev/t4xsuite/proxy/TunPacketEngine.kt').read_text()
        bridge = (ROOT / 'src/dev/t4xsuite/proxy/TransparentProxyBridge.kt').read_text()
        service = (ROOT / 'src/dev/t4xsuite/proxy/T4xVpnService.kt').read_text()
        for token in ('ConcurrentHashMap<String, String>()', 'domainToFake.size >= 4096',
                      '0xc612000aL', '0xc613fffeL', 'tuple.destinationPort == 53',
                      'fakeDns.answer(payload)', 'tuple.destinationPort == 443',
                      'transportChecksum(tuple.destination, tuple.source, PROTOCOL_UDP, udp)',
                      'dohCanary -> 3', 'tuple.destinationPort == 853 && flags and SYN != 0',
                      'sendSynReset(tuple, sequence)'):
            self.assertIn(token, engine)
        self.assertLess(engine.index('emitAck(flow)\n            deliveries.forEach'),
                        engine.index('listener.tcpData(flow.id, data)'))
        for token in ('class VpnNioEventLoop(', 'Selector.open()', 'selector.select(1000L)',
                      '"t4xsuite-vpn-nio"', 'isDaemon = true', 'SelectionKey.OP_CONNECT',
                      'SelectionKey.OP_WRITE', 'SelectionKey.OP_READ', 'channel?.finishConnect()',
                      'MAX_INITIAL_BYTES = 16 * 1024', 'MAX_BUFFERED_BYTES = 256 * 1024',
                      'resolveFakeIp(destinationAddress)', 'ClientHelloSni.inspect(bytes)',
                      'callbacks.readAllowance()', 'callbacks.clientBytesWritten(write.clientBytes)',
                      'upstream.shutdownOutput()', 'if (count == -1)', 'callbacks.serverEof()',
                      'http://$host:$destinationPort',
                      '45_000L', 'tcp.size >= 256'):
            self.assertIn(token, bridge)
        for forbidden in ('ThreadPoolExecutor', 'SynchronousQueue', 'LinkedBlockingQueue',
                          'getInputStream()', 'getOutputStream()', 'Thread.sleep'):
            self.assertNotIn(forbidden, bridge)
        self.assertEqual(bridge.count('Thread({'), 1)
        self.assertLess(bridge.index('resolveFakeIp(destinationAddress)'), bridge.index('ClientHelloSni.inspect(bytes)'))
        self.assertLess(bridge.index('protectSocket(socketChannel.socket())'), bridge.index('socketChannel.connect(remote)'))
        self.assertLess(bridge.index('protectDatagram(channel.socket())'), bridge.index('channel.connect(InetSocketAddress'))
        for token in ('MAX_TCP_FLOWS = 256', 'MAX_TCP_PAYLOAD = 1400', 'TCP_IDLE_MS = 120_000L',
                      'FIN_WAIT_MS = 10_000L', 'UDP_IDLE_MS = 45_000L', 'fun tcpReadAllowance(',
                      'fun tcpBytesWritten(', 'listener.tcpWindowChanged(flow.id)',
                      'TcpSegment(flow.sendNext, FIN or ACK', 'flow.advertisedWindow = receiveWindow(flow)'):
            self.assertIn(token, engine)
        self.assertEqual(engine.count('reset(flow)'), 2)  # Idle/retry failures abort; they are not EOF.
        self.assertIn('tcpById[flowId]?.let(::reset)', engine)
        for token in ('setBlocking(true)', 'if (count < 0) break',
                      'if (count == 0) { Thread.sleep(5L); continue }',
                      'maintenance = { packetEngine?.tick(); Unit }', 'eventLoop.udpPacket(',
                      '@Volatile var activeInstance: T4xVpnService? = null'):
            self.assertIn(token, service)
        for forbidden in ('Executors', 'bridgeWorkers', 'startUdpReader', 't4xsuite-udp-reader',
                          't4xsuite-vpn-maintenance', 'DatagramChannel.open()', 'Selector.open()'):
            self.assertNotIn(forbidden, service)
        self.assertEqual(service.count('Thread({'), 1)  # Blocking Android TUN reader only.
        self.assertIn('.addAddress(VPN_IPV4, 30)', service)
        self.assertIn('.addRoute("0.0.0.0", 0)', service)
        self.assertIn('.addDnsServer(VPN_DNS)', service)
        self.assertIn('private const val VPN_IPV4 = "10.215.173.1"', service)
        self.assertIn('private const val VPN_DNS = "10.215.173.2"', service)
        self.assertIn('builder.setUnderlyingNetworks(null)', service)
        self.assertNotIn('builder.setUnderlyingNetworks(arrayOf(underlying))', service)
        for callback in ('override fun onAvailable(network: Network)', 'override fun onLost(network: Network)'):
            self.assertIn(callback + ' { if (active) setUnderlyingNetworks(null) }', service)
        self.assertIn('.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)', service)
        self.assertIn('unregisterNetworkCallback(callback)', service)
        self.assertIn('.addRoute("::", 0)', service)
        self.assertIn('.addAddress("fd00:7434:78::1", 128)', service)
        self.assertEqual(service.count('.addDnsServer('), 1)
        shutdown = service[service.index('    @Synchronized\n    fun shutdownVpn()'):service.index('    override fun onBind')]
        for token in ('ProxyRuntime.isVpnRunning = false', 'ProxyRuntime.socketProtector = null',
                      'packetEngine?.close()', 'bridges.clear()', 'nioLoop?.close()',
                      'tunInterface?.close()', 'tunInterface = null', 'stopSelf()'):
            self.assertIn(token, shutdown)
        self.assertLess(shutdown.index('tunInterface?.close()'), shutdown.index('stopSelf()'))
        stop = RUNTIME[RUNTIME.index('    fun stopVpn(context: Context)'):RUNTIME.index('    private val proxy:')]
        for token in ('T4xVpnService.activeInstance?.shutdownVpn()', 'T4xVpnService.ACTION_STOP',
                      'app.startService(stop)', 'app.stopService(stop)', 'notifyChanged()'):
            self.assertIn(token, stop)
        stop_proxy = RUNTIME[RUNTIME.index('    fun stopProxy(context: Context)'):RUNTIME.index('    fun stopVpn(context: Context)')]
        self.assertIn('stopVpn(context)', stop_proxy)
        toggle = UI[UI.index('    private fun toggleProxy()'):UI.index('    private fun requestNotificationPermissionIfNeeded()')]
        for token in ('proxy.running || proxy.vpnRunning || proxy.vpnStarting',
                      'ProxyRuntime.stopProxy(applicationContext)', 'clearWebProxy()', 'render()'):
            self.assertIn(token, toggle)

    def test_vpn_quic_rejection_emits_icmp_without_udp_flow(self):
        engine = (ROOT / 'src/dev/t4xsuite/proxy/TunPacketEngine.kt').read_text()
        udp = engine[engine.index('    private fun processUdp('):engine.index('    private fun acknowledge(')]
        self.assertIn('''if (tuple.destinationPort == 443) {
            emitIcmpPortUnreachable(packet, ip)
            return''', udp)
        self.assertLess(udp.index('emitIcmpPortUnreachable(packet, ip)'), udp.index('udpById.size'))
        self.assertLess(udp.index('emitIcmpPortUnreachable(packet, ip)'), udp.index('listener.udpPacket'))

        icmp = engine[engine.index('    private fun emitIcmpPortUnreachable('):engine.index('    private fun parseIp(')]
        for token in ('ByteArray(8 + ip.headerLength + 8)',
                      'icmp[0] = ICMP_DESTINATION_UNREACHABLE.toByte()',
                      'icmp[1] = ICMP_PORT_UNREACHABLE.toByte()',
                      'original.copyInto(icmp, 8, ip.offset, ip.offset + ip.headerLength + 8)',
                      'put16(icmp, 2, checksum(icmp, 0, icmp.size))',
                      'emitIp(ip.destination, ip.source, PROTOCOL_ICMP, icmp)'):
            self.assertIn(token, icmp)
        emit_ip = engine[engine.index('    private fun emitIp('):engine.index('    private fun emitIcmpPortUnreachable(')]
        self.assertIn('put16(packet, 10, checksum(packet, 0, 20))', emit_ip)
        for token in ('private const val PROTOCOL_ICMP = 1',
                      'private const val ICMP_DESTINATION_UNREACHABLE = 3',
                      'private const val ICMP_PORT_UNREACHABLE = 3'):
            self.assertIn(token, engine)
        capture_tests = (ROOT / 'tests/VpnCaptureTests.kt').read_text()
        self.assertIn('UDP/443 returns RFC 792 ICMP port unreachable', capture_tests)
        for token in ('validChecksum(reply.copyOfRange(0, 20))',
                      'validChecksum(reply.copyOfRange(20, reply.size))',
                      'original.copyOfRange(0, originalHeaderLength + 8)',
                      'endpoint.udpCalls == 0'):
            self.assertIn(token, capture_tests)

    def test_connect_relay_rearms_writes_and_preserves_sequence_space(self):
        bridge = (ROOT / 'src/dev/t4xsuite/proxy/TransparentProxyBridge.kt').read_text()
        relay = bridge[bridge.index('    private fun enterRelay('):bridge.index('    private fun deliverPending(')]
        for token in ('phase = Phase.RELAY', 'pendingServer = prefetched.slice()',
                      'prefetched.position(prefetched.limit())', 'enqueueClientBytes(takeClientBytes())',
                      'callbacks.connected()', 'writeReady()', 'deliverPending()'):
            self.assertIn(token, relay)
        self.assertLess(relay.index('interests()'), relay.index('writeReady()'))
        self.assertGreater(relay.rindex('interests()'), relay.index('writeReady()'))
        self.assertIn('if (count == 0) return', bridge)
        self.assertEqual(bridge.count('callbacks.serverEof()'), 1)
        eof = bridge[bridge.index('if (count == -1)'):bridge.index('} else if (count > 0)')]
        self.assertIn('callbacks.serverEof()', eof)
        self.assertIn('selector.wakeup()', bridge)
        self.assertIn('clientFin && outbound.isEmpty() && tunnelReady && !outputFinished', bridge)
        engine = (ROOT / 'src/dev/t4xsuite/proxy/TunPacketEngine.kt').read_text()
        self.assertIn('flow.sendNext += synAck.sequenceLength', engine)
        self.assertIn('flow.sendNext += count', engine)
        self.assertIn('flow.finSent || flow.pending.isNotEmpty()', engine)
        self.assertIn('emitTcp(flow, flow.sendNext, ACK, ByteArray(0))', engine)
        service = (ROOT / 'src/dev/t4xsuite/proxy/T4xVpnService.kt').read_text()
        self.assertEqual(service.count('packetEngine?.finishTcp(flowId)'), 1)
        self.assertIn('override fun serverEof() { packetEngine?.finishTcp(flowId) }', service)
        enqueue = service[service.index('            override fun tcpData('):service.index('            override fun tcpHalfClosed(')]
        self.assertIn('packetEngine?.failTcp(flowId)', enqueue)
        self.assertNotIn('finishTcp', enqueue)

    def test_vpn_android15_eof_scaling_reassembly_and_recovery_hardening(self):
        engine = (ROOT / 'src/dev/t4xsuite/proxy/TunPacketEngine.kt').read_text()
        bridge = (ROOT / 'src/dev/t4xsuite/proxy/TransparentProxyBridge.kt').read_text()
        service = (ROOT / 'src/dev/t4xsuite/proxy/T4xVpnService.kt').read_text()
        fake_dns = engine[engine.index('class FakeIpDns {'):engine.index('/** Small IPv4')]
        error = bridge[bridge.index('    override fun error(failure: Exception) {\n        if (disposed)'):bridge.index('    private fun completePeerClose(')]
        self.assertLess(error.index('if (inputFinished)'), error.index('callbacks.failed()'))
        writes = bridge[bridge.index('    private fun writeReady('):bridge.index('    private fun readReady(')]
        for token in ('catch (failure: IOException)', 'if (!inputFinished) throw failure', 'completePeerClose()'):
            self.assertIn(token, writes)
        self.assertIn('runCatching { socketChannel.socket().tcpNoDelay = true }', bridge)
        diagnostic = bridge[bridge.index('    private fun diagnostic('):bridge.index('    companion object {', bridge.index('    private fun diagnostic('))]
        self.assertIn('onFailureDiagnostic: ((String) -> Unit)? = null', bridge)
        self.assertIn('phase=$phase destinationPort=$destinationPort connected=$connected inputFinished=$inputFinished exception=${failure.javaClass.simpleName}', diagnostic)
        for secret in ('failure.message', 'failure.toString', 'destinationAddress', 'payload', 'hostname'):
            self.assertNotIn(secret, diagnostic)
        self.assertIn('onFailureDiagnostic = { detail -> android.util.Log.w("T4xVpn", detail) }', service)
        reset = engine[engine.index('    private fun reset('):engine.index('    private fun removeTcp(')]
        self.assertLess(reset.index('if (flow.serverFinished)'), reset.index('RST or ACK'))
        for token in ('kind == 3 && size == 3', 'flow.windowScalingEnabled = true', 'flow.localWindowScale = 2',
                      '.coerceIn(0, 14)', 'window.toLong() shl flow.peerWindowScale', 'rawWin ushr flow.localWindowScale',
                      'MAX_PEER_WINDOW = 2 * 1024 * 1024', 'MAX_OOO_SEGMENTS = 16', 'MAX_OOO_BYTES = 32 * 1024',
                      'trimReceived(', 'drainOutOfOrder(', 'flow.dupAckCount == 3', 'oldest.sentAt = now()',
                      'flow.lastProbeAt = atMillis', 'emitTcp(flow, flow.sendUna - 1, ACK, ByteArray(0))'):
            self.assertIn(token, engine)
        finish = engine[engine.index('    fun finishTcp('):engine.index('    fun failTcp(')]
        self.assertNotIn('flow.closingAt =', finish)
        fin = engine[engine.index('    private fun sendFin('):engine.index('    private fun emitAck(')]
        self.assertLess(fin.index('flow.finSent = true'), fin.index('flow.closingAt = atMillis'))
        for name in ('Post-EOF write/shutdown IOException', 'RFC 7323 client-negotiated windows',
                     'Partial overlap and OOO TLS ClientHello', 'OOO segment and byte caps',
                     'Three duplicate ACKs fast retransmit', 'Zero-window probes never consume retries',
                     'FIN_WAIT starts at emitted FIN', 'Failure diagnostics contain only safe metadata'):
            self.assertIn(name, (ROOT / 'tests/VpnCaptureTests.kt').read_text())

    def test_phase1_proxy_runtime_and_foreground_service_contract(self):
        for fragment in (
                'object ProxyRuntime : LocalProxy.Listener',
                'CopyOnWriteArraySet<LocalProxy.Listener>',
                'File(app.cacheDir, "t4x_history_spool")',
                'fun addListener(listener: LocalProxy.Listener)',
                'fun removeListener(listener: LocalProxy.Listener)',
                'fun startProxy(context: Context',
                'fun stopProxy(context: Context)',
                'NOTIFICATION_THROTTLE_MS = 250L'):
            self.assertIn(fragment, RUNTIME)
        self.assertNotIn('LocalProxy(this', UI)
        for fragment in (
                'class T4xProxyService : Service()',
                'NotificationChannel',
                'NotificationManager.IMPORTANCE_LOW',
                'FOREGROUND_SERVICE_TYPE_SPECIAL_USE',
                'ACTION_STOP_PROXY',
                'ProxyRuntime.stopProxy(this)',
                'onTaskRemoved(rootIntent: Intent?)',
                'FLAG_ACTIVITY_SINGLE_TOP',
                'setSound(null, null)',
                'enableVibration(false)'):
            self.assertIn(fragment, SERVICE)
        self.assertNotIn('androidx.core', SERVICE)
        self.assertIn('proxy.addListener(this)', UI)
        self.assertIn('proxy.removeListener(this)', UI)
        self.assertIn('intent?.getStringExtra(EXTRA_ROUTE) == ROUTE_PROXY', UI)
        self.assertIn('override fun onNewIntent(intent: Intent?)', UI)
        self.assertIn('requestNotificationPermissionIfNeeded()', UI)
        self.assertIn('if (proxyReady && !proxy.running) clearWebProxy()', UI)

    def test_interception_order_history_truncation_actions_and_details(self):
        card = HISTORY[HISTORY.index('    private inner class HistoryViewHolder('):]
        controls = UI[UI.index('        val intercept = proxySection("Interception"'):UI.index('        config.addView(intercept,')]
        order = [controls.index('intercept.addView(tlsButton'), controls.index('intercept.addView(interceptButton'),
                 controls.index('intercept.addView(responseInterceptButton')]
        self.assertEqual(order, sorted(order))
        for fragment in ('maxLines = 1', 'TextUtils.TruncateAt.END', 'append(" $fullPath")',
                         'trafficRow.setOnClickListener', 'liquid.historyCardButton("Send to Repeater")',
                         'loadHistoryDetails()', 'historyInspectorTab("Request"', 'historyInspectorTab("Response"'):
            self.assertIn(fragment, card)
        details = HISTORY[HISTORY.index('    private fun historyExchangeDetails('):HISTORY.index('    private fun withHistoryExchange(')]
        for fragment in ('[No body]', 'Encrypted CONNECT tunnel', 'No response was captured.'):
            self.assertIn(fragment, details)
        self.assertIn('fun historyCardButton(label: String, click: () -> Unit) = inlineToolbarButton(label, inset = 9, click = click)', LIQUID)

    def test_history_spool_stop_and_async_generation_contracts(self):
        model = (ROOT / 'src/dev/t4xsuite/proxy/ProxyModel.kt').read_text()
        for fragment in ('data class HistoryBodyRef(val offset: Long, val length: Int, val epoch: Long = 0,',
                         'class HistoryBodySpool(directory: File)', 'ArrayBlockingQueue(16)',
                         'val start = appendLocked(owned)',
                         'HistoryBodyRef(start, owned.size, epoch, spansFor(0, start, owned.size))',
                         'input.channel.read(buffer, offset + buffer.position())', 'bodies.bin'):
            self.assertIn(fragment, model)
        self.assertIn('File(app.cacheDir, "t4x_history_spool")',
                      (ROOT / 'src/dev/t4xsuite/proxy/ProxyRuntime.kt').read_text())
        self.assertIn('fun materialize(row: ProxyExchange)', PROXY)
        stop = PROXY[PROXY.index('@Synchronized fun stop()'):PROXY.index('fun setInterceptResponses(')]
        self.assertIn('Thread({', stop)
        self.assertIn('oldIo.shutdownNow()', stop)

    def test_disk_spool_threshold_window_and_cleanup_contracts(self):
        model = (ROOT / 'src/dev/t4xsuite/proxy/ProxyModel.kt').read_text()
        client = (ROOT / 'src/dev/t4xsuite/proxy/RepeaterClient.kt').read_text()
        tools = (ROOT / 'src/dev/t4xsuite/proxy/HttpMessageEditor.kt').read_text()
        for fragment in ('MAX_CAPTURE = 16 * 1024 * 1024', 'SEGMENT_BYTES = 32 * 1024 * 1024',
                         'minOf(length, maxBytes, WorkbenchTools.CHUNK_BYTES)', 'readSpoolChunk(files[slot], inSegment.toLong(), count, count)'):
            self.assertIn(fragment, model)
        for fragment in ('MAX_CAPTURE = 16 * 1024 * 1024', 'executeResponse(directory:', 'ByteArray(8192)',
                         'wireBytes.size > WorkbenchTools.SMART_DECODE_BYTES', 'spool.length <= WorkbenchTools.SMART_DECODE_BYTES',
                         'fun metadataOnly()', 'purgeFilesNow()', 'segmentStore!!.appendNow(pending!!, 0, pendingSize)'):
            self.assertIn(fragment, client)
        self.assertLess(client.index('wireBytes.size > WorkbenchTools.SMART_DECODE_BYTES'), client.index('val wireBody ='))
        for fragment in ('NativeCore.decompressBrotliPrefix', 'NativeCore.decompressZstdPrefix', '"br" -> (if (prefix)',
                          '"zstd" -> (if (prefix)',
                          'WorkbenchTools.SMART_DECODE_BYTES)', 'substringBefore(\';\').trim().lowercase'):
            self.assertIn(fragment, client)
        self.assertIn('views?.capture?.decodeFailure?.let', UI)
        self.assertIn('response.decodeFailure?.let', UI)
        self.assertIn('native decoder unavailable', client)
        for fragment in ('CHUNK_BYTES = 64 * 1024', 'SMART_DECODE_BYTES = 512 * 1024', 'WINDOW_CHARS = 256 * 1024',
                         'while (chars > WINDOW_CHARS)', 'pages.removeFirst()'):
            self.assertIn(fragment, tools)
        for fragment in ('Large payload (', 'Showing bytes ', 'Scroll for next 64 KiB', 'streaming 64 KiB chunks'):
            self.assertNotIn(fragment, tools)
        self.assertIn('ChunkViewer(repeaterResult!!, null,', UI)
        self.assertIn('ChunkViewer(details, null, detailScroll)', HISTORY)
        close = UI[UI.index('    private fun closeRepeaterTab('):UI.index('    private fun bindRepeaterTab(')]
        clear = UI[UI.index('    private fun clearResponseViews('):UI.index('    /** Local cache switch')]
        destroy = UI[UI.index('    override fun onDestroy()'):UI.index('    override fun changed()')]
        self.assertIn('tab.views?.capture?.release()', close)
        self.assertIn('repeaterResponseViews?.capture?.release()', clear)
        self.assertIn('if (!isChangingConfigurations)', destroy)
        self.assertIn('it.views?.capture?.release()', destroy)
        self.assertIn('RepeaterBodySpool.purgeDirectory', destroy)
        details = HISTORY[HISTORY.index('    private fun historyDetailSource('):HISTORY.index('    private fun historyExchangeDetails(')]
        self.assertIn('size + rawHead.length <= WorkbenchTools.SMART_DECODE_BYTES', details)
        self.assertIn('proxy.loadBodyChunk(it, offset, maxBytes)', details)
        self.assertNotIn('proxy::materialize', details)
        decoder = UI[UI.index('    private fun showDecoder('):UI.index('    private fun showComparer(')]
        for fragment in ('outputViewer.start', 'outputGeneration != token', 'outputSpool?.close()', 'discard = { it.close() }',
                         'spoolToolOutput(WorkbenchTools.convert', 'spool.readBounded('):
            self.assertIn(fragment, decoder)
        render = HISTORY[HISTORY.index('    private fun renderHistory()'):HISTORY.index('    /** Stable timeline rows')]
        for fragment in ('searchWorker.submit', 'historyRenderEpoch.incrementAndGet()',
                         'historyRenderEpoch.get() != epoch', 'filtered.take(limit)',
                         'convertView?.tag as? HistoryViewHolder ?: HistoryViewHolder()'):
            self.assertIn(fragment, render)
        self.assertIn('visibleHistoryLimit = 30', HISTORY)

class BrowserSourceContracts(unittest.TestCase):
    def test_fire_reset_preserves_cookies_and_uses_owned_sibling_animation(self):
        reset = UI[UI.index('    private fun softBrowserFireReset('):UI.index('    private fun showBrowserMenu(')]
        for token in ('pendingUrl = null', 'invalidateBrowserSource()', 'cancelBrowserDownloads()',
                      'browserNavigationEpoch++',
                      'address?.text?.clear()', 'it.clearFocus()', 'it.visibility = View.GONE',
                      'webView.stopLoading(); webView.clearHistory(); webView.clearFormData(); webView.clearCache(true)',
                      'webView.loadUrl("about:blank")', 'browserWelcomeAfterBlank = true',
                      'frame.addView(overlay, FrameLayout.LayoutParams(MATCH, MATCH))',
                      '!frame.isAttachedToWindow', '!frame.isShown', '!LiquidMotion.enabled(frame)',
                      'overlay?.stop()', 'removeView(overlay)'):
            self.assertIn(token, reset)
        for token in ('CookieManager', 'WebStorage', 'showObsidianConfirmDialog', 'translation', 'scaleX', 'scaleY'):
            self.assertNotIn(token, reset)
        overlay = UI[UI.index('    private inner class BrowserFireOverlay'):UI.index('    private fun cancelBrowserFireReset(')]
        for token in ('duration = 420L', 'it.currentPlayTime >= 200L', 'onDetachedFromWindow',
                      'onVisibilityChanged', 'onWindowVisibilityChanged', 'removeAllUpdateListeners()', 'canvas.drawPath'):
            self.assertIn(token, overlay)
        for method, end in (('onPause', '    override fun onBackPressed'), ('onDestroy', '    override fun changed')):
            region = UI[UI.index('    override fun ' + method + '()'):UI.index(end)]
            self.assertIn('cancelBrowserFireReset()', region)
        finish = UI[UI.index('            override fun onPageFinished(view: WebView?'):UI.index('            override fun onReceivedError(view: WebView?')]
        for token in ('if (browserWelcomeAfterBlank)', 'welcomeActive = true',
                      'view.loadDataWithBaseURL("about:blank", browserWelcomeHtml', 'view.clearHistory()'):
            self.assertIn(token, finish)

    def test_browser_menu_and_cookie_editor_are_native_tracked_and_epoch_guarded(self):
        chip = UI[UI.index('    private fun browserFireChip('):UI.index('    /** Draw only on a sibling')]
        for token in ('text("Clear", 12', 'textSize = 11.5f', 'maxLines = 1', 'dp(13), dp(13)', '0xFFBD9C31',
                      'setPadding(dp(7), 0, dp(7), 0)',
                      'setLayerSize(0, dp(15), dp(15))', 'contentDescription = "Browser menu"',
                      'InsetDrawable(browserCapsuleBackground(), dp(9), 0, dp(9), 0)',
                      'minimumWidth = dp(48); minimumHeight = dp(48)'):
            self.assertIn(token, chip)
        menu = UI[UI.index('    private fun showBrowserMenu('):UI.index('    private fun confirmBrowserDataReset(')]
        for token in ('option("Cookie Editor")', 'option("Clear Data")', 'toolDialogs.add(dialog)',
                      'toolDialogs.remove(dialog)', '.94f', '.86f', 'SOFT_INPUT_ADJUST_RESIZE',
                      'WindowInsets.Type.ime()', 'enqueueBrowserCookieWork { done ->',
                      'synchronized(browserCookieLock)', 'browserCookieEpoch.get() != epoch',
                      'cookies.setCookie(url, headers[index])', 'cookies.flush()', 'copyToolText("Cookie"',
                      'BrowserSource.deleteCookieHeaders', 'BrowserSource.setCookieHeader',
                      'if (sites[position] == "None") secure.isChecked = true', 'alive.set(false)'):
            self.assertIn(token, menu)
        for label in ('Target URL', 'Name', 'Value', 'Domain (optional)', 'Path', 'Max-Age (seconds, optional)', 'SameSite', 'Secure', 'HttpOnly'):
            self.assertIn('"' + label + '"', menu)
        a = '{http://schemas.android.com/apk/res/android}'
        for name in ('fire', 'grid_menu'):
            icon = ET.parse(ROOT / f'res/drawable/ic_liquid_{name}.xml').getroot()
            self.assertEqual([icon.get(a + k) for k in ('width', 'height', 'viewportWidth', 'viewportHeight')], ['24dp', '24dp', '24', '24'])

    def test_refresh_is_icon_only_centered_and_accessible_without_changing_shared_chips(self):
        refresh = LIQUID[LIQUID.index('    fun browserRefreshChip('):LIQUID.index('    /** Browser-only 30dp flat visuals;')]
        for token in ('android.widget.ImageButton(context)', '"ic_liquid_refresh"', '!!.mutate()',
                      'setLayerSize(0, dp(15), dp(15))', 'setLayerGravity(0, Gravity.CENTER)',
                      'scaleType = ImageView.ScaleType.CENTER', 'imageTintList = ink',
                      '-android.R.attr.state_enabled', '0xFF8E9BAE.toInt()', '0xFFD6B56D.toInt()',
                      'minimumWidth = dp(48); minimumHeight = dp(48)', 'setPadding(0, 0, 0, 0)',
                      'backgroundTintList = null', 'InsetDrawable(RippleDrawable(',
                      'shape(0xFF0F141D.toInt(), 14, 0xFF232B38.toInt())', 'shape(Color.WHITE, 14)',
                      '0, dp(9), 0, dp(9)', 'contentDescription = "Refresh page"',
                      'isFocusable = true', 'setOnClickListener { click() }'):
            self.assertIn(token, refresh)
        for token in ('browserChip(', 'setCompoundDrawables', 'compoundDrawablePadding', 'text =', 'setText('):
            self.assertNotIn(token, refresh)
        self.assertEqual(48 - 2 * 9, 30)

    def test_empty_page_actions_stay_disabled_after_clear_until_navigation_or_preview(self):
        self.assertIn('private var browserEmptyPage = true', UI)
        reset = UI[UI.index('    private fun confirmBrowserDataReset('):UI.index('    private fun showObsidianConfirmDialog(')]
        self.assertLess(reset.index('browserEmptyPage = true'), reset.index('invalidateBrowserSource()'))
        self.assertLess(reset.index('browserEmptyPage = true'), reset.index('webView.loadUrl("about:blank")'))
        finish = UI[UI.index('    private fun finishBrowserDataReset('):UI.index('    private fun showBrowserDataStatus(')]
        self.assertIn('browserDataReset = null', finish)
        self.assertIn('reset.setControlsEnabled(true)', finish)
        self.assertNotIn('browserEmptyPage = false', finish)
        controls = UI[UI.index('        fun setBrowserControlsEnabled('):UI.index('        browser.addView(browserViewport,')]
        self.assertIn('updateBrowserPageActions()', controls)
        state = UI[UI.index('    private fun isBrowserEmptyPage('):UI.index('    private fun invalidateBrowserSource(')]
        for token in ('!isBrowserEmptyPage() && browserDataReset == null',
                      'browserRefresh?.apply { isEnabled = enabled; alpha = if (enabled) 1f else 0.4f }',
                      'browserSource?.apply { isEnabled = enabled && !browserSourcePending; alpha = if (isEnabled) 1f else 0.4f }'):
            self.assertIn(token, state)
        for start, end in (('    private fun showResponseInBrowser(', '    private fun manageCa('),):
            page = UI[UI.index(start):UI.index(end)]
            self.assertLess(page.index('browserEmptyPage = false'), page.index('updateBrowserPageActions()'))

    def test_refresh_vector_geometry_and_attribution(self):
        path = ROOT / 'res/drawable/ic_liquid_refresh.xml'
        a = '{http://schemas.android.com/apk/res/android}'
        icon = ET.parse(path).getroot()
        self.assertEqual(icon.attrib, {a + 'width': '18dp', a + 'height': '18dp',
                                      a + 'viewportWidth': '24', a + 'viewportHeight': '24'})
        self.assertEqual(icon.find('group').attrib, {a + 'scaleX': '0.046875', a + 'scaleY': '0.046875'})
        artwork = icon.find('group/path')
        self.assertEqual(set(artwork.attrib), {a + 'fillColor', a + 'pathData'})
        self.assertEqual(artwork.get(a + 'fillColor'), '#FFFFFFFF')
        self.assertTrue(artwork.get(a + 'pathData').startswith('M463.5 224H472c13.3 0 24-10.7 24-24V72'))
        self.assertTrue(artwork.get(a + 'pathData').endswith('s12.5 14.8 22.2 14.8H463.5z'))
        self.assertEqual(hashlib.sha256(artwork.get(a + 'pathData').encode()).hexdigest(),
                         '46c2f475f3f8d1b13b3b849b0f52c19a530b31aeb999e80568e91f69bb6de893')
        for token in ('Font Awesome Free 6.7.2', 'CC BY 4.0', 'Copyright 2024 Fonticons, Inc.',
                      '6.7.2/svgs/solid/rotate-right.svg', 'https://creativecommons.org/licenses/by/4.0/'):
            self.assertIn(token, path.read_text())

    def test_refresh_and_source_state_extraction_and_lifecycle(self):
        refresh = UI[UI.index('    private fun refreshBrowserPage('):UI.index('    private fun inspectBrowserSource(')]
        order = [refresh.index(t) for t in ('view.stopLoading()', 'browserStatus?.visibility = View.GONE',
                 'view.clearCache(true)', 'view.settings.cacheMode = WebSettings.LOAD_NO_CACHE', 'view.reload()')]
        self.assertEqual(order, sorted(order))
        state = UI[UI.index('    private fun isBrowserEmptyPage('):UI.index('    private fun refreshBrowserPage(')]
        for token in ('browserEmptyPage', 'browserDataReset == null', 'isEnabled = enabled', '0.4f',
                      'browserSourceEpoch++', 'browserSourceDialog?.dismiss()', 'main.removeCallbacks(browserSourceTimeout)'):
            self.assertIn(token, state)
        capture = UI[UI.index('    private fun inspectBrowserSource('):UI.index('    private fun showBrowserSource(')]
        self.assertEqual(capture.count('view.evaluateJavascript(script)'), 1)
        for token in ('document.documentElement', 'root.outerHTML', 'document.URL', 'document.title',
                      'document.contentType', 'JSON.stringify(result).length<=limit', 'limit=524288',
                      "const result={ok:true,url:url,title:title,html:'',truncated:false}",
                      'web !== view', 'view.url != page', 'epoch != browserSourceEpoch', 'route != Route.BROWSER',
                      'raw.length <= BrowserSource.MAX_JSON', 'browserSourceTimeout, 5_000L'):
            self.assertIn(token, capture)
        for token in ('addJavascriptInterface', 'fetch(', 'XMLHttpRequest', 'window[', 'loadData'):
            self.assertNotIn(token, capture)
        for start, end in (('    override fun onPause()', '    override fun onBackPressed()'),
                           ('    override fun onDestroy()', '    override fun changed()'),
                           ('    private fun select(next:', '    private fun toggleProxy()'),
                           ('    private fun confirmBrowserDataReset(', '    private fun showObsidianConfirmDialog(')):
            self.assertIn('invalidateBrowserSource()', UI[UI.index(start):UI.index(end)])

    def test_native_source_search_wrap_copy_and_unsent_handoff(self):
        viewer = UI[UI.index('    private fun showBrowserSource('):UI.index('    private fun cancelBrowserFileChooser(')]
        for token in ('0xFF0F141D.toInt(), 14, 0xFF232B38.toInt()', 'setPadding(dp(16), dp(16), dp(16), dp(16))',
                      '"Live DOM Source"', '"Search source..."', 'main.postDelayed(refresh, 100L)',
                      'BrowserSource.MAX_HIGHLIGHTS - 1', '0xFF2E2614', '0xFFD6B56D', 'getLineForOffset(offset)',
                      'isFillViewport = true', 'maxWidth = dp(8192)', 'FrameLayout.LayoutParams(width, CONTENT)',
                      'BrowserSource.MAX_COPY_BYTES', 'toByteArray(Charsets.UTF_8).size',
                      'BrowserSource.repeaterDraft(url)', 'HttpMessageEditor.request(request, repeaterScheme = scheme)',
                      'workbench.tabs.size >= 8', 'it.raw.isBlank() && it.call == null && it.views == null',
                      'openRepeaterDraft(request, scheme)', 'toolDialogs.add(dialog)', 'toolDialogs.remove(dialog)',
                      'main.removeCallbacks(refresh)', 'cancelJob()', 'generation != token', 'toolWorker.submit',
                      'widthPixels * .94f', 'heightPixels * .86f'):
            self.assertIn(token, viewer)
        for forbidden in ('WebView(', 'Html.fromHtml', 'LinkMovementMethod', 'removeView(', 'sendRepeaterRequest(',
                          'RepeaterClient.newCall', 'loadUrl(', 'evaluateJavascript(', 'Socket('):
            self.assertNotIn(forbidden, viewer)
        helpers = (ROOT / 'src/dev/t4xsuite/ui/BrowserSource.kt').read_text()
        for token in ('MAX_SYNTAX = 131_072', 'MAX_COPY_BYTES = 256 * 1024', 'MAX_HIGHLIGHTS = 500',
                      'rawUserInfo == null', "substringBefore('#')", 'uri.port in 1..65535', 'source.length <= MAX_JSON'):
            self.assertIn(token, helpers)


class BrowserDownloadContracts(unittest.TestCase):
    def test_download_listener_is_browser_only_and_confirmations_are_owned(self):
        self.assertEqual(UI.count('.setDownloadListener'), 1)
        self.assertIn('webView.setDownloadListener { url, userAgent, disposition, mime, length ->', UI)
        region = UI[UI.index('    private fun confirmBrowserDownload('):UI.index('    /** Resource admission')]
        for token in ('URLUtil.guessFileName', 'MimeTypeMap', "it.isISOControl()", 'trim(\' \', \'.\')',
                      'BROWSER DOWNLOAD', 'Download/T4X-SUITE', 'matchReplaceButton("Download", primary = true)',
                      'if (remote)', 'matchReplaceButton("Open External")', 'Intent.ACTION_VIEW',
                      'downloadHttpUrl(url)', 'matchReplaceButton("Cancel"', 'toolDialogs.add(dialog)',
                      'browserDownloadDialogs.add(dialog)', 'setOnDismissListener',
                      'browserDownloadDialogs.remove(dialog)', 'toolDialogs.remove(dialog)',
                      'browserDownloads.size >= 2', 'isDaemon = true'):
            self.assertIn(token, region)
        self.assertNotIn('addJavascriptInterface', UI)
        controls = UI[UI.index('    private fun matchReplaceButton('):UI.index('    private fun buildMatchReplaceCard(')]
        self.assertIn('minHeight = dp(48); minimumHeight = dp(48)', controls)

    def test_download_transport_storage_and_decoding_are_bounded(self):
        region = UI[UI.index('    private inner class BrowserDownload('):UI.index('    private fun startBrowserBlob(')]
        for token in ('checkpoint()', 'synchronized(resources)', 'cancelled.set(true)', 'worker?.interrupt()',
                      'connection.disconnect()', 'instanceFollowRedirects = false', 'repeat(6)', 'hop < 5',
                      'downloadHttpUrl(URL(url, location).toString())', 'HTTPS download downgrade rejected',
                      'java.net.Proxy.NO_PROXY', 'java.net.InetSocketAddress("127.0.0.1", proxy.port)',
                      'CookieManager.getInstance().getCookie(url.toString())', 'header("User-Agent"', 'header("Referer"',
                      '100L * 1024 * 1024', 'MediaStore.Downloads.EXTERNAL_CONTENT_URI',
                      'Environment.DIRECTORY_DOWNLOADS + "/T4X-SUITE"', 'IS_PENDING, 1', 'IS_PENDING, 0',
                      'contentResolver.delete(uri, null, null)', 'total <= limit', 'Incomplete download',
                      'java.util.Base64.getDecoder().wrap(percent)', 'digitToIntOrNull(16)',
                      'Data URL must percent-encode non-ASCII bytes'):
            self.assertIn(token, region)
        confirm = UI[UI.index('    private fun confirmBrowserDownload('):UI.index('    /** Resource admission')]
        self.assertIn('job.data(url, 32L * 1024 * 1024)', confirm)
        self.assertIn('job.data(JsonParser.parseString(encoded).asString, 16L * 1024 * 1024)', confirm)
        for token in ('setSSLSocketFactory', 'setHostnameVerifier', 'DownloadManager', 'TrustManager'):
            self.assertNotIn(token, region)
        manifest = ET.parse(ROOT / 'AndroidManifest.xml').getroot()
        android = '{http://schemas.android.com/apk/res/android}'
        self.assertEqual([node.get(android + 'name') for node in manifest.findall('uses-permission')], [
            'android.permission.INTERNET',
            'android.permission.ACCESS_NETWORK_STATE',
            'android.permission.FOREGROUND_SERVICE',
            'android.permission.FOREGROUND_SERVICE_SPECIAL_USE',
            'android.permission.POST_NOTIFICATIONS',
        ])

    def test_blob_polling_and_download_reset_destroy_cleanup_have_no_bridge(self):
        blob = UI[UI.index('    private fun startBrowserBlob('):UI.index('    /** Stable cards')]
        for token in ('org.json.JSONObject.quote(url)', 'evaluateJavascript', 'new AbortController()',
                      'new FileReader()', 'f.readAsDataURL(b)', 'b.size>16*1024*1024',
                      'main.postDelayed(this, 50L)', 'elapsedRealtime() + 10_000L',
                      'view.url != page', 'main.removeCallbacks(it)', 'delete window[k]',
                      's.controller.abort()', 's.reader.abort()', 'it.cancel()', 'browserDownloadEpoch++',
                      'browserDownloadDialogs.toList().forEach { it.dismiss() }'):
            self.assertIn(token, blob)
        self.assertIn('"__t4xBlob_" + java.util.UUID.randomUUID()', UI)
        for start, end in (('    override fun onDestroy()', '    override fun changed()'),
                           ('    private fun confirmBrowserDataReset(', '    private fun showObsidianConfirmDialog(')):
            self.assertIn('cancelBrowserDownloads()', UI[UI.index(start):UI.index(end)])
        pause = UI[UI.index('    override fun onPause()'):UI.index('    override fun onBackPressed()')]
        self.assertNotIn('cancelBrowserDownloads()', pause)

    def test_upstream_racing_retains_protection_and_bounded_stagger(self):
        for token in ('internal fun connectUpstreamAddresses(', 'candidates.size <= 1', 'inFlight < 4',
                      'TimeUnit.MILLISECONDS.toNanos(250)', 'TimeUnit.SECONDS.toNanos(8)',
                      'isDaemon = true', 'owned.filter { it !== delivered }.forEach(close)',
                      'Thread.currentThread().isInterrupted', 'lock.wait(minOf(50L',
                      'Could not protect upstream socket from VPN routing'):
            self.assertIn(token, PROXY)
        dial = PROXY[PROXY.index('    private fun dialUpstream('):PROXY.index('    /** Admission caps')]
        self.assertLess(dial.index('openUpstreamSocket()'), dial.index('InetAddress.getAllByName(host)'))
        self.assertIn('ipv4FirstAddresses', dial)


class SecurityAndBuildContracts(unittest.TestCase):
    """Explicit security/architecture contracts replace opaque historical pins."""

    def test_manifest_backup_visibility_and_export_boundaries(self):
        android = '{http://schemas.android.com/apk/res/android}'
        manifest = ET.parse(ROOT / 'AndroidManifest.xml').getroot()
        app = manifest.find('application')
        self.assertEqual(app.get(android + 'allowBackup'), 'false')
        self.assertNotIn('QUERY_ALL_PACKAGES', (ROOT / 'AndroidManifest.xml').read_text())
        for component in app:
            if component.tag in ('service', 'receiver', 'provider'):
                self.assertEqual(component.get(android + 'exported'), 'false')
        launcher = app.find('activity[@' + android + "name='.ui.ProxyActivity']")
        self.assertEqual(launcher.get(android + 'label'), 'T4xSuite')
        self.assertEqual(launcher.get(android + 'exported'), 'true')

    def test_production_has_no_tls_bypass_or_secure_screenshot_flag(self):
        for source in (ROOT / 'src').rglob('*.kt'):
            text = source.read_text()
            with self.subTest(source=source.relative_to(ROOT)):
                for forbidden in ('TrustAll', 'X509TrustManager', 'HostnameVerifier', 'handler.proceed()'):
                    self.assertNotIn(forbidden, text)
                if source.parent.name == 'ui':
                    self.assertNotIn('FLAG_SECURE', text)
        client = (ROOT / 'src/dev/t4xsuite/proxy/RepeaterClient.kt').read_text()
        self.assertIn('endpointIdentificationAlgorithm = "HTTPS"', client)
        browser = UI[UI.index('        webView.settings.apply {'):UI.index('        webView.webChromeClient =')]
        self.assertIn('allowFileAccess = false', browser)
        self.assertIn('allowContentAccess = false', browser)

    def test_ca_encryption_uses_keystore_and_export_is_public_certificate_only(self):
        vault = (ROOT / 'src/dev/t4xsuite/proxy/AndroidCaVault.kt').read_text()
        ca = (ROOT / 'src/dev/t4xsuite/proxy/CertificateAuthority.kt').read_text()
        for token in ('AndroidKeyStore', 'AES/GCM/NoPadding', 'certificate.encoded',
                      'Cipher.ENCRYPT_MODE, encryptionKey()', 'cipher.doFinal(data)',
                      'KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"',
                      '.setRandomizedEncryptionRequired(true)'):
            self.assertIn(token, vault)
        for token in ('RSA', '2048', 'SHA256withRSA', '2.5.29.19', '2.5.29.17'):
            self.assertIn(token, ca)
        self.assertIn('endpointIdentificationAlgorithm = "HTTPS"', PROXY)
        self.assertIn('CertificateAuthorityCore.issueServer(currentCa, certHost, leafPair)', PROXY)
        export = vault[vault.index('fun exportCertificate()'):vault.index('@Synchronized fun delete()')]
        self.assertIn('val certificate = load().certificate.encoded', export)
        self.assertIn('openOutputStream(uri, "w")?.use { it.write(certificate) }', export)
        for forbidden in ('private', 'PKCS8', 'pair', 'encryptionKey(', 'getKey('):
            self.assertNotIn(forbidden, export)

    def test_release_signing_and_apk_sources_are_isolated_from_test_fakes(self):
        build = (ROOT / 'build.sh').read_text()
        test_mode = build[build.index('if [[ ${1:-} == test ]]'):build.index('compiler_jvm_options=(-Xmx768m)')]
        apk_mode = build[build.index('compiler_jvm_options=(-Xmx768m)'):]
        self.assertIn('python3 tools/check_architecture.py', test_mode)
        self.assertNotIn('check_architecture.py', apk_mode)
        self.assertEqual(test_mode.count('    kotlinc -classpath'), 1)
        self.assertIn('build/test-sources/*.kt', test_mode)
        self.assertIn('ContractBehavioralTestsKt', test_mode)
        self.assertIn('src/dev/t4xsuite/{core,proxy,ui,ai,hub}/*.kt', apk_mode)
        self.assertIn('"src/dev/t4xsuite/hub/HubStore.kt"', test_mode)
        self.assertIn('"${pure_hub[@]}"', test_mode)
        for forbidden in ('tests/*.kt', 'AndroidFakes', 'test-sources', 'tests.jar', 'debug.keystore', 'keytool -genkeypair'):
            self.assertNotIn(forbidden, apk_mode)
        for required in ('--ks "$T4X_KEYSTORE" --ks-key-alias "$T4X_KEY_ALIAS"', '--ks-pass "env:T4X_STORE_PASS" --key-pass "env:T4X_KEY_PASS"', '--v1-signing-enabled false --v2-signing-enabled true', '--out build/T4xSuite.apk build/unsigned.apk', 'verify --verbose build/T4xSuite.apk', '! -r "${T4X_KEYSTORE:-}"', 'exit 1'):
            self.assertIn(required, apk_mode)
        self.assertIn('--alignment-preserved true', apk_mode)
        self.assertIn('python3 tools/package_apk.py --verify build/T4xSuite.apk', apk_mode)

    def test_signing_home_fallback_environment_precedence_and_missing_credentials(self):
        build = (ROOT / 'build.sh').read_text()
        signing = build[build.index('if [[ -z "${T4X_KEYSTORE:-}" ]]; then'):build.index('rm -f build/t4x-suite-debug.apk')]
        with tempfile.TemporaryDirectory(dir=ROOT / 'build', prefix='signing-test-') as directory:
            base = Path(directory)
            home = base / 'home'
            primary = home / '.t4x_signing/signing.env'
            fallback = base / 'fallback/signing.env'
            primary.parent.mkdir(parents=True)
            fallback.parent.mkdir(parents=True)
            keystore = base / 'fixture.jks'
            keystore.touch()
            defaults = f'T4X_KEYSTORE={str(keystore)!r}\nT4X_KEY_ALIAS=default\nT4X_STORE_PASS=store\nT4X_KEY_PASS=key\n'
            primary.write_text(defaults.replace('default', 'home'))
            fallback.write_text(defaults.replace('default', 'fallback'))
            script = signing.replace('/root/.t4x_signing/signing.env', str(fallback))
            script += '\nprintf "%s\\n" "$T4X_KEY_ALIAS" "$T4X_STORE_PASS" "$T4X_KEY_PASS"\n'

            def run(**overrides):
                env = {key: value for key, value in os.environ.items() if not key.startswith('T4X_')}
                env.update(HOME=str(home), **overrides)
                return subprocess.run(['bash', '-euc', script], env=env, capture_output=True, text=True, timeout=5)
            result = run()
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.splitlines(), ['home', 'store', 'key'])
            result = run(T4X_KEY_ALIAS='explicit', T4X_STORE_PASS='own-store', T4X_KEY_PASS='own-key')
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.splitlines(), ['explicit', 'own-store', 'own-key'])
            primary.unlink()
            result = run()
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.splitlines(), ['fallback', 'store', 'key'])
            result = run(T4X_KEYSTORE=str(keystore), T4X_KEY_ALIAS='direct', T4X_STORE_PASS='direct-store', T4X_KEY_PASS='direct-key')
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.splitlines(), ['direct', 'direct-store', 'direct-key'])
            result = run(T4X_KEYSTORE=str(keystore))
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('Release signing requires', result.stderr)
            fallback.unlink()
            self.assertNotEqual(run().returncode, 0)

    def test_workbench_exports_round_trip_offline(self):
        exports = ROOT / 'build/test-exports'
        shell = 'curl() { printf \'%s\\0\' "$@"; }; ' + (exports / 'export.sh').read_text()
        exported = subprocess.run(['bash', '-c', shell], capture_output=True, timeout=10)
        self.assertEqual(exported.returncode, 0, exported.stderr)
        words = exported.stdout.split(b'\x00')[:-1]
        self.assertEqual(words[words.index(b'--data-raw') + 1], (exports / 'body.bin').read_bytes())
        self.assertIn(b'http://example.test/a?x=[1-2]', words)
        self.assertIn(b'X-Test: a\'"$`\\b', words)
        snippet = (exports / 'export.py').read_text()
        ast.parse(snippet)
        fake = types.ModuleType('requests')
        fake.request = Mock(return_value=types.SimpleNamespace(status_code=200, text='offline'))
        with patch.dict('sys.modules', {'requests': fake}), contextlib.redirect_stdout(io.StringIO()):
            exec(compile(snippet, 'export.py', 'exec'), {})
        positional, kwargs = fake.request.call_args
        self.assertEqual(positional, ('POST', 'http://example.test/a?x=[1-2]'))
        self.assertEqual(kwargs['data'], (exports / 'body.bin').read_bytes())
        self.assertEqual(kwargs['headers']['X-Test'], 'a\'"$`\\b')
        self.assertFalse(kwargs['allow_redirects'])
        self.assertNotIn('verify', kwargs)

    def test_preparation_and_compilation_cache_use_current_content(self):
        # Run the real preparation/cache implementation against disposable inputs;
        # no production file, compiler, or JVM is touched by this contract.
        spec = importlib.util.spec_from_file_location('contract_preparation', ROOT / 'tests/prepare_contract_sources.py')
        preparation = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(preparation)
        with tempfile.TemporaryDirectory(dir=ROOT / 'build', prefix='cache-test-') as directory:
            base = Path(directory)
            (base / 'src').mkdir()
            (base / 'tests').mkdir()
            (base / 'build').mkdir()
            source = base / 'src/Production.kt'
            source.write_text('fun production() = 1\n')
            harness = base / 'tests/ExampleTests.kt'
            harness.write_text('package example\n// @production current\n')
            (base / 'tests/AndroidFakes.kt').write_text(
                'package android.text\nclass TextPaint\n\npackage android.view\nclass View\n')
            dependency = base / 'compiler.jar'
            dependency.write_bytes(b'compiler fixture')
            (base / 'build.sh').write_text('compiler flags\n')
            native = base / 'rust/t4x_core'
            (native / '.cargo').mkdir(parents=True)
            (native / 'src').mkdir()
            for name in ('Cargo.toml', 'Cargo.lock', '.cargo/config.toml', 'src/lib.rs'):
                (native / name).write_text('native fixture\n')
            prepare_path = base / 'tests/prepare_contract_sources.py'
            prepare_path.write_text((ROOT / 'tests/prepare_contract_sources.py').read_text())
            jar = base / 'build/tests.jar'
            jar.write_bytes(b'compiled test fixture')
            preparation.ROOT = base
            preparation.OUTPUT = base / 'build/test-sources'
            preparation.__file__ = str(prepare_path)
            preparation.production_parts = lambda: {'current': source.read_text()}

            def invoke(*arguments):
                with patch.object(preparation.sys, 'argv', ['prepare', *arguments]):
                    with contextlib.redirect_stdout(io.StringIO()) as output:
                        preparation.main()
                return output.getvalue().strip()

            first = invoke('test-jdk', 'compiler.jar')
            self.assertNotEqual(first, 'cached')
            self.assertIn('fun production() = 1', (preparation.OUTPUT / harness.name).read_text())
            self.assertEqual((preparation.OUTPUT / 'android_view.kt').read_text(),
                             'package android.view\nclass View\n')
            invoke('--record', first)
            self.assertEqual(invoke('test-jdk', 'compiler.jar'), 'cached')

            # An edited generated helper is repaired, and stale units are removed.
            generated = preparation.OUTPUT / harness.name
            generated.write_text('stale helper')
            stale = preparation.OUTPUT / 'stale.kt'
            stale.touch()
            self.assertEqual(invoke('test-jdk', 'compiler.jar'), 'cached')
            self.assertIn('fun production() = 1', generated.read_text())
            self.assertFalse(stale.exists())

            for target in (source, harness, dependency, prepare_path, base / 'build.sh',
                           base / 'tests/AndroidFakes.kt', jar,
                           native / 'Cargo.toml', native / 'Cargo.lock', native / '.cargo/config.toml', native / 'src/lib.rs'):
                original = target.read_bytes()
                target.write_bytes(original + b'\n')
                self.assertNotEqual(invoke('test-jdk', 'compiler.jar'), 'cached', target.name)
                target.write_bytes(original)
                self.assertEqual(invoke('test-jdk', 'compiler.jar'), 'cached')
            self.assertNotEqual(invoke('different-jdk', 'compiler.jar'), 'cached')
            added = base / 'src/Added.kt'
            added.write_text('fun added() = 2\n')
            self.assertNotEqual(invoke('test-jdk', 'compiler.jar'), 'cached')
            added.unlink()
            self.assertEqual(invoke('test-jdk', 'compiler.jar'), 'cached')
            added_native = native / 'src/extra.rs'
            added_native.write_text('native addition\n')
            self.assertNotEqual(invoke('test-jdk', 'compiler.jar'), 'cached')
            added_native.unlink()
            self.assertEqual(invoke('test-jdk', 'compiler.jar'), 'cached')
            native_source = native / 'src/lib.rs'
            native_renamed = native / 'src/renamed.rs'
            native_source.rename(native_renamed)
            self.assertNotEqual(invoke('test-jdk', 'compiler.jar'), 'cached')
            native_renamed.rename(native_source)
            self.assertEqual(invoke('test-jdk', 'compiler.jar'), 'cached')
            renamed = source.with_name('Renamed.kt')
            source.rename(renamed)
            preparation.production_parts = lambda: {'current': renamed.read_text()}
            self.assertNotEqual(invoke('test-jdk', 'compiler.jar'), 'cached')
            renamed.rename(source)
            preparation.production_parts = lambda: {'current': source.read_text()}
            jar.unlink()
            self.assertNotEqual(invoke('test-jdk', 'compiler.jar'), 'cached')


class SitemapContract(unittest.TestCase):
    def test_sitemap_controls_share_one_three_row_obsidian_card(self):
        page = UI[UI.index('    private fun buildSitemapPage()'):UI.index('    private fun setSitemapStatus(')]
        for token in ('liquid.shape(0xFF0F141D.toInt(), 14, 0xFF232B38.toInt())',
                      'setPadding(dp(10), dp(8), dp(10), dp(8))',
                      'card.addView(heading, LinearLayout.LayoutParams(MATCH, dp(48)))',
                      'card.addView(targetRow, LinearLayout.LayoutParams(MATCH, dp(48)).apply { topMargin = dp(6) })',
                      'card.addView(searchRow, LinearLayout.LayoutParams(MATCH, dp(48)).apply { topMargin = dp(6) })',
                      'content.addView(card, layout(top = 16))', 'content.addView(sitemapRows, layout(top = 6))',
                      '"ic_liquid_sitemap"', 'LinearLayout.LayoutParams(dp(15), dp(15))',
                      'text("Sitemap", 14, p.foreground)', 'typeface = Typeface.DEFAULT_BOLD',
                      'text("Discovery", 11, p.secondary)', 'contentDescription = "Sitemap discovery"',
                      'minHeight = dp(48); minWidth = dp(48)', 'setSingleLine(true); ellipsize = TextUtils.TruncateAt.END',
                      'heading.addView(sitemapStatus, LinearLayout.LayoutParams(0, CONTENT, 1f)'):
            self.assertIn(token, page)
        self.assertEqual(page.count('card.addView('), 3)
        self.assertEqual(page.count('content.addView('), 2)
        self.assertNotIn('proxySection(', page)
        self.assertNotIn('Choose an authorized target.', page)
        self.assertNotIn('ic_liquid_filter', page)  # History retains its own icon contract.
        self.assertLess(page.index('card.addView(heading,'), page.index('card.addView(targetRow,'))
        self.assertLess(page.index('card.addView(targetRow,'), page.index('card.addView(searchRow,'))
        # Proxy still inherits 20dp gutters; the compact card never changes route width.
        self.assertEqual(ET.parse(ROOT / 'res/values/dimens.xml').getroot().find("dimen[@name='liquid_screen_padding']").text, '20dp')
        self.assertNotIn('setMargins(', page)

    def test_sitemap_fields_and_pills_keep_compact_visuals_and_native_touch_targets(self):
        page = UI[UI.index('    private fun buildSitemapPage()'):UI.index('    private fun setSitemapStatus(')]
        for token in ('0, dp(6), 0, dp(6)', 'textSize = 12.5f',
                      'targetRow.addView(sitemapTarget, LinearLayout.LayoutParams(0, dp(48), 1f))',
                      'searchRow.addView(searchCapsule, LinearLayout.LayoutParams(0, dp(48), 1f))',
                      'searchCapsule.addView(search, LinearLayout.LayoutParams(0, dp(48), 1f))',
                      '"ic_liquid_search"', 'LinearLayout.LayoutParams(dp(14), dp(14))',
                      'hint = "Search paths, params, status..."', 'contentDescription = "Sitemap target"',
                      'sitemapControlButton("Targets") { showSitemapTargets() }',
                      'sitemapControlButton("Scan", primary = true) { startSitemap() }',
                      'sitemapControlButton("Filters") { showSitemapFilters() }',
                      'sitemapControlButton("Clear", danger = true)', 'search.requestFocus()', '.showSoftInput(search,'):
            self.assertIn(token, page)
        pills = LIQUID[LIQUID.index('    /** Sitemap card only:'):LIQUID.index('    /** Opaque obsidian surface')]
        for token in ('inlineToolbarButton(label, inset = 7', 'textSize = 11.5f; typeface = Typeface.DEFAULT_BOLD',
                      'setSingleLine(true)', 'shape(fill, 8, border)', 'shape(Color.WHITE, 8)',
                      '0, dp(7), 0, dp(7)', 'padding.setEmpty(); return false',
                      'primary || selected -> 0xFFD6B56D.toInt()', 'danger -> 0xFFE06C75.toInt()',
                      'primary -> 0xFFD6B56D.toInt()', 'danger -> 0xFF261517.toInt()'):
            self.assertIn(token, pills)
        inline = LIQUID[LIQUID.index('    private fun inlineToolbarButton('):LIQUID.index('    /** Sibling of the route host:')]
        self.assertIn('minWidth = dim("touch_target"); minHeight = dim("touch_target")', inline)
        self.assertEqual(page.count('marginStart = dp(6) })'), 4)  # Four separate action targets.
        self.assertEqual(48 - 2 * 6, 36)
        self.assertEqual(48 - 2 * 7, 34)
        self.assertEqual(3 * 48 + 2 * 6 + 2 * 8, 172)
        # Source-level width budget at 360dp, not a rendered Android layout assertion:
        # 20dp route gutters + 10dp card insets; allow 64/60dp labels and 48dp actions.
        inner = 360 - 2 * 20 - 2 * 10
        self.assertGreaterEqual(inner - 64 - 48 - 2 * 6, 160)
        self.assertGreaterEqual(inner - 60 - 48 - 2 * 6 - 2 * 10 - 14 - 6, 120)

    def test_sitemap_summary_and_custom_filter_indication_follow_live_state(self):
        summary = UI[UI.index('    private fun setSitemapStatus('):UI.index('    private fun cancelSitemapWork(')]
        for token in ('sitemapStatusMessage = message', 'bindSitemapSummary()',
                      '$sitemapMatchingCount / ${sitemapResult?.endpoints?.size ?: 0} · $sitemapStatusMessage',
                      'text = summary', 'contentDescription = "$sitemapMatchingCount matching endpoints,'):
            self.assertIn(token, summary)
        self.assertNotIn('sitemapStatus?.text =', UI)  # Every worker/wait/error/OFF update keeps the counts.
        tree = UI[UI.index('    private fun renderSitemap()'):UI.index('    private fun showSitemapEndpoint(')]
        for token in ('sitemapMatchingCount = tree?.count ?: 0', 'bindSitemapSummary()',
                      'sitemapFilter.copy(keyword = "") != SitemapEngine.Filter()',
                      'liquid.styleSitemapControlButton(this, selected = active)',
                      'Sitemap filters, custom filters active', 'Sitemap filters, defaults'):
            self.assertIn(token, tree)
        self.assertNotIn('rows.addView(text("${tree.count}', tree)
        self.assertLess(tree.index('bindSitemapSummary()'), tree.index('if (result == null)'))
        self.assertLess(tree.index('styleSitemapControlButton'), tree.index('if (result == null)'))
        filters = UI[UI.index('    private fun showSitemapFilters()'):UI.index('    private fun renderSitemap()')]
        self.assertIn('change(value); sitemapVisibleLimit = 200; renderSitemap()', filters)
        clear = UI[UI.index('searchRow.addView(liquid.sitemapControlButton("Clear"'):UI.index('        card.addView(searchRow,')]
        self.assertIn('stopSitemap(); sitemapResult = null; sitemapExpanded.clear(); sitemapExpanded.add("/")', clear)
        self.assertIn('sitemapVisibleLimit = 200; sitemapTarget?.setText(""); renderSitemap()', clear)
        self.assertNotIn('sitemapFilter =', clear)  # Preserve Clear's existing filter retention.

    def test_sitemap_opt_in_worker_and_dialog_ownership(self):
        section = UI[UI.index('    private fun buildSitemapPage()'):UI.index('    private fun proxySectionPill(')]
        self.assertIn('private var sitemapEnabled = false', UI)
        self.assertIn('SITEMAP("Sitemap", "sitemap")', UI)
        self.assertNotIn('SharedPreferences', section)
        self.assertNotIn('savedInstanceState', section)
        for fragment in ('minHeight = dp(48)', 'sitemapWorker.submit', 'proxy.loadBodyPrefix(ref, SitemapEngine.MAX_BODY)',
                          'sitemapEpoch.get() != epoch', 'proxy.historyGeneration != generation', 'sessionAlive.get()',
                         'sitemapEngine?.cancel()', 'sitemapFuture?.cancel(true)', 'sitemapWorker.queue.clear()',
                         'sitemapDialogs.toList().forEach { it.dismiss() }', 'showWorkbenchDialog(title, content)',
                         'SitemapEngine.historyTargets(proxy.history())', 'SitemapEngine.normalizeTarget('):
            self.assertIn(fragment, section)
        destroy = UI[UI.index('    override fun onDestroy()'):UI.index('    override fun changed()')]
        self.assertIn('stopSitemap()', destroy)
        self.assertIn('sitemapWorker.shutdownNow()', destroy)
        self.assertIn('sitemapHistoryWorker.shutdownNow()', destroy)
        stop = section[section.index('    private fun stopSitemap()'):section.index('    private fun startSitemap()')]
        self.assertLess(stop.index('sitemapEnabled = false'), stop.index('cancelSitemapWork()'))

    def test_sitemap_search_tree_filters_and_unsent_handoff(self):
        section = UI[UI.index('    private fun buildSitemapPage()'):UI.index('    private fun proxySectionPill(')]
        for fragment in ('sitemapFilter.copy(keyword', 'result?.tree(sitemapFilter)', 'directory.count', 'sitemapExpanded',
                         'Hide static files', 'Hide JS', 'Has Params', 'Hide History 404', 'SitemapEngine.Source.entries',
                          'sitemapFilter.copy(statuses', 'compactPill(row.method', 'row.displayedStatuses', 'row.parameters.size',
                          'row.sources.joinToString', 'Endpoint details', 'copyToolText("URL", row.url)', 'SitemapEngine.repeaterDraft(row)',
                         'openRepeaterDraft(raw, scheme)', 'Show more', 'setPadding(dp(20)'):
            self.assertIn(fragment, section)
        self.assertNotIn('sendRepeater(', section)
        self.assertNotIn('RepeaterClient.Call', section)
        engine = (ROOT / 'src/dev/t4xsuite/proxy/SitemapEngine.kt').read_text()
        for fragment in ('private val bodyLoader: (BodyRef) -> ByteArray?', 'Proxy.NO_PROXY', 'instanceFollowRedirects = false',
                         'connectTimeout = 6_000', 'readTimeout = 8_000', 'MAX_ROBOTS = 256 * 1024', 'MAX_PROBE_BODY = 16 * 1024',
                         'MAX_PROBES = 64', 'MAX_EXCHANGES = 250', 'MAX_BODY = 1024 * 1024', 'PROBE_DELAY_MS = 120L',
                          'Thread({ runCatching { connection.disconnect() } }', 'probes.clear()', 'runners.forEach { it.interrupt() }', 'checkpoint()'):
            self.assertIn(fragment, engine)
        for fragment in ('import android.', 'setHostnameVerifier', 'setSSLSocketFactory', 'TrustManager', 'followRedirects = true'):
            self.assertNotIn(fragment, engine)

    def test_sitemap_live_observer_delta_workers_and_throttled_publication(self):
        section = UI[UI.index('    private fun buildSitemapPage()'):UI.index('    private fun proxySectionPill(')]
        for token in ('sitemapControlButton("Targets")', 'sitemapControlButton("Scan", primary = true)',
                      'sitemapControlButton("Clear", danger = true)', 'engine.begin(target)', 'sitemapHistoryWorker.submit',
                      'engine.ingest(history, generation)', 'engine.probeRobots()', 'sitemapHistoryDirty',
                      'ON · waiting for an HTTP(S) target', 'if (entered.isBlank())',
                      'sitemapHistoryFuture?.cancel(true)', 'sitemapHistoryWorker.queue.clear()',
                      'main.removeCallbacks(sitemapPublish)', 'setBackgroundDrawable(round(0xFF0F141D.toInt(), 22'):
            self.assertIn(token, section)
        self.assertIn('render(); updateLiveSitemap()', UI)
        self.assertIn('main.postDelayed(sitemapPublish, 120L)', section)
        self.assertIn('sitemapPublishPending.compareAndSet(false, true)', section)
        self.assertIn('sitemapProgress.updateAndGet { pending ->', section)
        self.assertIn('proxy.history().map { it.copy() }', section)
        for token in ('"From History"', '"Discover"', 'History changed · tap Discover'):
            self.assertNotIn(token, section)
        engine = (ROOT / 'src/dev/t4xsuite/proxy/SitemapEngine.kt').read_text()
        for token in ('onProgress: (SitemapSnapshot) -> Unit', 'processedExchangeIds',
                      'metadata != seen.metadata', 'seen.request != requestSignature', 'seen.response != responseSignature',
                      'synchronized(stateLock)', 'unmodifiableList', 'unmodifiableSet', 'historyId >=',
                      'robotsStarted.compareAndSet(false, true)'):
            self.assertIn(token, engine)

    def test_sitemap_recursive_compact_tree_has_rails_icons_and_retained_expansion(self):
        tree = UI[UI.index('    private fun renderSitemap()'):UI.index('    private fun showSitemapEndpoint(')]
        for token in ('repeat(depth)', 'LinearLayout.LayoutParams(dp(16), MATCH)',
                      'FrameLayout.LayoutParams(dp(1), MATCH', '0xFF263040.toInt()',
                      '"ic_liquid_folder" else "ic_liquid_file"', 'dp(18), dp(18)',
                      '0xFFD6B56D.toInt() else 0xFF8E9BAE.toInt()', 'setSingleLine(true); maxLines = 1',
                      'directory.directories.forEach { branch(it, depth + 1) }', 'branch(tree, 0)',
                      'sitemapExpanded.add(directory.path)', 'sitemapVisibleLimit += 200'):
            self.assertIn(token, tree)
        for token in ('minOf(depth', 'HorizontalScrollView', 'row.sources.forEach'):
            self.assertNotIn(token, tree)

    def test_sitemap_folder_file_vectors_are_exact_attributed_18dp_artwork(self):
        a = '{http://schemas.android.com/apk/res/android}'
        paths = {
            'folder': 'M64 480H448c35.3 0 64-28.7 64-64V160c0-35.3-28.7-64-64-64H288c-10.1 0-19.6-4.7-25.6-12.8L243.2 57.6C231.1 41.5 212.1 32 192 32H64C28.7 32 0 60.7 0 96V416c0 35.3 28.7 64 64 64z',
            'file-lines': 'M64 0C28.7 0 0 28.7 0 64L0 448c0 35.3 28.7 64 64 64l256 0c35.3 0 64-28.7 64-64l0-288-128 0c-17.7 0-32-14.3-32-32L224 0 64 0zM256 0l0 128 128 0L256 0zM112 256l160 0c8.8 0 16 7.2 16 16s-7.2 16-16 16l-160 0c-8.8 0-16-7.2-16-16s7.2-16 16-16zm0 64l160 0c8.8 0 16 7.2 16 16s-7.2 16-16 16l-160 0c-8.8 0-16-7.2-16-16s7.2-16 16-16zm0 64l160 0c8.8 0 16 7.2 16 16s-7.2 16-16 16l-160 0c-8.8 0-16-7.2-16-16s7.2-16 16-16z',
        }
        for name, source, offset in (('folder', 'folder', 0), ('file', 'file-lines', 3)):
            file = ROOT / f'res/drawable/ic_liquid_{name}.xml'
            vector = ET.parse(file).getroot()
            self.assertEqual(vector.attrib, {a + 'width': '18dp', a + 'height': '18dp', a + 'viewportWidth': '24', a + 'viewportHeight': '24'})
            group = vector.find('group')
            self.assertEqual(float(group.get(a + 'scaleX')), 24 / 512)
            self.assertEqual(float(group.get(a + 'scaleY')), 24 / 512)
            self.assertEqual(float(group.get(a + 'translateX', '0')), offset)
            self.assertEqual(group.find('path').attrib, {a + 'fillColor': '#FFFFFFFF', a + 'pathData': paths[source]})
            for token in ('Font Awesome Free 6.7.2', 'Copyright 2024 Fonticons, Inc.', 'CC BY 4.0',
                          'https://creativecommons.org/licenses/by/4.0/', f'6.7.2/svgs/solid/{source}.svg'):
                self.assertIn(token, file.read_text())
            self.assertIn(f'`res/drawable/ic_liquid_{name}.xml`', (ROOT / 'architecture.md').read_text())

    def test_sitemap_vector_geometry_and_attribution(self):
        path = ROOT / 'res/drawable/ic_liquid_sitemap.xml'
        icon = ET.parse(path).getroot()
        a = '{http://schemas.android.com/apk/res/android}'
        self.assertEqual(icon.attrib, {a + 'width': '18dp', a + 'height': '18dp', a + 'viewportWidth': '24', a + 'viewportHeight': '24'})
        group = icon.find('group')
        self.assertAlmostEqual(float(group.attrib[a + 'scaleX']), 24 / 576)
        self.assertAlmostEqual(float(group.attrib[a + 'scaleY']), 24 / 576)
        self.assertAlmostEqual(float(group.attrib[a + 'translateY']), (24 - 512 * 24 / 576) / 2)
        self.assertEqual(set(group.find('path').attrib), {a + 'fillColor', a + 'pathData'})
        self.assertEqual(group.find('path').attrib[a + 'fillColor'], '#FFFFFFFF')
        self.assertEqual(hashlib.sha256(group.find('path').attrib[a + 'pathData'].encode()).hexdigest(),
                         '2e394f299e4c255ed36fce4d5e6822d7e9721ee1ef5f858164538493f5eced33')
        for token in ('Font Awesome Free 6.7.2', 'Copyright 2024 Fonticons, Inc.', '6.7.2/svgs/solid/sitemap.svg', 'CC BY 4.0', 'https://creativecommons.org/licenses/by/4.0/'):
            self.assertIn(token, path.read_text())


if __name__ == '__main__':
    unittest.main(verbosity=2)
