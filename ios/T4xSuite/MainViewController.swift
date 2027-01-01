import UIKit
import WebKit

/// Serves the offline bundled Vite `dist/` assets under `t4x://app/...` so the full
/// T4xSuite workbench works on iPhone without needing a local Node server.
final class LocalDistSchemeHandler: NSObject, WKURLSchemeHandler {
    private let webRoot: URL? = Bundle.main.resourceURL?.appendingPathComponent("web")

    func webView(_ webView: WKWebView, start urlSchemeTask: WKURLSchemeTask) {
        guard let reqUrl = urlSchemeTask.request.url, let root = webRoot else {
            urlSchemeTask.didFailWithError(NSError(domain: "T4xScheme", code: 404))
            return
        }

        var relPath = reqUrl.path
        if relPath.isEmpty || relPath == "/" {
            relPath = "/index.html"
        }
        // Prevent path traversal outside the bundled web directory.
        let cleanRel = relPath.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        var candidate = root.appendingPathComponent(cleanRel).standardizedFileURL
        let rootPath = root.standardizedFileURL.path
        if !candidate.path.hasPrefix(rootPath) {
            urlSchemeTask.didFailWithError(NSError(domain: "T4xScheme", code: 403))
            return
        }

        var isDir: ObjCBool = false
        if !FileManager.default.fileExists(atPath: candidate.path, isDirectory: &isDir) || isDir.boolValue {
            candidate = root.appendingPathComponent("index.html")
        }

        guard let data = try? Data(contentsOf: candidate) else {
            urlSchemeTask.didFailWithError(NSError(domain: "T4xScheme", code: 404))
            return
        }

        let mime = Self.mimeType(for: candidate.pathExtension.lowercased())
        let response = HTTPURLResponse(
            url: reqUrl,
            statusCode: 200,
            httpVersion: "HTTP/1.1",
            headerFields: [
                "Content-Type": mime,
                "Content-Length": String(data.count),
                "Access-Control-Allow-Origin": "*",
                "Cache-Control": "no-cache"
            ]
        )!
        urlSchemeTask.didReceive(response)
        urlSchemeTask.didReceive(data)
        urlSchemeTask.didFinish()
    }

    func webView(_ webView: WKWebView, stop urlSchemeTask: WKURLSchemeTask) {}

    private static func mimeType(for ext: String) -> String {
        switch ext {
        case "html", "htm": return "text/html; charset=utf-8"
        case "js", "mjs": return "application/javascript; charset=utf-8"
        case "css": return "text/css; charset=utf-8"
        case "json", "webmanifest", "har": return "application/json; charset=utf-8"
        case "svg": return "image/svg+xml"
        case "png": return "image/png"
        case "jpg", "jpeg": return "image/jpeg"
        case "webp": return "image/webp"
        case "ico": return "image/x-icon"
        case "otf": return "font/otf"
        case "ttf": return "font/ttf"
        case "woff": return "font/woff"
        case "woff2": return "font/woff2"
        default: return "application/octet-stream"
        }
    }
}

final class MainViewController: UIViewController, WKNavigationDelegate, UITextFieldDelegate {
    private enum Mode {
        case liveBrowser
        case workbench
    }

    private let obsidianBg = UIColor(red: 0.031, green: 0.039, blue: 0.055, alpha: 1.0)
    private let surfaceBg = UIColor(red: 0.071, green: 0.090, blue: 0.125, alpha: 1.0)
    private let gold = UIColor(red: 0.839, green: 0.710, blue: 0.427, alpha: 1.0)
    private let crimson = UIColor(red: 0.863, green: 0.149, blue: 0.149, alpha: 1.0)

    private var mode: Mode = .liveBrowser
    private var hudOpenedByUser = false
    private let schemeHandler = LocalDistSchemeHandler()

