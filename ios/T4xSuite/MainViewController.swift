import UIKit
import WebKit

/// Prevents WKUserContentController from strongly retaining MainViewController.
private final class WeakScriptMessageHandler: NSObject, WKScriptMessageHandler {
    weak var delegate: WKScriptMessageHandler?

    init(delegate: WKScriptMessageHandler) {
        self.delegate = delegate
    }

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        delegate?.userContentController(userContentController, didReceive: message)
    }
}

/// Serves the offline bundled Vite `dist/` assets under `t4x://app/...` so the
/// Hub workbench works on iPhone without needing a local Node server.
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
        guard let response = HTTPURLResponse(
            url: reqUrl,
            statusCode: 200,
            httpVersion: "HTTP/1.1",
            headerFields: [
                "Content-Type": mime,
                "Content-Length": String(data.count),
                "Access-Control-Allow-Origin": "*",
                "Cache-Control": "no-cache"
            ]
        ) else {
            urlSchemeTask.didFailWithError(NSError(domain: "T4xScheme", code: 500))
            return
        }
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

final class MainViewController: UIViewController, WKNavigationDelegate, WKScriptMessageHandler, UITextFieldDelegate {
    private enum AppTab: Int, CaseIterable {
        case browser = 0
        case proxy = 1
        case history = 2
        case repeater = 3
        case hub = 4
        case about = 5

        var title: String {
            switch self {
            case .browser: return "Browser"
            case .proxy: return "Proxy"
            case .history: return "History"
            case .repeater: return "Repeater"
            case .hub: return "Hub"
            case .about: return "About"
            }
        }

        var symbolName: String {
            switch self {
            case .browser: return "globe"
            case .proxy: return "network"
            case .history: return "list.bullet.rectangle"
            case .repeater: return "arrow.left.arrow.right"
            case .hub: return "crown"
            case .about: return "info.circle"
            }
        }
    }

    private var activeTab: AppTab = .browser
    private var hudOpenedByUser = false
    private var desktopMode = false
    private let schemeHandler = LocalDistSchemeHandler()

    // Zero-lag Android-parity sync & UI coalescing state
    private var pendingIngestItems: [[String: Any]] = []
    private var ingestWorkItem: DispatchWorkItem?
    private var ingestInFlight = false
    private var uiRefreshWorkItem: DispatchWorkItem?
    private let maxIngestBatch = 36
    private let maxPendingIngest = 240

    private let headerBar = UIView()
    private let statusDot = UIView()
    private let browserChrome = UIStackView()
    private let urlField = UITextField()
    private let mobileToggleBtn = UIButton(type: .system)

    private let contentContainer = UIView()
    private let browserPanel = UIView()
    private var liveWebView: WKWebView!
    private var hubWebView: WKWebView!
    private let proxyPanel = TrafficListPanelView(isProxyMode: true)
    private let historyPanel = TrafficListPanelView(isProxyMode: false)
    private let repeaterPanel = RepeaterPanelView()
    private let aboutPanel = AboutPanelView()

    private let bottomBar = UIView()
    private var tabButtons: [UIButton] = []
    private var browserChromeHeightConstraint: NSLayoutConstraint!

    private let ttBadge = UIButton(type: .custom)
    private let ttCountLabel = UILabel()
    private var badgeCenterX: NSLayoutConstraint!
    private var badgeCenterY: NSLayoutConstraint!

    override var preferredStatusBarStyle: UIStatusBarStyle { .lightContent }

    deinit {
        liveWebView?.configuration.userContentController.removeScriptMessageHandler(forName: "t4xBridge")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = T4xTheme.bg
        setupWebViews()
        setupHeader()
        setupContentPanels()
        setupBottomBar()
        setupFloatingBadge()
        bindStore()
        loadHub()
        loadWelcomePage()
        switchTab(.browser)
    }

