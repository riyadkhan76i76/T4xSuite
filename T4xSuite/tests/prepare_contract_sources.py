"""Prepare test-only Kotlin sources; never invoke a compiler or JVM here.

Production helper directives expand to current source slices, so behavioral tests
cannot silently test stale copies. AndroidFakes.kt is the sole Android fake source;
Kotlin's one-package-per-file rule requires splitting its package sections in build/.
"""

from pathlib import Path
import hashlib
import json
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / "build/test-sources"


def production_parts():
    UI = (ROOT / "src/dev/t4xsuite/ui/ProxyActivity.kt").read_text()
    HISTORY = (ROOT / "src/dev/t4xsuite/ui/HistoryUiController.kt").read_text()
    LIQUID = (ROOT / "src/dev/t4xsuite/ui/LiquidUi.kt").read_text()
    AI_WINDOW = (ROOT / "src/dev/t4xsuite/ai/AiWindowController.kt").read_text()
    parts = {}
    parts['BrowserSourceTests_1'] = (ROOT / 'src/dev/t4xsuite/ui/BrowserSource.kt').read_text().split('\n', 1)[1]
    # HistoryResponseTests: extract current production code without rewriting it.
    details = HISTORY[HISTORY.index('    private fun historyExchangeDetails('):HISTORY.index('    private fun withHistoryExchange(')]
    parts['HistoryResponseTests_1'] = details.replace('    private fun historyExchangeDetails(', 'fun historyExchangeDetails(', 1)

    # UpdateRenderingTests: extract current production code without rewriting it.
    renderer = UI[UI.index('    private fun renderMarkdownSpannable('):UI.index('    private fun browserCapsuleBackground(')]
    versions = UI[UI.index('    private fun isNewerVersion('):UI.index('    private fun checkForAppUpdate(')]
    parts['UpdateRenderingTests_1'] = renderer
    parts['UpdateRenderingTests_2'] = versions

    # AppUpdateGateTests: extract the pure 7-day due rule without rewriting it.
    GATE = (ROOT / "src/dev/t4xsuite/ui/AppUpdateGate.kt").read_text()
    parts['AppUpdateGateTests_1'] = GATE[GATE.index('// Pure due rule'):GATE.index('// End pure update gate.')]

    # ProxyHistoryTests: extract current production code without rewriting it.
    a = HISTORY.index('    private data class HistoryFilter(')
    b = HISTORY.index('    private fun showHistoryFilter()', a)
    parts['ProxyHistoryTests_1'] = HISTORY[a:b]
    dialog = HISTORY[b:HISTORY.index('    private fun renderHistory()', b)]
    state = dialog[dialog.index('        var includeMimes ='):dialog.index('        var editing =')]
    transitions = dialog[dialog.index('        fun setIncludeMime('):dialog.index('        sectionLabel(includeSection, "Mime")')]
    hide = dialog[dialog.index('        fun hideValue('):dialog.index('        chipRow(excludeSection, hideNames')]
    reset = dialog[dialog.index('                    listOf(include, exclude, extensions).forEach { it.setText("") }'):dialog.index('                    editing = false')]
    snapshot = dialog[dialog.index('HistoryFilter(', dialog.index('fun applyLivePreview()')):dialog.index('            resetHistoryPage()', dialog.index('fun applyLivePreview()'))]
    parts['ProxyHistoryTests_2'] = state
    parts['ProxyHistoryTests_3'] = transitions
    parts['ProxyHistoryTests_4'] = hide
    parts['ProxyHistoryTests_5'] = reset
    parts['ProxyHistoryTests_6'] = snapshot

    # SessionCloseTests: extract current production code without rewriting it.
    close = UI[UI.index('    private fun closeRepeaterTab('):UI.index('    private fun bindRepeaterTab(')]
    parts['SessionCloseTests_1'] = close.replace('private fun closeRepeaterTab(', 'fun closeRepeaterTab(')

    # RepeaterPadTests: extract current production code without rewriting it.
    geometry = LIQUID[LIQUID.index('internal object RepeaterPadMath {'):LIQUID.index('// End pure Repeater geometry.')]
    parts['RepeaterPadTests_1'] = geometry

    # RepeaterBehaviorTests: extract current production code without rewriting it.
    a = UI.index('    private fun responseImageSampleSize(')
    b = UI.index('    /** One bounded worker page', a)
    parts['RepeaterBehaviorTests_1'] = UI[a:b]

    # HttpVisualTests: extract current production code without rewriting it.
    helper = UI[UI.index('    private fun interceptTargetLabel('):UI.index('    private fun interceptionCard(')]
    parts['HttpVisualTests_1'] = helper

    # AiAttachmentTests: extract current production code without rewriting it.
    send = AI_WINDOW[AI_WINDOW.index('    private fun handleSend('):AI_WINDOW.index('    private fun appendStream(')]
    prepend = send[send.index('        val context = state.activeContext'):send.index('        state.messages +=')]
    parts['AiAttachmentTests_1'] = prepend

    # AiRenderingTests: extract current production code without rewriting it.
    display = AI_WINDOW[AI_WINDOW.index('    private fun userBubbleDisplay('):AI_WINDOW.index('    private fun addMarkdown(')]
    markdown = AI_WINDOW[AI_WINDOW.index('    private fun markdownText('):AI_WINDOW.index('    private fun updateHud(')]
    parts['AiRenderingTests_1'] = display
    parts['AiRenderingTests_2'] = markdown

    # AiTableTests: extract current production code without rewriting it.
    parser = AI_WINDOW[AI_WINDOW.index('    private data class MarkdownTable'):AI_WINDOW.index('    private fun addTableText(')]
    parts['AiTableTests_1'] = parser
    return parts