    private lazy var topBar: UIView = {
        let v = UIView()
        v.backgroundColor = obsidianBg
        v.translatesAutoresizingMaskIntoConstraints = false
        return v
    }()

    private lazy var modeSegment: UISegmentedControl = {
        let seg = UISegmentedControl(items: ["Browser + TT", "Workbench"])
        seg.selectedSegmentIndex = 0
        seg.backgroundColor = surfaceBg
        seg.selectedSegmentTintColor = gold
        seg.setTitleTextAttributes([.foregroundColor: UIColor.lightGray, .font: UIFont.systemFont(ofSize: 12, weight: .semibold)], for: .normal)
        seg.setTitleTextAttributes([.foregroundColor: obsidianBg, .font: UIFont.systemFont(ofSize: 12, weight: .bold)], for: .selected)
        seg.addTarget(self, action: #selector(modeChanged), for: .valueChanged)
        seg.translatesAutoresizingMaskIntoConstraints = false
        return seg
    }()

    private lazy var urlBarContainer: UIStackView = {
        let stack = UIStackView()
        stack.axis = .horizontal
        stack.spacing = 6
        stack.alignment = .center
        stack.translatesAutoresizingMaskIntoConstraints = false
        return stack
    }()

    private lazy var backButton = makeIconButton("chevron.left", action: #selector(goBack))
    private lazy var reloadButton = makeIconButton("arrow.clockwise", action: #selector(reloadPage))

    private lazy var urlField: UITextField = {
        let tf = UITextField()
        tf.backgroundColor = surfaceBg
        tf.textColor = .white
        tf.tintColor = gold
        tf.font = .systemFont(ofSize: 13)
        tf.attributedPlaceholder = NSAttributedString(
            string: "Enter URL or search...",
            attributes: [.foregroundColor: UIColor(white: 0.65, alpha: 1)]
        )
        tf.layer.cornerRadius = 10
        tf.layer.borderWidth = 1
        tf.layer.borderColor = UIColor(white: 1, alpha: 0.14).cgColor
        tf.autocapitalizationType = .none
        tf.autocorrectionType = .no
        tf.keyboardType = .URL
        tf.returnKeyType = .go
        tf.clearButtonMode = .whileEditing
        tf.leftView = UIView(frame: CGRect(x: 0, y: 0, width: 10, height: 1))
        tf.leftViewMode = .always
        tf.delegate = self
        tf.translatesAutoresizingMaskIntoConstraints = false
        return tf
    }()

    private lazy var goButton: UIButton = {
        let b = UIButton(type: .system)
        b.setTitle("Go", for: .normal)
        b.setTitleColor(obsidianBg, for: .normal)
        b.backgroundColor = gold
        b.titleLabel?.font = .systemFont(ofSize: 13, weight: .bold)
        b.layer.cornerRadius = 10
        b.addTarget(self, action: #selector(submitUrl), for: .touchUpInside)
        b.translatesAutoresizingMaskIntoConstraints = false
        return b
    }()

    private lazy var webContainer: UIView = {
        let v = UIView()
        v.backgroundColor = obsidianBg
        v.translatesAutoresizingMaskIntoConstraints = false
        return v
    }()

    private var liveWebView: WKWebView!
    private var workbenchWebView: WKWebView!
    private var urlBarHeightConstraint: NSLayoutConstraint!

    private lazy var ttBadge: UIButton = {
        let b = UIButton(type: .custom)
        b.setTitle("TT", for: .normal)
        b.setTitleColor(.white, for: .normal)
        b.titleLabel?.font = .monospacedSystemFont(ofSize: 15, weight: .heavy)
        b.backgroundColor = crimson
        b.layer.cornerRadius = 27
        b.layer.borderWidth = 1.5
        b.layer.borderColor = UIColor(red: 0.97, green: 0.44, blue: 0.44, alpha: 0.9).cgColor
        b.layer.shadowColor = crimson.cgColor
        b.layer.shadowOpacity = 0.55
        b.layer.shadowRadius = 10
        b.layer.shadowOffset = .zero
        b.addTarget(self, action: #selector(toggleTriggerTap), for: .touchUpInside)
        let pan = UIPanGestureRecognizer(target: self, action: #selector(dragBadge(_:)))
        b.addGestureRecognizer(pan)
        b.translatesAutoresizingMaskIntoConstraints = false
        return b
    }()

    private var badgeCenterX: NSLayoutConstraint!
    private var badgeCenterY: NSLayoutConstraint!

    override var preferredStatusBarStyle: UIStatusBarStyle { .lightContent }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = obsidianBg
        setupWebViews()
        setupLayout()
        loadWorkbench()
        loadWelcomePage()
        applyMode(.liveBrowser)
    }

    private func makeIconButton(_ systemName: String, action: Selector) -> UIButton {
        let b = UIButton(type: .system)
        let cfg = UIImage.SymbolConfiguration(pointSize: 14, weight: .semibold)
        b.setImage(UIImage(systemName: systemName, withConfiguration: cfg), for: .normal)
        b.tintColor = .white
        b.backgroundColor = surfaceBg
        b.layer.cornerRadius = 10
        b.layer.borderWidth = 1
        b.layer.borderColor = UIColor(white: 1, alpha: 0.12).cgColor
        b.addTarget(self, action: action, for: .touchUpInside)
        b.translatesAutoresizingMaskIntoConstraints = false
        NSLayoutConstraint.activate([
            b.widthAnchor.constraint(equalToConstant: 36),
            b.heightAnchor.constraint(equalToConstant: 36)
        ])
        return b
    }

    private func loadTriggerTapUserScript() -> WKUserScript? {
        guard let url = Bundle.main.url(forResource: "triggertap.user", withExtension: "js"),
              let raw = try? String(contentsOf: url, encoding: .utf8) else {
            return nil
        }
        // Start hidden until the user taps the floating TT badge.
        // Unlike Android (which uses LocalProxy), iOS captures fetch/XHR/WS/SSE inside WKWebView directly.
        let wrapped = """
        (function(){
          try {
            if (window.__TRIGGERTAP_ACTIVE__ || !/^https?:$/i.test(location.protocol)) return;
            window.__TT_START_HIDDEN__ = true;
          } catch (e) { return; }
        \(raw)
        })();
        """
        return WKUserScript(source: wrapped, injectionTime: .atDocumentStart, forMainFrameOnly: false)
    }

    private func setupWebViews() {
        // Live browser with bundled TriggerTap userscript
        let liveCfg = WKWebViewConfiguration()
        liveCfg.allowsInlineMediaPlayback = true
        liveCfg.mediaTypesRequiringUserActionForPlayback = []
        liveCfg.preferences.javaScriptCanOpenWindowsAutomatically = false
        let controller = WKUserContentController()
        if let ttScript = loadTriggerTapUserScript() {
            controller.addUserScript(ttScript)
        }
        liveCfg.userContentController = controller
        liveWebView = WKWebView(frame: .zero, configuration: liveCfg)
        liveWebView.navigationDelegate = self
        liveWebView.allowsBackForwardNavigationGestures = true
        liveWebView.backgroundColor = obsidianBg
        liveWebView.isOpaque = false
        liveWebView.scrollView.backgroundColor = obsidianBg
        liveWebView.translatesAutoresizingMaskIntoConstraints = false

        // Offline bundled T4xSuite React Workbench
        let wbCfg = WKWebViewConfiguration()
        wbCfg.setURLSchemeHandler(schemeHandler, forURLScheme: "t4x")
        wbCfg.allowsInlineMediaPlayback = true
        wbCfg.defaultWebpagePreferences.allowsContentJavaScript = true
        workbenchWebView = WKWebView(frame: .zero, configuration: wbCfg)
        workbenchWebView.backgroundColor = obsidianBg
        workbenchWebView.isOpaque = false
        workbenchWebView.scrollView.backgroundColor = obsidianBg
        workbenchWebView.translatesAutoresizingMaskIntoConstraints = false
    }

    private func setupLayout() {
        view.addSubview(topBar)
        topBar.addSubview(modeSegment)
        topBar.addSubview(urlBarContainer)

        urlBarContainer.addArrangedSubview(backButton)
        urlBarContainer.addArrangedSubview(urlField)
        urlBarContainer.addArrangedSubview(goButton)
        urlBarContainer.addArrangedSubview(reloadButton)

        view.addSubview(webContainer)
        webContainer.addSubview(liveWebView)
        webContainer.addSubview(workbenchWebView)
        view.addSubview(ttBadge)

        urlBarHeightConstraint = urlBarContainer.heightAnchor.constraint(equalToConstant: 40)

        badgeCenterX = ttBadge.centerXAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -38)
        badgeCenterY = ttBadge.centerYAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -90)

        NSLayoutConstraint.activate([
            topBar.topAnchor.constraint(equalTo: view.topAnchor),
            topBar.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            topBar.trailingAnchor.constraint(equalTo: view.trailingAnchor),

            modeSegment.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 6),
            modeSegment.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 12),
            modeSegment.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -12),
            modeSegment.heightAnchor.constraint(equalToConstant: 32),

            urlBarContainer.topAnchor.constraint(equalTo: modeSegment.bottomAnchor, constant: 8),
            urlBarContainer.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 12),
            urlBarContainer.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -12),
            urlBarContainer.bottomAnchor.constraint(equalTo: topBar.bottomAnchor, constant: -8),
            urlBarHeightConstraint,

            urlField.heightAnchor.constraint(equalToConstant: 36),
            goButton.widthAnchor.constraint(equalToConstant: 48),
            goButton.heightAnchor.constraint(equalToConstant: 36),

            webContainer.topAnchor.constraint(equalTo: topBar.bottomAnchor),
            webContainer.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            webContainer.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            webContainer.bottomAnchor.constraint(equalTo: view.bottomAnchor),

            liveWebView.topAnchor.constraint(equalTo: webContainer.topAnchor),
            liveWebView.leadingAnchor.constraint(equalTo: webContainer.leadingAnchor),
            liveWebView.trailingAnchor.constraint(equalTo: webContainer.trailingAnchor),
            liveWebView.bottomAnchor.constraint(equalTo: webContainer.bottomAnchor),

            workbenchWebView.topAnchor.constraint(equalTo: webContainer.topAnchor),
            workbenchWebView.leadingAnchor.constraint(equalTo: webContainer.leadingAnchor),
            workbenchWebView.trailingAnchor.constraint(equalTo: webContainer.trailingAnchor),
            workbenchWebView.bottomAnchor.constraint(equalTo: webContainer.bottomAnchor),

            ttBadge.widthAnchor.constraint(equalToConstant: 54),
            ttBadge.heightAnchor.constraint(equalToConstant: 54),
            badgeCenterX,
            badgeCenterY
        ])
    }

    private func loadWorkbench() {
        if let url = URL(string: "t4x://app/index.html") {
            workbenchWebView.load(URLRequest(url: url))
        }
    }

    private func loadWelcomePage() {
        let html = """
        <!doctype html><html><head>
        <meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
        <style>
          body{margin:0;min-height:100vh;background:#080a0e;color:#f2f4f7;font-family:-apple-system,system-ui,sans-serif;
               display:flex;align-items:center;justify-content:center;padding:24px;box-sizing:border-box;text-align:center;}
          .card{max-width:340px;background:#121720;border:1px solid rgba(214,181,109,.35);border-radius:20px;padding:24px;}
          h1{margin:0 0 8px;font-size:20px;color:#d6b56d;letter-spacing:.08em;}
          p{margin:0;font-size:13px;line-height:1.55;color:#c5d0dc;}
        </style></head><body><div class="card">
          <h1>T4XSUITE iOS</h1>
          <p>Enter any website URL in the bar above, then tap the red <b>TT</b> badge to open TriggerTap v7.2.3 on iPhone.<br><br>
          Switch to <b>Workbench</b> at the top for History, Repeater, Decoder, Comparer &amp; Hub.</p>
        </div></body></html>
        """
        liveWebView.loadHTMLString(html, baseURL: nil)
    }

    private func applyMode(_ next: Mode) {
        mode = next
        let isLive = (next == .liveBrowser)
        liveWebView.isHidden = !isLive
        workbenchWebView.isHidden = isLive
        urlBarContainer.isHidden = !isLive
        ttBadge.isHidden = !isLive
        urlBarHeightConstraint.constant = isLive ? 40 : 0
        view.layoutIfNeeded()
    }

    @objc private func modeChanged() {
        applyMode(modeSegment.selectedSegmentIndex == 0 ? .liveBrowser : .workbench)
    }

    @objc private func goBack() {
        if liveWebView.canGoBack { liveWebView.goBack() }
    }

    @objc private func reloadPage() {
        liveWebView.reload()
    }

    @objc private func submitUrl() {
        urlField.resignFirstResponder()
        guard let raw = urlField.text?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else { return }
        let target: URL?
        if raw.hasPrefix("http://") || raw.hasPrefix("https://") {
            target = URL(string: raw)
        } else if raw.contains(".") && !raw.contains(" ") {
            target = URL(string: "https://" + raw)
        } else if let encoded = raw.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) {
            target = URL(string: "https://duckduckgo.com/?q=" + encoded)
        } else {
            target = nil
        }
        guard let url = target else { return }
        liveWebView.load(URLRequest(url: url))
    }

    func textFieldShouldReturn(_ textField: UITextField) -> Bool {
        submitUrl()
        return true
    }

    @objc private func toggleTriggerTap() {
        let js = "(function(){var c=window.__TT_ANDROID_CTRL__;return (c&&typeof c.toggleHud==='function')?c.toggleHud():'missing';})();"
        liveWebView.evaluateJavascriptCompat(js) { [weak self] result, _ in
            guard let self else { return }
            let state = (result as? String)?.trimmingCharacters(in: CharacterSet(charactersIn: "\"")) ?? ""
            if state == "shown" {
                self.hudOpenedByUser = true
            } else if state == "hidden" {
                self.hudOpenedByUser = false
            } else {
                let alert = UIAlertController(
                    title: "TriggerTap",
                    message: "Open any http/https website first, then tap TT to launch the overlay.",
                    preferredStyle: .alert
                )
                alert.addAction(UIAlertAction(title: "OK", style: .default))
                self.present(alert, animated: true)
            }
        }
    }

    @objc private func dragBadge(_ gesture: UIPanGestureRecognizer) {
        let translation = gesture.translation(in: view)
        badgeCenterX.constant += translation.x
        badgeCenterY.constant += translation.y
        gesture.setTranslation(.zero, in: view)
    }

    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        guard webView === liveWebView, let s = webView.url?.absoluteString, s.hasPrefix("http") else { return }
        urlField.text = s
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        guard webView === liveWebView, let s = webView.url?.absoluteString, s.hasPrefix("http") else { return }
        urlField.text = s
        if hudOpenedByUser {
            webView.evaluateJavascriptCompat(
                "(function(){var c=window.__TT_ANDROID_CTRL__;if(c&&!c._userClosed&&typeof c.showHud==='function')c.showHud();})();",
                completion: nil
            )
        }
    }
}

private extension WKWebView {
    func evaluateJavascriptCompat(_ script: String, completion: ((Any?, Error?) -> Void)?) {
        evaluateJavaScript(script, completionHandler: completion)
    }
}