    private func loadTriggerTapUserScript() -> WKUserScript? {
        guard let url = Bundle.main.url(forResource: "triggertap.user", withExtension: "js"),
              let raw = try? String(contentsOf: url, encoding: .utf8) else {
            return nil
        }
        // Match Android TagOverlayController.kt: run strictly in main frame with app-data-only mode
        // so TriggerTap receives clean HTTP/HTTPS/WS/SSE flows via ingestHistory with zero iframe lag or NO-CORS noise.
        let wrapped = """
        (function(){
          try {
            if (window.__TRIGGERTAP_ACTIVE__ || !/^https?:$/i.test(location.protocol)) return;
            window.__TT_START_HIDDEN__ = true;
            window.__TT_APP_DATA_ONLY__ = true;
          } catch (e) { return; }
        \(raw)
        })();
        """
        return WKUserScript(source: wrapped, injectionTime: .atDocumentStart, forMainFrameOnly: true)
    }

    private func setupWebViews() {
        let liveCfg = WKWebViewConfiguration()
        liveCfg.allowsInlineMediaPlayback = true
        liveCfg.mediaTypesRequiringUserActionForPlayback = []
        liveCfg.preferences.javaScriptCanOpenWindowsAutomatically = false

        let ucc = WKUserContentController()
        let captureScript = WKUserScript(
            source: TrafficStore.captureBridgeJavaScript,
            injectionTime: .atDocumentStart,
            forMainFrameOnly: false
        )
        ucc.addUserScript(captureScript)
        ucc.add(WeakScriptMessageHandler(delegate: self), name: "t4xBridge")
        if let ttScript = loadTriggerTapUserScript() {
            ucc.addUserScript(ttScript)
        }
        liveCfg.userContentController = ucc

        liveWebView = WKWebView(frame: .zero, configuration: liveCfg)
        liveWebView.navigationDelegate = self
        liveWebView.allowsBackForwardNavigationGestures = true
        liveWebView.backgroundColor = T4xTheme.bg
        liveWebView.isOpaque = false
        liveWebView.scrollView.backgroundColor = T4xTheme.bg
        liveWebView.translatesAutoresizingMaskIntoConstraints = false

        let hubCfg = WKWebViewConfiguration()
        hubCfg.setURLSchemeHandler(schemeHandler, forURLScheme: "t4x")
        hubCfg.allowsInlineMediaPlayback = true
        hubCfg.defaultWebpagePreferences.allowsContentJavaScript = true
        hubWebView = WKWebView(frame: .zero, configuration: hubCfg)
        hubWebView.backgroundColor = T4xTheme.bg
        hubWebView.isOpaque = false
        hubWebView.scrollView.backgroundColor = T4xTheme.bg
        hubWebView.translatesAutoresizingMaskIntoConstraints = false
    }

