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
            case .browser: return "flame"
            case .proxy: return "network"
            case .history: return "clock.arrow.circlepath"
            case .repeater: return "arrow.left.arrow.right"
            case .hub: return "crown"
            case .about: return "info.circle"
            }
        }
    }

    private struct SearchEngine {
        let label: String
        let badge: String
        let color: UIColor
        let baseUrl: String
    }

    private let engines: [SearchEngine] = [
        SearchEngine(label: "Google", badge: "G", color: UIColor(red: 0.471, green: 0.725, blue: 0.910, alpha: 1.0), baseUrl: "https://www.google.com/search?q="),
        SearchEngine(label: "DuckDuckGo", badge: "D", color: UIColor(red: 0.902, green: 0.573, blue: 0.361, alpha: 1.0), baseUrl: "https://duckduckgo.com/?q="),
        SearchEngine(label: "Brave", badge: "B", color: UIColor(red: 0.941, green: 0.443, blue: 0.259, alpha: 1.0), baseUrl: "https://search.brave.com/search?q=")
    ]
    private var engineIndex = 0

    private var activeTab: AppTab = .browser
    private var hasLoadedPage = false
    private var hudOpenedByUser = false
    private var desktopMode = false
    private let schemeHandler = LocalDistSchemeHandler()
    private var progressObservation: NSKeyValueObservation?
    private var lastSubmittedUrl: URL?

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
    private let engineBtn = UIButton(type: .system)
    private let mobileToggleBtn = UIButton(type: .system)
    private let progressBar = UIProgressView(progressViewStyle: .bar)

    private let errorBanner = UIView()
    private let errorLabel = UILabel()

    private let contentContainer = UIView()
    private let browserPanel = UIView()
    private let heroView = UIView()
    private let heroSearchField = UITextField()
    private var liveWebView: WKWebView!
    private var hubWebView: WKWebView!
    private let proxyPanel = ProxyPanelView()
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
        progressObservation?.invalidate()
        ingestWorkItem?.cancel()
        uiRefreshWorkItem?.cancel()
        liveWebView?.configuration.userContentController.removeScriptMessageHandler(forName: "t4xBridge")
        liveWebView?.configuration.userContentController.removeScriptMessageHandler(forName: "t4xIntercept")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = T4xTheme.bg
        setupWebViews()
        setupHeader()
        setupContentPanels()
        setupHeroView()
        setupErrorBanner()
        setupBottomBar()
        setupFloatingBadge()
        bindStore()
        loadHub()
        updateEngineButton()
        showHeroState()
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
        ucc.add(WeakScriptMessageHandler(delegate: self), name: "t4xIntercept")
        if let ttScript = loadTriggerTapUserScript() {
            ucc.addUserScript(ttScript)
        }
        liveCfg.userContentController = ucc

        liveWebView = WKWebView(frame: .zero, configuration: liveCfg)
        liveWebView.navigationDelegate = self
        liveWebView.allowsBackForwardNavigationGestures = true
        liveWebView.backgroundColor = T4xTheme.bg
        liveWebView.isOpaque = true
        liveWebView.scrollView.backgroundColor = T4xTheme.bg
        if #available(iOS 15.0, *) {
            liveWebView.underPageBackgroundColor = T4xTheme.bg
        }
        liveWebView.translatesAutoresizingMaskIntoConstraints = false

        progressObservation = liveWebView.observe(\.estimatedProgress, options: [.new]) { [weak self] wv, _ in
            DispatchQueue.main.async {
                guard let self else { return }
                let p = Float(wv.estimatedProgress)
                self.progressBar.setProgress(p, animated: true)
                self.progressBar.isHidden = !self.hasLoadedPage || p >= 0.99 || p <= 0.01
            }
        }

        let hubCfg = WKWebViewConfiguration()
        hubCfg.setURLSchemeHandler(schemeHandler, forURLScheme: "t4x")
        hubCfg.allowsInlineMediaPlayback = true
        hubCfg.defaultWebpagePreferences.allowsContentJavaScript = true
        hubWebView = WKWebView(frame: .zero, configuration: hubCfg)
        hubWebView.backgroundColor = T4xTheme.bg
        hubWebView.isOpaque = true
        hubWebView.scrollView.backgroundColor = T4xTheme.bg
        hubWebView.translatesAutoresizingMaskIntoConstraints = false
    }

    private func setupHeader() {
        headerBar.backgroundColor = T4xTheme.bg
        headerBar.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(headerBar)

        let brandPill = UIView()
        brandPill.backgroundColor = T4xTheme.surface
        brandPill.layer.cornerRadius = 19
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
        logo.layer.cornerRadius = 10
        logo.layer.masksToBounds = true
        logo.translatesAutoresizingMaskIntoConstraints = false

        let wordmark = UILabel()
        wordmark.text = "T4XSUITE"
        wordmark.font = .systemFont(ofSize: 16, weight: .heavy)
        wordmark.textColor = T4xTheme.gold
        wordmark.translatesAutoresizingMaskIntoConstraints = false

        statusDot.backgroundColor = T4xTheme.emerald
        statusDot.layer.cornerRadius = 4.5
        statusDot.translatesAutoresizingMaskIntoConstraints = false

        brandPill.addSubview(logo)
        brandPill.addSubview(wordmark)
        brandPill.addSubview(statusDot)

        // Browser URL + action toolbar matching the web UI (IMG_2320)
        browserChrome.axis = .vertical
        browserChrome.spacing = 7
        browserChrome.translatesAutoresizingMaskIntoConstraints = false
        headerBar.addSubview(browserChrome)

        let urlRow = UIStackView()
        urlRow.axis = .horizontal
        urlRow.spacing = 8
        urlRow.alignment = .center

        let urlWrap = UIView()
        urlWrap.backgroundColor = T4xTheme.surface
        urlWrap.layer.cornerRadius = 18
        urlWrap.layer.borderWidth = 1
        urlWrap.layer.borderColor = T4xTheme.border.cgColor
        urlWrap.translatesAutoresizingMaskIntoConstraints = false

        let searchIcon = UIImageView(image: UIImage(
            systemName: "magnifyingglass",
            withConfiguration: UIImage.SymbolConfiguration(pointSize: 14, weight: .semibold)
        ))
        searchIcon.tintColor = T4xTheme.gold
        searchIcon.translatesAutoresizingMaskIntoConstraints = false

        urlField.backgroundColor = .clear
        urlField.textColor = T4xTheme.text
        urlField.tintColor = T4xTheme.gold
        urlField.font = .systemFont(ofSize: 14)
        urlField.attributedPlaceholder = NSAttributedString(
            string: "Search or enter URL",
            attributes: [.foregroundColor: T4xTheme.muted]
        )
        urlField.autocapitalizationType = .none
        urlField.autocorrectionType = .no
        urlField.keyboardType = .URL
        urlField.returnKeyType = .go
        urlField.clearButtonMode = .whileEditing
        urlField.delegate = self
        urlField.translatesAutoresizingMaskIntoConstraints = false

        urlWrap.addSubview(searchIcon)
        urlWrap.addSubview(urlField)

        NSLayoutConstraint.activate([
            urlWrap.heightAnchor.constraint(equalToConstant: 40),
            searchIcon.leadingAnchor.constraint(equalTo: urlWrap.leadingAnchor, constant: 13),
            searchIcon.centerYAnchor.constraint(equalTo: urlWrap.centerYAnchor),
            searchIcon.widthAnchor.constraint(equalToConstant: 16),
            urlField.leadingAnchor.constraint(equalTo: searchIcon.trailingAnchor, constant: 8),
            urlField.trailingAnchor.constraint(equalTo: urlWrap.trailingAnchor, constant: -10),
            urlField.topAnchor.constraint(equalTo: urlWrap.topAnchor),
            urlField.bottomAnchor.constraint(equalTo: urlWrap.bottomAnchor)
        ])

        let goBtn = UIButton(type: .system)
        goBtn.setTitle("Go", for: .normal)
        goBtn.setTitleColor(T4xTheme.bg, for: .normal)
        goBtn.backgroundColor = T4xTheme.gold
        goBtn.titleLabel?.font = .systemFont(ofSize: 14, weight: .bold)
        goBtn.layer.cornerRadius = 18
        goBtn.addTarget(self, action: #selector(submitUrl), for: .touchUpInside)
        goBtn.translatesAutoresizingMaskIntoConstraints = false

        urlRow.addArrangedSubview(urlWrap)
        urlRow.addArrangedSubview(goBtn)

        let actionRow = UIStackView()
        actionRow.axis = .horizontal
        actionRow.spacing = 6
        actionRow.alignment = .center

        let leftTools = UIStackView()
        leftTools.axis = .horizontal
        leftTools.spacing = 6
        leftTools.alignment = .center

        engineBtn.backgroundColor = T4xTheme.surface
        engineBtn.layer.cornerRadius = 14
        engineBtn.layer.borderWidth = 1
        engineBtn.layer.borderColor = T4xTheme.border.cgColor
        engineBtn.titleLabel?.font = .systemFont(ofSize: 12, weight: .heavy)
        engineBtn.addTarget(self, action: #selector(cycleEngine), for: .touchUpInside)
        engineBtn.translatesAutoresizingMaskIntoConstraints = false

        let gridBtn = makeCompactIconPill("square.grid.2x2", action: #selector(openQuickSample))
        let reloadBtn = makeCompactIconPill("arrow.clockwise", action: #selector(reloadPage))

        leftTools.addArrangedSubview(engineBtn)
        leftTools.addArrangedSubview(gridBtn)
        leftTools.addArrangedSubview(reloadBtn)

        let spacer = UIView()
        spacer.setContentHuggingPriority(.defaultLow, for: .horizontal)

        let rightTools = UIStackView()
        rightTools.axis = .horizontal
        rightTools.spacing = 6
        rightTools.alignment = .center

        let sourceBtn = UIButton(type: .system)
        sourceBtn.setTitle("Source", for: .normal)
        sourceBtn.setTitleColor(T4xTheme.text, for: .normal)
        sourceBtn.titleLabel?.font = .systemFont(ofSize: 12, weight: .semibold)
        sourceBtn.addTarget(self, action: #selector(showSource), for: .touchUpInside)
        sourceBtn.translatesAutoresizingMaskIntoConstraints = false

        mobileToggleBtn.setTitle("Mobile", for: .normal)
        mobileToggleBtn.setTitleColor(T4xTheme.text, for: .normal)
        mobileToggleBtn.backgroundColor = T4xTheme.surfaceAlt
        mobileToggleBtn.titleLabel?.font = .systemFont(ofSize: 12, weight: .semibold)
        mobileToggleBtn.layer.cornerRadius = 14
        mobileToggleBtn.layer.borderWidth = 1
        mobileToggleBtn.layer.borderColor = T4xTheme.border.cgColor
        mobileToggleBtn.addTarget(self, action: #selector(toggleDesktopMode), for: .touchUpInside)
        mobileToggleBtn.translatesAutoresizingMaskIntoConstraints = false

        let clearBtn = UIButton(type: .system)
        clearBtn.setTitle("Clear 🔥", for: .normal)
        clearBtn.setTitleColor(T4xTheme.gold, for: .normal)
        clearBtn.backgroundColor = T4xTheme.surface
        clearBtn.titleLabel?.font = .systemFont(ofSize: 12, weight: .semibold)
        clearBtn.layer.cornerRadius = 14
        clearBtn.layer.borderWidth = 1
        clearBtn.layer.borderColor = T4xTheme.gold.withAlphaComponent(0.6).cgColor
        clearBtn.addTarget(self, action: #selector(clearBrowserData), for: .touchUpInside)
        clearBtn.translatesAutoresizingMaskIntoConstraints = false

        rightTools.addArrangedSubview(sourceBtn)
        rightTools.addArrangedSubview(mobileToggleBtn)
        rightTools.addArrangedSubview(clearBtn)

        actionRow.addArrangedSubview(leftTools)
        actionRow.addArrangedSubview(spacer)
        actionRow.addArrangedSubview(rightTools)

        browserChrome.addArrangedSubview(urlRow)
        browserChrome.addArrangedSubview(actionRow)

        progressBar.trackTintColor = .clear
        progressBar.progressTintColor = T4xTheme.gold
        progressBar.isHidden = true
        progressBar.translatesAutoresizingMaskIntoConstraints = false
        headerBar.addSubview(progressBar)

        browserChromeHeightConstraint = browserChrome.heightAnchor.constraint(equalToConstant: 79)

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

            browserChrome.topAnchor.constraint(equalTo: brandPill.bottomAnchor, constant: 8),
            browserChrome.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 12),
            browserChrome.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -12),
            browserChrome.bottomAnchor.constraint(equalTo: headerBar.bottomAnchor, constant: -6),
            browserChromeHeightConstraint,

            goBtn.widthAnchor.constraint(equalToConstant: 54),
            goBtn.heightAnchor.constraint(equalToConstant: 40),
            actionRow.heightAnchor.constraint(equalToConstant: 32),

            engineBtn.widthAnchor.constraint(equalToConstant: 44),
            engineBtn.heightAnchor.constraint(equalToConstant: 30),
            gridBtn.widthAnchor.constraint(equalToConstant: 34),
            gridBtn.heightAnchor.constraint(equalToConstant: 30),
            reloadBtn.widthAnchor.constraint(equalToConstant: 34),
            reloadBtn.heightAnchor.constraint(equalToConstant: 30),
            sourceBtn.widthAnchor.constraint(equalToConstant: 50),
            sourceBtn.heightAnchor.constraint(equalToConstant: 30),
            mobileToggleBtn.widthAnchor.constraint(equalToConstant: 62),
            mobileToggleBtn.heightAnchor.constraint(equalToConstant: 30),
            clearBtn.widthAnchor.constraint(equalToConstant: 68),
            clearBtn.heightAnchor.constraint(equalToConstant: 30),

            progressBar.leadingAnchor.constraint(equalTo: headerBar.leadingAnchor),
            progressBar.trailingAnchor.constraint(equalTo: headerBar.trailingAnchor),
            progressBar.bottomAnchor.constraint(equalTo: headerBar.bottomAnchor),
            progressBar.heightAnchor.constraint(equalToConstant: 2)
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

        browserPanel.backgroundColor = T4xTheme.bg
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
        proxyPanel.onSendToRepeater = { [weak self] rec in
            self?.repeaterPanel.loadRecord(rec)
            self?.switchTab(.repeater)
        }
        historyPanel.onSelectRecord = openInspector
        historyPanel.onExportJSON = shareJSON

        NSLayoutConstraint.activate([
            contentContainer.topAnchor.constraint(equalTo: headerBar.bottomAnchor),
            contentContainer.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            contentContainer.trailingAnchor.constraint(equalTo: view.trailingAnchor)
        ])
    }

    /// Native T4X BROWSER welcome screen matching IMG_2320 with instant 0ms rendering (never black).
    private func setupHeroView() {
        heroView.backgroundColor = T4xTheme.bg
        heroView.translatesAutoresizingMaskIntoConstraints = false
        browserPanel.addSubview(heroView)

        let stack = UIStackView()
        stack.axis = .vertical
        stack.alignment = .center
        stack.spacing = 16
        stack.translatesAutoresizingMaskIntoConstraints = false
        heroView.addSubview(stack)

        let globeBox = UIView()
        globeBox.backgroundColor = T4xTheme.surface
        globeBox.layer.cornerRadius = 22
        globeBox.layer.borderWidth = 1
        globeBox.layer.borderColor = T4xTheme.gold.withAlphaComponent(0.32).cgColor
        globeBox.translatesAutoresizingMaskIntoConstraints = false

        let globeIcon = UIImageView(image: UIImage(
            systemName: "globe",
            withConfiguration: UIImage.SymbolConfiguration(pointSize: 34, weight: .light)
        ))
        globeIcon.tintColor = T4xTheme.gold
        globeIcon.translatesAutoresizingMaskIntoConstraints = false
        globeBox.addSubview(globeIcon)

        let titleLabel = UILabel()
        titleLabel.text = "T4X BROWSER"
        titleLabel.font = .systemFont(ofSize: 22, weight: .heavy)
        titleLabel.textColor = T4xTheme.text
        titleLabel.textAlignment = .center

        let subLabel = UILabel()
        subLabel.text = "Private · Intercept-Ready · Non-Root"
        subLabel.font = .systemFont(ofSize: 13, weight: .medium)
        subLabel.textColor = T4xTheme.muted
        subLabel.textAlignment = .center

        let titleGroup = UIStackView(arrangedSubviews: [titleLabel, subLabel])
        titleGroup.axis = .vertical
        titleGroup.spacing = 5
        titleGroup.alignment = .center

        let centerSearchWrap = UIView()
        centerSearchWrap.backgroundColor = T4xTheme.surface
        centerSearchWrap.layer.cornerRadius = 18
        centerSearchWrap.layer.borderWidth = 1
        centerSearchWrap.layer.borderColor = T4xTheme.border.cgColor
        centerSearchWrap.translatesAutoresizingMaskIntoConstraints = false

        let centerIcon = UIImageView(image: UIImage(
            systemName: "magnifyingglass",
            withConfiguration: UIImage.SymbolConfiguration(pointSize: 15, weight: .regular)
        ))
        centerIcon.tintColor = T4xTheme.muted
        centerIcon.translatesAutoresizingMaskIntoConstraints = false

        heroSearchField.backgroundColor = .clear
        heroSearchField.textColor = T4xTheme.text
        heroSearchField.tintColor = T4xTheme.gold
        heroSearchField.font = .systemFont(ofSize: 14)
        heroSearchField.attributedPlaceholder = NSAttributedString(
            string: "Tap anywhere to search or enter URL...",
            attributes: [.foregroundColor: T4xTheme.muted]
        )
        heroSearchField.autocapitalizationType = .none
        heroSearchField.autocorrectionType = .no
        heroSearchField.keyboardType = .URL
        heroSearchField.returnKeyType = .go
        heroSearchField.delegate = self
        heroSearchField.translatesAutoresizingMaskIntoConstraints = false

        centerSearchWrap.addSubview(centerIcon)
        centerSearchWrap.addSubview(heroSearchField)

        let pillsRow = UIStackView(arrangedSubviews: [
            makeStatusPill("JS Engine Ready", dotColor: T4xTheme.muted),
            makeStatusPill("TriggerTap v7.2.3", dotColor: T4xTheme.emerald)
        ])
        pillsRow.axis = .horizontal
        pillsRow.spacing = 10

        stack.addArrangedSubview(globeBox)
        stack.addArrangedSubview(titleGroup)
        stack.addArrangedSubview(centerSearchWrap)
        stack.addArrangedSubview(pillsRow)

        NSLayoutConstraint.activate([
            heroView.topAnchor.constraint(equalTo: browserPanel.topAnchor),
            heroView.leadingAnchor.constraint(equalTo: browserPanel.leadingAnchor),
            heroView.trailingAnchor.constraint(equalTo: browserPanel.trailingAnchor),
            heroView.bottomAnchor.constraint(equalTo: browserPanel.bottomAnchor),

            stack.centerYAnchor.constraint(equalTo: heroView.centerYAnchor, constant: -24),
            stack.leadingAnchor.constraint(equalTo: heroView.leadingAnchor, constant: 20),
            stack.trailingAnchor.constraint(equalTo: heroView.trailingAnchor, constant: -20),

            globeBox.widthAnchor.constraint(equalToConstant: 78),
            globeBox.heightAnchor.constraint(equalToConstant: 78),
            globeIcon.centerXAnchor.constraint(equalTo: globeBox.centerXAnchor),
            globeIcon.centerYAnchor.constraint(equalTo: globeBox.centerYAnchor),

            centerSearchWrap.widthAnchor.constraint(equalTo: stack.widthAnchor),
            centerSearchWrap.heightAnchor.constraint(equalToConstant: 50),
            centerIcon.leadingAnchor.constraint(equalTo: centerSearchWrap.leadingAnchor, constant: 16),
            centerIcon.centerYAnchor.constraint(equalTo: centerSearchWrap.centerYAnchor),
            centerIcon.widthAnchor.constraint(equalToConstant: 18),
            heroSearchField.leadingAnchor.constraint(equalTo: centerIcon.trailingAnchor, constant: 10),
            heroSearchField.trailingAnchor.constraint(equalTo: centerSearchWrap.trailingAnchor, constant: -14),
            heroSearchField.topAnchor.constraint(equalTo: centerSearchWrap.topAnchor),
            heroSearchField.bottomAnchor.constraint(equalTo: centerSearchWrap.bottomAnchor)
        ])
    }

    private func setupErrorBanner() {
        errorBanner.backgroundColor = UIColor(red: 0.25, green: 0.07, blue: 0.09, alpha: 0.96)
        errorBanner.layer.cornerRadius = 12
        errorBanner.layer.borderWidth = 1
        errorBanner.layer.borderColor = T4xTheme.crimson.withAlphaComponent(0.6).cgColor
        errorBanner.isHidden = true
        errorBanner.translatesAutoresizingMaskIntoConstraints = false
        browserPanel.addSubview(errorBanner)

        errorLabel.font = .systemFont(ofSize: 12, weight: .medium)
        errorLabel.textColor = .white
        errorLabel.numberOfLines = 2
        errorLabel.translatesAutoresizingMaskIntoConstraints = false

        let retryBtn = UIButton(type: .system)
        retryBtn.setTitle("Retry", for: .normal)
        retryBtn.setTitleColor(T4xTheme.gold, for: .normal)
        retryBtn.titleLabel?.font = .systemFont(ofSize: 12, weight: .bold)
        retryBtn.addTarget(self, action: #selector(reloadPage), for: .touchUpInside)
        retryBtn.translatesAutoresizingMaskIntoConstraints = false

        errorBanner.addSubview(errorLabel)
        errorBanner.addSubview(retryBtn)

        NSLayoutConstraint.activate([
            errorBanner.topAnchor.constraint(equalTo: browserPanel.topAnchor, constant: 10),
            errorBanner.leadingAnchor.constraint(equalTo: browserPanel.leadingAnchor, constant: 12),
            errorBanner.trailingAnchor.constraint(equalTo: browserPanel.trailingAnchor, constant: -12),

            errorLabel.topAnchor.constraint(equalTo: errorBanner.topAnchor, constant: 10),
            errorLabel.bottomAnchor.constraint(equalTo: errorBanner.bottomAnchor, constant: -10),
            errorLabel.leadingAnchor.constraint(equalTo: errorBanner.leadingAnchor, constant: 12),
            errorLabel.trailingAnchor.constraint(equalTo: retryBtn.leadingAnchor, constant: -8),

            retryBtn.centerYAnchor.constraint(equalTo: errorBanner.centerYAnchor),
            retryBtn.trailingAnchor.constraint(equalTo: errorBanner.trailingAnchor, constant: -12),
            retryBtn.widthAnchor.constraint(equalToConstant: 46)
        ])
    }

    private func setupBottomBar() {
        bottomBar.backgroundColor = T4xTheme.surface.withAlphaComponent(0.96)
        bottomBar.layer.cornerRadius = 24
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
                withConfiguration: UIImage.SymbolConfiguration(pointSize: 13.5, weight: .semibold)
            )
            var attr = AttributeContainer()
            attr.font = UIFont.systemFont(ofSize: 9.5, weight: .semibold)
            cfg.attributedTitle = AttributedString(tab.title, attributes: attr)
            cfg.baseForegroundColor = T4xTheme.muted
            cfg.contentInsets = NSDirectionalEdgeInsets(top: 4, leading: 2, bottom: 4, trailing: 2)

            let btn = UIButton(configuration: cfg)
            btn.tag = tab.rawValue
            btn.layer.cornerRadius = 18
            btn.addTarget(self, action: #selector(tabTapped(_:)), for: .touchUpInside)
            tabButtons.append(btn)
            stack.addArrangedSubview(btn)
        }

        NSLayoutConstraint.activate([
            contentContainer.bottomAnchor.constraint(equalTo: bottomBar.topAnchor, constant: -6),
            bottomBar.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 10),
            bottomBar.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -10),
            bottomBar.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -4),
            bottomBar.heightAnchor.constraint(equalToConstant: 58),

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
        badgeCenterY = ttBadge.centerYAnchor.constraint(equalTo: bottomBar.topAnchor, constant: -44)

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
        TrafficStore.shared.onPausedChange = { [weak self] in
            DispatchQueue.main.async {
                guard let self else { return }
                let count = TrafficStore.shared.pausedQueue.count
                if let proxyBtn = self.tabButtons.first(where: { $0.tag == AppTab.proxy.rawValue }) {
                    var cfg = proxyBtn.configuration
                    var attr = AttributeContainer()
                    attr.font = UIFont.systemFont(ofSize: 9.5, weight: .semibold)
                    cfg?.attributedTitle = AttributedString(count > 0 ? "Proxy (\(count))" : "Proxy", attributes: attr)
                    proxyBtn.configuration = cfg
                }
                self.proxyPanel.refreshPausedOnly()
            }
        }
        TrafficStore.shared.onInterceptFlagsChange = { [weak self] in
            DispatchQueue.main.async {
                self?.syncInterceptFlagsToWebView()
            }
        }
    }

    private func syncInterceptFlagsToWebView() {
        let reqFlag = TrafficStore.shared.interceptRequests ? "true" : "false"
        let resFlag = TrafficStore.shared.interceptResponses ? "true" : "false"
        let js = "window.__T4X_INTERCEPT_REQ__=\(reqFlag);window.__T4X_INTERCEPT_RES__=\(resFlag);"
        liveWebView?.evaluateJavaScript(js, completionHandler: nil)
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

    private func makeCompactIconPill(_ symbol: String, action: Selector) -> UIButton {
        let b = UIButton(type: .system)
        let cfg = UIImage.SymbolConfiguration(pointSize: 12.5, weight: .semibold)
        b.setImage(UIImage(systemName: symbol, withConfiguration: cfg), for: .normal)
        b.tintColor = T4xTheme.text
        b.backgroundColor = T4xTheme.surface
        b.layer.cornerRadius = 14
        b.layer.borderWidth = 1
        b.layer.borderColor = T4xTheme.border.cgColor
        b.addTarget(self, action: action, for: .touchUpInside)
        b.translatesAutoresizingMaskIntoConstraints = false
        return b
    }

    private func makeStatusPill(_ text: String, dotColor: UIColor) -> UIView {
        let pill = UIView()
        pill.backgroundColor = T4xTheme.surface
        pill.layer.cornerRadius = 14
        pill.layer.borderWidth = 1
        pill.layer.borderColor = T4xTheme.border.cgColor
        pill.translatesAutoresizingMaskIntoConstraints = false

        let dot = UIView()
        dot.backgroundColor = dotColor
        dot.layer.cornerRadius = 3.5
        dot.translatesAutoresizingMaskIntoConstraints = false

        let lbl = UILabel()
        lbl.text = text
        lbl.font = .systemFont(ofSize: 11.5, weight: .semibold)
        lbl.textColor = T4xTheme.muted
        lbl.translatesAutoresizingMaskIntoConstraints = false

        pill.addSubview(dot)
        pill.addSubview(lbl)

        NSLayoutConstraint.activate([
            pill.heightAnchor.constraint(equalToConstant: 28),
            dot.leadingAnchor.constraint(equalTo: pill.leadingAnchor, constant: 10),
            dot.centerYAnchor.constraint(equalTo: pill.centerYAnchor),
            dot.widthAnchor.constraint(equalToConstant: 7),
            dot.heightAnchor.constraint(equalToConstant: 7),
            lbl.leadingAnchor.constraint(equalTo: dot.trailingAnchor, constant: 7),
            lbl.trailingAnchor.constraint(equalTo: pill.trailingAnchor, constant: -10),
            lbl.centerYAnchor.constraint(equalTo: pill.centerYAnchor)
        ])
        return pill
    }

    private func updateEngineButton() {
        let eng = engines[engineIndex]
        engineBtn.setTitle("• \(eng.badge)", for: .normal)
        engineBtn.setTitleColor(eng.color, for: .normal)
    }

    private func showHeroState() {
        hasLoadedPage = false
        heroView.isHidden = false
        liveWebView.isHidden = true
        errorBanner.isHidden = true
        progressBar.isHidden = true
    }

    private func showWebState() {
        hasLoadedPage = true
        heroView.isHidden = true
        liveWebView.isHidden = false
        errorBanner.isHidden = true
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
        browserChromeHeightConstraint.constant = isBrowser ? 79 : 0
        progressBar.isHidden = !isBrowser || !hasLoadedPage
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

    private func navigate(to rawInput: String) {
        let raw = rawInput.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !raw.isEmpty else { return }
        let eng = engines[engineIndex]
        let target: URL?
        if raw.hasPrefix("http://") || raw.hasPrefix("https://") {
            target = URL(string: raw)
        } else if raw.contains(".") && !raw.contains(" ") {
            target = URL(string: "https://" + raw)
        } else if let encoded = raw.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) {
            target = URL(string: eng.baseUrl + encoded)
        } else {
            target = nil
        }
        guard let url = target else { return }
        urlField.text = url.absoluteString
        heroSearchField.text = ""
        lastSubmittedUrl = url
        showWebState()
        liveWebView.load(URLRequest(url: url))
    }

    // MARK: - Actions
    @objc private func tabTapped(_ sender: UIButton) {
        if let tab = AppTab(rawValue: sender.tag) {
            switchTab(tab)
        }
    }

    @objc private func cycleEngine() {
        engineIndex = (engineIndex + 1) % engines.count
        updateEngineButton()
    }

    @objc private func openQuickSample() {
        navigate(to: "https://example.com")
    }

    @objc private func reloadPage() {
        errorBanner.isHidden = true
        if hasLoadedPage {
            if let u = liveWebView.url, u.scheme?.hasPrefix("http") == true {
                liveWebView.reload()
            } else if let last = lastSubmittedUrl {
                liveWebView.load(URLRequest(url: last))
            }
        }
    }

    @objc private func showSource() {
        guard hasLoadedPage else {
            let alert = UIAlertController(title: "Page Source", message: "Load a website first to inspect its HTML source.", preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: "OK", style: .default))
            present(alert, animated: true)
            return
        }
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
        if hasLoadedPage, let u = liveWebView.url, u.scheme?.hasPrefix("http") == true {
            liveWebView.reload()
        }
    }

    @objc private func clearBrowserData() {
        let types = WKWebsiteDataStore.allWebsiteDataTypes()
        WKWebsiteDataStore.default().removeData(ofTypes: types, modifiedSince: Date(timeIntervalSince1970: 0)) { [weak self] in
            guard let self else { return }
            self.pendingIngestItems.removeAll()
            self.urlField.text = ""
            self.heroSearchField.text = ""
            self.lastSubmittedUrl = nil
            TrafficStore.shared.resolveAllPaused(action: "drop")
            TrafficStore.shared.clear()
            self.showHeroState()
        }
    }

    @objc private func submitUrl() {
        urlField.resignFirstResponder()
        heroSearchField.resignFirstResponder()
        let text = (urlField.text?.isEmpty == false ? urlField.text : heroSearchField.text) ?? ""
        navigate(to: text)
    }

    func textFieldShouldReturn(_ textField: UITextField) -> Bool {
        textField.resignFirstResponder()
        navigate(to: textField.text ?? "")
        return true
    }

    @objc private func toggleTriggerTap() {
        guard hasLoadedPage else {
            let alert = UIAlertController(
                title: "TriggerTap v7.2.3",
                message: "Open any http/https website first, then tap TT to launch the overlay.",
                preferredStyle: .alert
            )
            alert.addAction(UIAlertAction(title: "OK", style: .default))
            present(alert, animated: true)
            return
        }
        let js = "(function(){var c=window.__TT_ANDROID_CTRL__;return (c&&typeof c.toggleHud==='function')?c.toggleHud():'missing';})();"
        liveWebView.evaluateJavaScript(js) { [weak self] result, _ in
            guard let self else { return }
            let state = (result as? String)?.trimmingCharacters(in: CharacterSet(charactersIn: "\"")) ?? ""
            if state == "shown" {
                self.hudOpenedByUser = true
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
                    message: "Wait for the page to finish loading, then tap TT to launch the overlay.",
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
        if message.name == "t4xBridge" {
            guard let dict = message.body as? [String: Any],
                  let rec = TrafficStore.parseBridgePayload(dict) else { return }
            TrafficStore.shared.add(rec)
            return
        }
        if message.name == "t4xIntercept" {
            guard let dict = message.body as? [String: Any],
                  let id = dict["id"] as? String,
                  let kind = dict["kind"] as? String,
                  let method = dict["method"] as? String,
                  let url = dict["url"] as? String else { return }
            let status = dict["status"] as? Int ?? 0
            let rawText = dict["rawText"] as? String ?? ""
            let item = PausedInterceptItem(
                id: id,
                kind: kind,
                method: method,
                url: url,
                status: status,
                rawText: rawText
            ) { [weak self] action, edited in
                DispatchQueue.main.async {
                    guard let self else { return }
                    let args: [String: Any] = [
                        "id": id,
                        "action": action,
                        "edited": edited ?? rawText
                    ]
                    guard let data = try? JSONSerialization.data(withJSONObject: args, options: []),
                          let json = String(data: data, encoding: .utf8) else { return }
                    let js = "(function(a){if(typeof window.__T4X_RESOLVE_INTERCEPT__==='function')window.__T4X_RESOLVE_INTERCEPT__(a.id,a.action,a.edited);})(\(json));"
                    self.liveWebView.evaluateJavaScript(js, completionHandler: nil)
                }
            }
            TrafficStore.shared.enqueuePaused(item)
        }
    }

    // MARK: - WKNavigationDelegate
    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        guard webView === liveWebView else { return }
        errorBanner.isHidden = true
        if let s = webView.url?.absoluteString, s.hasPrefix("http") {
            urlField.text = s
            showWebState()
        }
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        guard webView === liveWebView, let s = webView.url?.absoluteString, s.hasPrefix("http") else { return }
        urlField.text = s
        errorBanner.isHidden = true
        progressBar.isHidden = true
        syncInterceptFlagsToWebView()
        if hudOpenedByUser {
            webView.evaluateJavaScript(
                "(function(){var c=window.__TT_ANDROID_CTRL__;if(c&&!c._userClosed&&typeof c.showHud==='function')c.showHud();})();",
                completionHandler: nil
            )
            scheduleIngestFlush(immediate: true)
        }
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        guard webView === liveWebView else { return }
        let nsErr = error as NSError
        if nsErr.code == NSURLErrorCancelled { return }
        errorLabel.text = "Failed to load: \(error.localizedDescription)"
        errorBanner.isHidden = false
        progressBar.isHidden = true
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        guard webView === liveWebView else { return }
        let nsErr = error as NSError
        if nsErr.code == NSURLErrorCancelled { return }
        errorLabel.text = "Page error: \(error.localizedDescription)"
        errorBanner.isHidden = false
        progressBar.isHidden = true
    }

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        if webView === liveWebView, let last = lastSubmittedUrl, hasLoadedPage {
            webView.load(URLRequest(url: last))
        } else if webView === hubWebView {
            loadHub()
        }
    }
}