def digest_file(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def prepare():
    parts = production_parts()
    used = set()
    outputs = {}

    def expand(match):
        key = match.group(1)
        used.add(key)
        return parts[key]

    for source in sorted((ROOT / "tests").glob("*.kt")):
        if source.name == "AndroidFakes.kt":
            continue
        outputs[source.name] = re.sub(r"^// @production (\w+)\n", expand, source.read_text(), flags=re.M)
    if used != parts.keys():
        raise ValueError(f"Unused production test helpers: {parts.keys() - used}")

    # This canonical fixture holds multiple real packages; Kotlin accepts one per
    # compilation unit, so emit one generated file per package, in this test dir.
    fakes = (ROOT / "tests/AndroidFakes.kt").read_text()
    packages = list(re.finditer(r"^package (android[.\w]*)\n", fakes, re.M))
    if not packages or len({m[1] for m in packages}) != len(packages):
        raise ValueError("Android fake packages must be present and unique")
    for index, match in enumerate(packages):
        end = packages[index + 1].start() if index + 1 < len(packages) else len(fakes)
        outputs[match[1].replace(".", "_") + ".kt"] = fakes[match.start():end]

    OUTPUT.mkdir(parents=True, exist_ok=True)
    for stale in OUTPUT.glob("*.kt"):
        if stale.name not in outputs:
            stale.unlink()
    for name, content in outputs.items():
        target = OUTPUT / name
        if not target.exists() or target.read_text() != content:
            target.write_text(content)


def main():
    cache = ROOT / "build/tests-cache.json"
    jar = ROOT / "build/tests.jar"
    if sys.argv[1] == "--record":
        temporary = cache.with_suffix(".pending")
        temporary.write_text(json.dumps({"inputs": sys.argv[2], "jar": digest_file(jar)}))
        temporary.replace(cache)
        return

    prepare()
    digest = hashlib.sha256()
    # Content-based invalidation includes deletions/renames, helper hosts, the
    # compiler and dependencies, test preparation, build options, and JDK identity.
    inputs = sorted((ROOT / "src").rglob("*.kt")) + sorted((ROOT / "tests").glob("*.kt"))
    inputs += [Path(__file__), ROOT / "build.sh"]
    native = ROOT / "rust/t4x_core"
    inputs += [native / "Cargo.toml", native / "Cargo.lock", native / ".cargo/config.toml"]
    inputs += sorted((native / "src").rglob("*.rs"))
    inputs += [ROOT / name for name in sys.argv[2:]]
    digest.update(sys.argv[1].encode())
    for source in inputs:
        digest.update(str(source.relative_to(ROOT)).encode() + b"\0")
        digest.update(bytes.fromhex(digest_file(source)))
    fingerprint = digest.hexdigest()
    try:
        previous = json.loads(cache.read_text())
        valid = previous == {"inputs": fingerprint, "jar": digest_file(jar)}
    except (OSError, ValueError):
        valid = False
    print("cached" if valid else fingerprint)


if __name__ == "__main__":
    main()