    private func setupHeader() {
        headerBar.backgroundColor = T4xTheme.bg
        headerBar.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(headerBar)

        let brandPill = UIView()
        brandPill.backgroundColor = T4xTheme.surface
        brandPill.layer.cornerRadius = 18
        brandPill.layer.borderWidth = 1
        brandPill.layer.borderColor = T4xTheme.border.cgColor
        brandPill.translatesAutoresizingMaskIntoConstraints = false
        headerBar.addSubview(brandPill)

        let logo = UIImageView()
        if let webRoot = Bundle.main.resourceURL?.appendingPathComponent("web/pwa-192x192.png"),
           let img = UIImage(contentsOfFile: webRoot.path) {
            logo.image = img
        }
        logo.contentMode = .scaleAspectFit
        logo.layer.cornerRadius = 12
        logo.layer.masksToBounds = true
        logo.translatesAutoresizingMaskIntoConstraints = false

        let wordmark = UILabel()
        wordmark.text = "T4XSUITE"
        wordmark.font = .systemFont(ofSize: 15, weight: .heavy)
        wordmark.textColor = T4xTheme.gold
        wordmark.translatesAutoresizingMaskIntoConstraints = false

        statusDot.backgroundColor = T4xTheme.emerald
        statusDot.layer.cornerRadius = 4.5
        statusDot.translatesAutoresizingMaskIntoConstraints = false

        brandPill.addSubview(logo)
        brandPill.addSubview(wordmark)
        brandPill.addSubview(statusDot)

        // Browser URL + action toolbar (collapses on non-Browser tabs)
        browserChrome.axis = .vertical
        browserChrome.spacing = 6
        browserChrome.translatesAutoresizingMaskIntoConstraints = false
        headerBar.addSubview(browserChrome)

        let urlRow = UIStackView()
        urlRow.axis = .horizontal
        urlRow.spacing = 6
        urlRow.alignment = .center

        let backBtn = makeSmallIconButton("chevron.left", action: #selector(goBack))
        urlField.backgroundColor = T4xTheme.surface
        urlField.textColor = T4xTheme.text
        urlField.tintColor = T4xTheme.gold
        urlField.font = .systemFont(ofSize: 13)
        urlField.attributedPlaceholder = NSAttributedString(
            string: "Search or enter URL...",
            attributes: [.foregroundColor: T4xTheme.muted]
        )
        urlField.layer.cornerRadius = 10
        urlField.layer.borderWidth = 1
        urlField.layer.borderColor = T4xTheme.border.cgColor
        urlField.autocapitalizationType = .none
        urlField.autocorrectionType = .no
        urlField.keyboardType = .URL
        urlField.returnKeyType = .go
        urlField.clearButtonMode = .whileEditing
        urlField.leftView = UIView(frame: CGRect(x: 0, y: 0, width: 10, height: 1))
        urlField.leftViewMode = .always
        urlField.delegate = self

        let goBtn = UIButton(type: .system)
        goBtn.setTitle("Go", for: .normal)
        goBtn.setTitleColor(T4xTheme.bg, for: .normal)
        goBtn.backgroundColor = T4xTheme.gold
        goBtn.titleLabel?.font = .systemFont(ofSize: 13, weight: .bold)
        goBtn.layer.cornerRadius = 10
        goBtn.addTarget(self, action: #selector(submitUrl), for: .touchUpInside)

        urlRow.addArrangedSubview(backBtn)
        urlRow.addArrangedSubview(urlField)
        urlRow.addArrangedSubview(goBtn)

        let actionRow = UIStackView()
        actionRow.axis = .horizontal
        actionRow.spacing = 6
        actionRow.distribution = .fillProportionally

        let reloadBtn = makeToolbarPill("Reload", tint: T4xTheme.text, borderColor: T4xTheme.border, action: #selector(reloadPage))
        let sourceBtn = makeToolbarPill("Source", tint: T4xTheme.text, borderColor: T4xTheme.border, action: #selector(showSource))
        mobileToggleBtn.setTitle("Mobile", for: .normal)
        mobileToggleBtn.setTitleColor(T4xTheme.text, for: .normal)
        mobileToggleBtn.backgroundColor = T4xTheme.surface
        mobileToggleBtn.titleLabel?.font = .systemFont(ofSize: 11, weight: .semibold)
        mobileToggleBtn.layer.cornerRadius = 9
        mobileToggleBtn.layer.borderWidth = 1
        mobileToggleBtn.layer.borderColor = T4xTheme.border.cgColor
        mobileToggleBtn.addTarget(self, action: #selector(toggleDesktopMode), for: .touchUpInside)

        let clearBtn = makeToolbarPill("Clear", tint: T4xTheme.gold, borderColor: T4xTheme.gold.withAlphaComponent(0.5), action: #selector(clearBrowserData))

        actionRow.addArrangedSubview(reloadBtn)
        actionRow.addArrangedSubview(sourceBtn)
        actionRow.addArrangedSubview(mobileToggleBtn)
        actionRow.addArrangedSubview(clearBtn)

        browserChrome.addArrangedSubview(urlRow)
        browserChrome.addArrangedSubview(actionRow)

        browserChromeHeightConstraint = browserChrome.heightAnchor.constraint(equalToConstant: 72)

        NSLayoutConstraint.activate([
            headerBar.topAnchor.constraint(equalTo: view.topAnchor),
            headerBar.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            headerBar.trailingAnchor.constraint(equalTo: view.trailingAnchor),

            brandPill.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 4),
            brandPill.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 12),
            brandPill.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -12),
            brandPill.heightAnchor.constraint(equalToConstant: 38),

            logo.leadingAnchor.constraint(equalTo: brandPill.leadingAnchor, constant: 8),
            logo.centerYAnchor.constraint(equalTo: brandPill.centerYAnchor),
            logo.widthAnchor.constraint(equalToConstant: 24),
            logo.heightAnchor.constraint(equalToConstant: 24),

            wordmark.centerXAnchor.constraint(equalTo: brandPill.centerXAnchor),
            wordmark.centerYAnchor.constraint(equalTo: brandPill.centerYAnchor),

            statusDot.trailingAnchor.constraint(equalTo: brandPill.trailingAnchor, constant: -12),
            statusDot.centerYAnchor.constraint(equalTo: brandPill.centerYAnchor),
            statusDot.widthAnchor.constraint(equalToConstant: 9),
            statusDot.heightAnchor.constraint(equalToConstant: 9),

            browserChrome.topAnchor.constraint(equalTo: brandPill.bottomAnchor, constant: 6),
            browserChrome.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 12),
            browserChrome.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -12),
            browserChrome.bottomAnchor.constraint(equalTo: headerBar.bottomAnchor, constant: -6),
            browserChromeHeightConstraint,

            urlField.heightAnchor.constraint(equalToConstant: 36),
            goBtn.widthAnchor.constraint(equalToConstant: 46),
            goBtn.heightAnchor.constraint(equalToConstant: 36),
            actionRow.heightAnchor.constraint(equalToConstant: 30)
        ])
    }

    private func setupContentPanels() {
        contentContainer.backgroundColor = T4xTheme.bg
        contentContainer.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(contentContainer)

        let panels: [UIView] = [browserPanel, proxyPanel, historyPanel, repeaterPanel, hubWebView, aboutPanel]
        for p in panels {
            p.translatesAutoresizingMaskIntoConstraints = false
            contentContainer.addSubview(p)
            NSLayoutConstraint.activate([
                p.topAnchor.constraint(equalTo: contentContainer.topAnchor),
                p.leadingAnchor.constraint(equalTo: contentContainer.leadingAnchor),
                p.trailingAnchor.constraint(equalTo: contentContainer.trailingAnchor),
                p.bottomAnchor.constraint(equalTo: contentContainer.bottomAnchor)
            ])
        }

        browserPanel.addSubview(liveWebView)
        NSLayoutConstraint.activate([
            liveWebView.topAnchor.constraint(equalTo: browserPanel.topAnchor),
            liveWebView.leadingAnchor.constraint(equalTo: browserPanel.leadingAnchor),
            liveWebView.trailingAnchor.constraint(equalTo: browserPanel.trailingAnchor),
            liveWebView.bottomAnchor.constraint(equalTo: browserPanel.bottomAnchor)
        ])

        let openInspector: (TrafficRecord) -> Void = { [weak self] rec in
            guard let self else { return }
            let vc = InspectorViewController(record: rec) { [weak self] chosen in
                self?.repeaterPanel.loadRecord(chosen)
                self?.switchTab(.repeater)
            }
            let nav = UINavigationController(rootViewController: vc)
            nav.navigationBar.barStyle = .black
            nav.navigationBar.tintColor = T4xTheme.gold
            self.present(nav, animated: true)
        }

        let shareJSON: (String) -> Void = { [weak self] json in
            guard let self else { return }
            let ac = UIActivityViewController(activityItems: [json], applicationActivities: nil)
            if let pop = ac.popoverPresentationController {
                pop.sourceView = self.view
                pop.sourceRect = CGRect(x: self.view.bounds.midX, y: self.view.bounds.midY, width: 1, height: 1)
            }
            self.present(ac, animated: true)
        }

        proxyPanel.onSelectRecord = openInspector
        proxyPanel.onExportJSON = shareJSON
        historyPanel.onSelectRecord = openInspector
        historyPanel.onExportJSON = shareJSON

        NSLayoutConstraint.activate([
            contentContainer.topAnchor.constraint(equalTo: headerBar.bottomAnchor),
            contentContainer.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            contentContainer.trailingAnchor.constraint(equalTo: view.trailingAnchor)
        ])
    }

    private func setupBottomBar() {
        bottomBar.backgroundColor = T4xTheme.surface.withAlphaComponent(0.96)
        bottomBar.layer.cornerRadius = 22
        bottomBar.layer.borderWidth = 1
        bottomBar.layer.borderColor = T4xTheme.border.cgColor
        bottomBar.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(bottomBar)

        let stack = UIStackView()
        stack.axis = .horizontal
        stack.distribution = .fillEqually
        stack.alignment = .fill
        stack.translatesAutoresizingMaskIntoConstraints = false
        bottomBar.addSubview(stack)

        for tab in AppTab.allCases {
            var cfg = UIButton.Configuration.plain()
            cfg.imagePlacement = .top
            cfg.imagePadding = 3
            cfg.image = UIImage(
                systemName: tab.symbolName,
                withConfiguration: UIImage.SymbolConfiguration(pointSize: 13, weight: .semibold)
            )
            var attr = AttributeContainer()
            attr.font = UIFont.systemFont(ofSize: 9.5, weight: .semibold)
            cfg.attributedTitle = AttributedString(tab.title, attributes: attr)
            cfg.baseForegroundColor = T4xTheme.muted
            cfg.contentInsets = NSDirectionalEdgeInsets(top: 4, leading: 2, bottom: 4, trailing: 2)

            let btn = UIButton(configuration: cfg)
            btn.tag = tab.rawValue
            btn.layer.cornerRadius = 16
            btn.addTarget(self, action: #selector(tabTapped(_:)), for: .touchUpInside)
            tabButtons.append(btn)
            stack.addArrangedSubview(btn)
        }

        NSLayoutConstraint.activate([
            contentContainer.bottomAnchor.constraint(equalTo: bottomBar.topAnchor, constant: -6),
            bottomBar.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 10),
            bottomBar.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -10),
            bottomBar.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -4),
            bottomBar.heightAnchor.constraint(equalToConstant: 56),

            stack.topAnchor.constraint(equalTo: bottomBar.topAnchor, constant: 4),
            stack.bottomAnchor.constraint(equalTo: bottomBar.bottomAnchor, constant: -4),
            stack.leadingAnchor.constraint(equalTo: bottomBar.leadingAnchor, constant: 4),
            stack.trailingAnchor.constraint(equalTo: bottomBar.trailingAnchor, constant: -4)
        ])
    }

    private func setupFloatingBadge() {
        ttBadge.setTitle("TT", for: .normal)
        ttBadge.setTitleColor(.white, for: .normal)
        ttBadge.titleLabel?.font = .monospacedSystemFont(ofSize: 15, weight: .heavy)
        ttBadge.backgroundColor = T4xTheme.crimson
        ttBadge.layer.cornerRadius = 26
        ttBadge.layer.borderWidth = 1.5
        ttBadge.layer.borderColor = UIColor(red: 0.97, green: 0.44, blue: 0.44, alpha: 0.9).cgColor
        ttBadge.layer.shadowColor = T4xTheme.crimson.cgColor
        ttBadge.layer.shadowOpacity = 0.55
        ttBadge.layer.shadowRadius = 10
        ttBadge.layer.shadowOffset = .zero
        ttBadge.addTarget(self, action: #selector(toggleTriggerTap), for: .touchUpInside)
        ttBadge.addGestureRecognizer(UIPanGestureRecognizer(target: self, action: #selector(dragBadge(_:))))
        ttBadge.translatesAutoresizingMaskIntoConstraints = false

        ttCountLabel.text = "0"
        ttCountLabel.font = .monospacedSystemFont(ofSize: 9, weight: .bold)
        ttCountLabel.textColor = .white
        ttCountLabel.backgroundColor = T4xTheme.bg
        ttCountLabel.textAlignment = .center
        ttCountLabel.layer.cornerRadius = 9
        ttCountLabel.layer.masksToBounds = true
        ttCountLabel.layer.borderWidth = 1
        ttCountLabel.layer.borderColor = T4xTheme.gold.cgColor
        ttCountLabel.translatesAutoresizingMaskIntoConstraints = false

        view.addSubview(ttBadge)
        ttBadge.addSubview(ttCountLabel)

        badgeCenterX = ttBadge.centerXAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -38)
        badgeCenterY = ttBadge.centerYAnchor.constraint(equalTo: bottomBar.topAnchor, constant: -48)

        NSLayoutConstraint.activate([
            ttBadge.widthAnchor.constraint(equalToConstant: 52),
            ttBadge.heightAnchor.constraint(equalToConstant: 52),
            badgeCenterX,
            badgeCenterY,

            ttCountLabel.topAnchor.constraint(equalTo: ttBadge.topAnchor, constant: -4),
            ttCountLabel.trailingAnchor.constraint(equalTo: ttBadge.trailingAnchor, constant: 4),
            ttCountLabel.heightAnchor.constraint(equalToConstant: 18),
            ttCountLabel.widthAnchor.constraint(greaterThanOrEqualToConstant: 20)
        ])
    }

    private func bindStore() {
        TrafficStore.shared.onNewRecord = { [weak self] rec in
            guard let self, let item = TrafficStore.toIngestHistoryItem(rec) else { return }
            self.enqueueIngestItem(item)
        }
        TrafficStore.shared.onChange = { [weak self] in
            self?.scheduleUiRefresh()
        }
    }

    private func enqueueIngestItem(_ item: [String: Any]) {
        pendingIngestItems.append(item)
        if pendingIngestItems.count > maxPendingIngest {
            pendingIngestItems.removeFirst(pendingIngestItems.count - maxPendingIngest)
        }
        scheduleIngestFlush(immediate: false)
    }

    private func scheduleIngestFlush(immediate: Bool) {
        ingestWorkItem?.cancel()
        let work = DispatchWorkItem { [weak self] in
            self?.flushIngestBatch()
        }
        ingestWorkItem = work
        if immediate {
            DispatchQueue.main.async(execute: work)
        } else {
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.06, execute: work)
        }
    }

    private func flushIngestBatch() {
        guard !ingestInFlight, !pendingIngestItems.isEmpty else { return }
        guard let currentUrl = liveWebView.url?.absoluteString, currentUrl.hasPrefix("http") else { return }

        let take = min(maxIngestBatch, pendingIngestItems.count)
        let batch = Array(pendingIngestItems.prefix(take))
        pendingIngestItems.removeFirst(take)

        guard let data = try? JSONSerialization.data(withJSONObject: batch, options: []),
              let jsonArray = String(data: data, encoding: .utf8) else {
            if !pendingIngestItems.isEmpty { scheduleIngestFlush(immediate: false) }
            return
        }

        let js = "(function(){var c=window.__TT_ANDROID_CTRL__;if(!c||typeof c.ingestHistory!=='function')return 0;return c.ingestHistory(\(jsonArray));})();"
        ingestInFlight = true
        liveWebView.evaluateJavaScript(js) { [weak self] _, _ in
            guard let self else { return }
            self.ingestInFlight = false
            if !self.pendingIngestItems.isEmpty {
                self.scheduleIngestFlush(immediate: false)
            }
        }
    }

    private func scheduleUiRefresh() {
        uiRefreshWorkItem?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self else { return }
            let count = TrafficStore.shared.records.count
            self.ttCountLabel.text = count > 999 ? "999+" : "\(count)"
            self.statusDot.backgroundColor = TrafficStore.shared.captureEnabled ? T4xTheme.emerald : T4xTheme.amber
            // Only reload the active panel to avoid tableView lag while browsing live WS sites.
            switch self.activeTab {
            case .proxy: self.proxyPanel.refresh()
            case .history: self.historyPanel.refresh()
            case .about: self.aboutPanel.refresh()
            default: break
            }
        }
        uiRefreshWorkItem = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.16, execute: work)
    }

    private func makeSmallIconButton(_ symbol: String, action: Selector) -> UIButton {
        let b = UIButton(type: .system)
        let cfg = UIImage.SymbolConfiguration(pointSize: 13, weight: .semibold)
        b.setImage(UIImage(systemName: symbol, withConfiguration: cfg), for: .normal)
        b.tintColor = T4xTheme.text
        b.backgroundColor = T4xTheme.surface
        b.layer.cornerRadius = 10
        b.layer.borderWidth = 1
        b.layer.borderColor = T4xTheme.border.cgColor
        b.addTarget(self, action: action, for: .touchUpInside)
        b.translatesAutoresizingMaskIntoConstraints = false
        NSLayoutConstraint.activate([
            b.widthAnchor.constraint(equalToConstant: 36),
            b.heightAnchor.constraint(equalToConstant: 36)
        ])
        return b
    }

    private func makeToolbarPill(_ title: String, tint: UIColor, borderColor: UIColor, action: Selector) -> UIButton {
        let b = UIButton(type: .system)
        b.setTitle(title, for: .normal)
        b.setTitleColor(tint, for: .normal)
        b.backgroundColor = T4xTheme.surface
        b.titleLabel?.font = .systemFont(ofSize: 11, weight: .semibold)
        b.layer.cornerRadius = 9
        b.layer.borderWidth = 1
        b.layer.borderColor = borderColor.cgColor
        b.addTarget(self, action: action, for: .touchUpInside)
        return b
    }

    private func switchTab(_ tab: AppTab) {
        activeTab = tab
        browserPanel.isHidden = (tab != .browser)
        proxyPanel.isHidden = (tab != .proxy)
        historyPanel.isHidden = (tab != .history)
        repeaterPanel.isHidden = (tab != .repeater)
        hubWebView.isHidden = (tab != .hub)
        aboutPanel.isHidden = (tab != .about)

        let isBrowser = (tab == .browser)
        browserChrome.isHidden = !isBrowser
        browserChromeHeightConstraint.constant = isBrowser ? 72 : 0
        ttBadge.isHidden = !isBrowser

        for btn in tabButtons {
            let selected = (btn.tag == tab.rawValue)
            var cfg = btn.configuration
            cfg?.baseForegroundColor = selected ? T4xTheme.gold : T4xTheme.muted
            btn.configuration = cfg
            btn.backgroundColor = selected ? T4xTheme.goldSoft : .clear
        }

        if tab == .proxy { proxyPanel.refresh() }
        if tab == .history { historyPanel.refresh() }
        if tab == .about { aboutPanel.refresh() }
        view.layoutIfNeeded()
    }

    private func loadHub() {
        if let url = URL(string: "t4x://app/index.html") {
            hubWebView.load(URLRequest(url: url))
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
          p{margin:0;font-size:13px;line-height:1.6;color:#c5d0dc;}
          b{color:#fff;}
        </style></head><body><div class="card">
          <h1>T4X BROWSER</h1>
          <p>Open any website above. All <b>HTTP, HTTPS, WebSocket &amp; SSE</b> requests are captured live into <b>Proxy</b> and <b>History</b>.<br><br>
          Tap the red <b>TT</b> badge to launch <b>TriggerTap v7.2.3</b> directly on the page.</p>
        </div></body></html>
        """
        liveWebView.loadHTMLString(html, baseURL: nil)
    }

    // MARK: - Actions
    @objc private func tabTapped(_ sender: UIButton) {
        if let tab = AppTab(rawValue: sender.tag) {
            switchTab(tab)
        }
    }

    @objc private func goBack() {
        if liveWebView.canGoBack { liveWebView.goBack() }
    }

    @objc private func reloadPage() {
        liveWebView.reload()
    }

    @objc private func showSource() {
        let currentUrl = liveWebView.url?.absoluteString ?? "about:blank"
        liveWebView.evaluateJavaScript("document.documentElement ? document.documentElement.outerHTML : ''") { [weak self] res, _ in
            guard let self else { return }
            let html = (res as? String) ?? ""
            let vc = SourceViewController(pageUrl: currentUrl, sourceText: html)
            let nav = UINavigationController(rootViewController: vc)
            nav.navigationBar.barStyle = .black
            nav.navigationBar.tintColor = T4xTheme.gold
            self.present(nav, animated: true)
        }
    }

    @objc private func toggleDesktopMode() {
        desktopMode.toggle()
        mobileToggleBtn.setTitle(desktopMode ? "Desktop" : "Mobile", for: .normal)
        mobileToggleBtn.setTitleColor(desktopMode ? T4xTheme.gold : T4xTheme.text, for: .normal)
        if desktopMode {
            liveWebView.customUserAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Safari/605.1.15"
        } else {
            liveWebView.customUserAgent = nil
        }
        if let u = liveWebView.url, u.scheme?.hasPrefix("http") == true {
            liveWebView.reload()
        }
    }

    @objc private func clearBrowserData() {
        let types = WKWebsiteDataStore.allWebsiteDataTypes()
        WKWebsiteDataStore.default().removeData(ofTypes: types, modifiedSince: Date(timeIntervalSince1970: 0)) { [weak self] in
            self?.pendingIngestItems.removeAll()
            TrafficStore.shared.clear()
            self?.loadWelcomePage()
        }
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
        liveWebView.evaluateJavaScript(js) { [weak self] result, _ in
            guard let self else { return }
            let state = (result as? String)?.trimmingCharacters(in: CharacterSet(charactersIn: "\"")) ?? ""
            if state == "shown" {
                self.hudOpenedByUser = true
                // Immediately replay recent captured flows into TriggerTap just like Android.
                let recent = Array(TrafficStore.shared.records.prefix(36).reversed())
                for rec in recent {
                    if let item = TrafficStore.toIngestHistoryItem(rec) {
                        self.pendingIngestItems.append(item)
                    }
                }
                self.scheduleIngestFlush(immediate: true)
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
        let t = gesture.translation(in: view)
        badgeCenterX.constant += t.x
        badgeCenterY.constant += t.y
        gesture.setTranslation(.zero, in: view)
    }

    // MARK: - WKScriptMessageHandler
    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        guard message.name == "t4xBridge", let dict = message.body as? [String: Any] else { return }
        guard let rec = TrafficStore.parseBridgePayload(dict) else { return }
        TrafficStore.shared.add(rec)
    }

    // MARK: - WKNavigationDelegate
    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        guard webView === liveWebView, let s = webView.url?.absoluteString, s.hasPrefix("http") else { return }
        urlField.text = s
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        guard webView === liveWebView, let s = webView.url?.absoluteString, s.hasPrefix("http") else { return }
        urlField.text = s
        if hudOpenedByUser {
            webView.evaluateJavaScript(
                "(function(){var c=window.__TT_ANDROID_CTRL__;if(c&&!c._userClosed&&typeof c.showHud==='function')c.showHud();})();",
                completionHandler: nil
            )
            scheduleIngestFlush(immediate: true)
        }
    }
}
