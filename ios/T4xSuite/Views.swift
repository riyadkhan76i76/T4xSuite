import UIKit

enum T4xTheme {
    static let bg = UIColor(red: 0.031, green: 0.039, blue: 0.055, alpha: 1.0)
    static let surface = UIColor(red: 0.071, green: 0.090, blue: 0.125, alpha: 1.0)
    static let surfaceAlt = UIColor(red: 0.098, green: 0.122, blue: 0.165, alpha: 1.0)
    static let border = UIColor(white: 1.0, alpha: 0.12)
    static let gold = UIColor(red: 0.839, green: 0.710, blue: 0.427, alpha: 1.0)
    static let goldSoft = UIColor(red: 0.839, green: 0.710, blue: 0.427, alpha: 0.18)
    static let crimson = UIColor(red: 0.863, green: 0.149, blue: 0.149, alpha: 1.0)
    static let emerald = UIColor(red: 0.204, green: 0.827, blue: 0.600, alpha: 1.0)
    static let amber = UIColor(red: 0.961, green: 0.620, blue: 0.043, alpha: 1.0)
    static let cyan = UIColor(red: 0.220, green: 0.741, blue: 0.973, alpha: 1.0)
    static let text = UIColor(red: 0.949, green: 0.957, blue: 0.969, alpha: 1.0)
    static let muted = UIColor(red: 0.620, green: 0.675, blue: 0.745, alpha: 1.0)
}

final class FlowCell: UITableViewCell {
    static let reuseId = "FlowCell"

    private let methodLabel = UILabel()
    private let statusLabel = UILabel()
    private let hostLabel = UILabel()
    private let pathLabel = UILabel()
    private let metaLabel = UILabel()

    override init(style: UITableViewCell.CellStyle, reuseIdentifier: String?) {
        super.init(style: style, reuseIdentifier: reuseIdentifier)
        backgroundColor = .clear
        selectionStyle = .none

        let card = UIView()
        card.backgroundColor = T4xTheme.surface
        card.layer.cornerRadius = 12
        card.layer.borderWidth = 1
        card.layer.borderColor = T4xTheme.border.cgColor
        card.translatesAutoresizingMaskIntoConstraints = false
        contentView.addSubview(card)

        methodLabel.font = .monospacedSystemFont(ofSize: 10, weight: .bold)
        methodLabel.textAlignment = .center
        methodLabel.layer.cornerRadius = 6
        methodLabel.layer.masksToBounds = true
        methodLabel.translatesAutoresizingMaskIntoConstraints = false

        statusLabel.font = .monospacedSystemFont(ofSize: 11, weight: .bold)
        statusLabel.translatesAutoresizingMaskIntoConstraints = false

        hostLabel.font = .systemFont(ofSize: 12, weight: .semibold)
        hostLabel.textColor = T4xTheme.text
        hostLabel.lineBreakMode = .byTruncatingMiddle
        hostLabel.translatesAutoresizingMaskIntoConstraints = false

        pathLabel.font = .monospacedSystemFont(ofSize: 11, weight: .regular)
        pathLabel.textColor = T4xTheme.muted
        pathLabel.lineBreakMode = .byTruncatingTail
        pathLabel.translatesAutoresizingMaskIntoConstraints = false

        metaLabel.font = .monospacedSystemFont(ofSize: 10, weight: .medium)
        metaLabel.textColor = T4xTheme.muted
        metaLabel.translatesAutoresizingMaskIntoConstraints = false

        card.addSubview(methodLabel)
        card.addSubview(statusLabel)
        card.addSubview(hostLabel)
        card.addSubview(pathLabel)
        card.addSubview(metaLabel)

        NSLayoutConstraint.activate([
            card.topAnchor.constraint(equalTo: contentView.topAnchor, constant: 4),
            card.bottomAnchor.constraint(equalTo: contentView.bottomAnchor, constant: -4),
            card.leadingAnchor.constraint(equalTo: contentView.leadingAnchor, constant: 12),
            card.trailingAnchor.constraint(equalTo: contentView.trailingAnchor, constant: -12),

            methodLabel.topAnchor.constraint(equalTo: card.topAnchor, constant: 10),
            methodLabel.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 10),
            methodLabel.widthAnchor.constraint(greaterThanOrEqualToConstant: 46),
            methodLabel.heightAnchor.constraint(equalToConstant: 20),

            statusLabel.centerYAnchor.constraint(equalTo: methodLabel.centerYAnchor),
            statusLabel.leadingAnchor.constraint(equalTo: methodLabel.trailingAnchor, constant: 8),

            metaLabel.centerYAnchor.constraint(equalTo: methodLabel.centerYAnchor),
            metaLabel.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -10),

            hostLabel.topAnchor.constraint(equalTo: methodLabel.bottomAnchor, constant: 6),
            hostLabel.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 10),
            hostLabel.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -10),

            pathLabel.topAnchor.constraint(equalTo: hostLabel.bottomAnchor, constant: 2),
            pathLabel.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 10),
            pathLabel.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -10),
            pathLabel.bottomAnchor.constraint(equalTo: card.bottomAnchor, constant: -10)
        ])
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func configure(with record: TrafficRecord) {
        methodLabel.text = " \(record.method) "
        switch record.transport {
        case .ws:
            methodLabel.backgroundColor = T4xTheme.cyan.withAlphaComponent(0.2)
            methodLabel.textColor = T4xTheme.cyan
        case .sse:
            methodLabel.backgroundColor = T4xTheme.amber.withAlphaComponent(0.2)
            methodLabel.textColor = T4xTheme.amber
        case .http:
            if record.method == "POST" || record.method == "PUT" || record.method == "PATCH" {
                methodLabel.backgroundColor = T4xTheme.goldSoft
                methodLabel.textColor = T4xTheme.gold
            } else {
                methodLabel.backgroundColor = T4xTheme.emerald.withAlphaComponent(0.18)
                methodLabel.textColor = T4xTheme.emerald
            }
        }

        if record.status >= 200 && record.status < 300 {
            statusLabel.textColor = T4xTheme.emerald
            statusLabel.text = "\(record.status)"
        } else if record.status >= 300 && record.status < 400 {
            statusLabel.textColor = T4xTheme.amber
            statusLabel.text = "\(record.status)"
        } else if record.status >= 400 {
            statusLabel.textColor = T4xTheme.crimson
            statusLabel.text = "\(record.status)"
        } else {
            statusLabel.textColor = T4xTheme.muted
            statusLabel.text = record.transport == .ws ? "WS" : "—"
        }

        hostLabel.text = record.host
        pathLabel.text = record.pathAndQuery
        if record.transport == .ws && !record.direction.isEmpty {
            metaLabel.text = record.direction
        } else if record.durationMs > 0 {
            metaLabel.text = "\(record.transport.rawValue) · \(record.durationMs)ms"
        } else {
            metaLabel.text = record.transport.rawValue
        }
    }
}

final class InspectorViewController: UIViewController {
    private let record: TrafficRecord
    private let onSendToRepeater: (TrafficRecord) -> Void

    init(record: TrafficRecord, onSendToRepeater: @escaping (TrafficRecord) -> Void) {
        self.record = record
        self.onSendToRepeater = onSendToRepeater
        super.init(nibName: nil, bundle: nil)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = T4xTheme.bg
        title = "\(record.method) · \(record.status > 0 ? String(record.status) : record.transport.rawValue)"

        let closeBtn = UIBarButtonItem(title: "Close", style: .done, target: self, action: #selector(closeTapped))
        closeBtn.tintColor = T4xTheme.gold
        navigationItem.leftBarButtonItem = closeBtn

        let copyBtn = UIBarButtonItem(title: "cURL", style: .plain, target: self, action: #selector(copyCurl))
        copyBtn.tintColor = T4xTheme.emerald
        navigationItem.rightBarButtonItem = copyBtn

        let textView = UITextView()
        textView.backgroundColor = T4xTheme.surface
        textView.textColor = T4xTheme.text
        textView.font = .monospacedSystemFont(ofSize: 12, weight: .regular)
        textView.isEditable = false
        textView.layer.cornerRadius = 12
        textView.layer.borderWidth = 1
        textView.layer.borderColor = T4xTheme.border.cgColor
        textView.textContainerInset = UIEdgeInsets(top: 12, left: 10, bottom: 12, right: 10)
        textView.translatesAutoresizingMaskIntoConstraints = false

        var sections: [String] = []
        sections.append("=== ENDPOINT ===\n\(record.method) \(record.url)\nTransport: \(record.transport.rawValue) | Status: \(record.status) | Duration: \(record.durationMs)ms\nMIME: \(record.mimeType.isEmpty ? "n/a" : record.mimeType)")
        if !record.direction.isEmpty {
            sections.append("=== DIRECTION ===\n\(record.direction)")
        }
        if !record.requestHeaders.isEmpty {
            sections.append("=== REQUEST HEADERS ===\n\(record.requestHeaders)")
        }
        if !record.requestBody.isEmpty {
            sections.append("=== REQUEST BODY ===\n\(record.requestBody)")
        }
        if !record.responseHeaders.isEmpty {
            sections.append("=== RESPONSE HEADERS ===\n\(record.responseHeaders)")
        }
        sections.append("=== RESPONSE BODY ===\n\(record.responseBody.isEmpty ? "(empty)" : record.responseBody)")
        textView.text = sections.joined(separator: "\n\n")

        let repeatBtn = UIButton(type: .system)
        repeatBtn.setTitle("Send to Repeater", for: .normal)
        repeatBtn.setTitleColor(T4xTheme.bg, for: .normal)
        repeatBtn.backgroundColor = T4xTheme.gold
        repeatBtn.titleLabel?.font = .systemFont(ofSize: 14, weight: .bold)
        repeatBtn.layer.cornerRadius = 12
        repeatBtn.addTarget(self, action: #selector(sendToRepeater), for: .touchUpInside)
        repeatBtn.translatesAutoresizingMaskIntoConstraints = false

        view.addSubview(textView)
        view.addSubview(repeatBtn)

        NSLayoutConstraint.activate([
            textView.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 12),
            textView.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 12),
            textView.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -12),
            textView.bottomAnchor.constraint(equalTo: repeatBtn.topAnchor, constant: -12),

            repeatBtn.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 12),
            repeatBtn.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -12),
            repeatBtn.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -12),
            repeatBtn.heightAnchor.constraint(equalToConstant: 44)
        ])
    }

    @objc private func closeTapped() {
        dismiss(animated: true)
    }

    @objc private func copyCurl() {
        UIPasteboard.general.string = record.toCurl()
        let alert = UIAlertController(title: "Copied", message: "cURL command copied to clipboard.", preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "OK", style: .default))
        present(alert, animated: true)
    }

    @objc private func sendToRepeater() {
        dismiss(animated: true) { [onSendToRepeater, record] in
            onSendToRepeater(record)
        }
    }
}

final class SourceViewController: UIViewController {
    private let sourceText: String
    private let pageUrl: String

    init(pageUrl: String, sourceText: String) {
        self.pageUrl = pageUrl
        self.sourceText = sourceText
        super.init(nibName: nil, bundle: nil)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = T4xTheme.bg
        title = "Page Source"

        let closeBtn = UIBarButtonItem(title: "Close", style: .done, target: self, action: #selector(closeTapped))
        closeBtn.tintColor = T4xTheme.gold
        navigationItem.leftBarButtonItem = closeBtn

        let copyBtn = UIBarButtonItem(title: "Copy", style: .plain, target: self, action: #selector(copySource))
        copyBtn.tintColor = T4xTheme.emerald
        navigationItem.rightBarButtonItem = copyBtn

        let label = UILabel()
        label.text = pageUrl
        label.font = .monospacedSystemFont(ofSize: 11, weight: .medium)
        label.textColor = T4xTheme.gold
        label.lineBreakMode = .byTruncatingMiddle
        label.translatesAutoresizingMaskIntoConstraints = false

        let tv = UITextView()
        tv.backgroundColor = T4xTheme.surface
        tv.textColor = T4xTheme.text
        tv.font = .monospacedSystemFont(ofSize: 11, weight: .regular)
        tv.isEditable = false
        tv.text = sourceText
        tv.layer.cornerRadius = 12
        tv.layer.borderWidth = 1
        tv.layer.borderColor = T4xTheme.border.cgColor
        tv.translatesAutoresizingMaskIntoConstraints = false

        view.addSubview(label)
        view.addSubview(tv)

        NSLayoutConstraint.activate([
            label.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 10),
            label.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 12),
            label.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -12),

            tv.topAnchor.constraint(equalTo: label.bottomAnchor, constant: 8),
            tv.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 12),
            tv.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -12),
            tv.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -12)
        ])
    }

    @objc private func closeTapped() {
        dismiss(animated: true)
    }

    @objc private func copySource() {
        UIPasteboard.general.string = sourceText
        let alert = UIAlertController(title: "Copied", message: "HTML source copied.", preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "OK", style: .default))
        present(alert, animated: true)
    }
}

final class TrafficListPanelView: UIView, UITableViewDataSource, UITableViewDelegate, UITextFieldDelegate {
    private let isProxyMode: Bool
    private var visibleRecords: [TrafficRecord] = []
    private var currentFilter: TrafficFilter = .all

    var onSelectRecord: ((TrafficRecord) -> Void)?
    var onExportJSON: ((String) -> Void)?

    private let titleLabel = UILabel()
    private let countLabel = UILabel()
    private let captureToggle = UISwitch()
    private let searchField = UITextField()
    private let filterSeg = UISegmentedControl(items: ["All", "HTTP", "WebSocket", "SSE"])
    private let tableView = UITableView()
    private let emptyLabel = UILabel()

    init(isProxyMode: Bool) {
        self.isProxyMode = isProxyMode
        super.init(frame: .zero)
        backgroundColor = T4xTheme.bg
        setupViews()
        refresh()
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    private func setupViews() {
        let header = UIView()
        header.backgroundColor = T4xTheme.surface
        header.layer.cornerRadius = 14
        header.layer.borderWidth = 1
        header.layer.borderColor = T4xTheme.border.cgColor
        header.translatesAutoresizingMaskIntoConstraints = false

        titleLabel.text = isProxyMode ? "Proxy Capture" : "Traffic History"
        titleLabel.font = .systemFont(ofSize: 16, weight: .bold)
        titleLabel.textColor = T4xTheme.gold
        titleLabel.translatesAutoresizingMaskIntoConstraints = false

        countLabel.font = .monospacedSystemFont(ofSize: 11, weight: .semibold)
        countLabel.textColor = T4xTheme.muted
        countLabel.translatesAutoresizingMaskIntoConstraints = false

        let clearBtn = UIButton(type: .system)
        clearBtn.setTitle("Clear", for: .normal)
        clearBtn.setTitleColor(T4xTheme.crimson, for: .normal)
        clearBtn.titleLabel?.font = .systemFont(ofSize: 12, weight: .semibold)
        clearBtn.addTarget(self, action: #selector(clearTapped), for: .touchUpInside)
        clearBtn.translatesAutoresizingMaskIntoConstraints = false

        let exportBtn = UIButton(type: .system)
        exportBtn.setTitle("Export", for: .normal)
        exportBtn.setTitleColor(T4xTheme.emerald, for: .normal)
        exportBtn.titleLabel?.font = .systemFont(ofSize: 12, weight: .semibold)
        exportBtn.addTarget(self, action: #selector(exportTapped), for: .touchUpInside)
        exportBtn.translatesAutoresizingMaskIntoConstraints = false

        captureToggle.onTintColor = T4xTheme.emerald
        captureToggle.isOn = TrafficStore.shared.captureEnabled
        captureToggle.addTarget(self, action: #selector(toggleCapture), for: .valueChanged)
        captureToggle.translatesAutoresizingMaskIntoConstraints = false

        header.addSubview(titleLabel)
        header.addSubview(countLabel)
        header.addSubview(exportBtn)
        header.addSubview(clearBtn)
        header.addSubview(captureToggle)

        searchField.backgroundColor = T4xTheme.surface
        searchField.textColor = T4xTheme.text
        searchField.tintColor = T4xTheme.gold
        searchField.font = .systemFont(ofSize: 13)
        searchField.attributedPlaceholder = NSAttributedString(
            string: "Search URL, method, status, body...",
            attributes: [.foregroundColor: T4xTheme.muted]
        )
        searchField.layer.cornerRadius = 10
        searchField.layer.borderWidth = 1
        searchField.layer.borderColor = T4xTheme.border.cgColor
        searchField.autocapitalizationType = .none
        searchField.autocorrectionType = .no
        searchField.clearButtonMode = .whileEditing
        searchField.leftView = UIView(frame: CGRect(x: 0, y: 0, width: 10, height: 1))
        searchField.leftViewMode = .always
        searchField.addTarget(self, action: #selector(searchChanged), for: .editingChanged)
        searchField.delegate = self
        searchField.translatesAutoresizingMaskIntoConstraints = false

        filterSeg.selectedSegmentIndex = 0
        filterSeg.backgroundColor = T4xTheme.surface
        filterSeg.selectedSegmentTintColor = T4xTheme.gold
        filterSeg.setTitleTextAttributes([.foregroundColor: T4xTheme.muted, .font: UIFont.systemFont(ofSize: 11, weight: .semibold)], for: .normal)
        filterSeg.setTitleTextAttributes([.foregroundColor: T4xTheme.bg, .font: UIFont.systemFont(ofSize: 11, weight: .bold)], for: .selected)
        filterSeg.addTarget(self, action: #selector(filterChanged), for: .valueChanged)
        filterSeg.translatesAutoresizingMaskIntoConstraints = false

        tableView.backgroundColor = .clear
        tableView.separatorStyle = .none
        tableView.dataSource = self
        tableView.delegate = self
        tableView.register(FlowCell.self, forCellReuseIdentifier: FlowCell.reuseId)
        tableView.translatesAutoresizingMaskIntoConstraints = false

        emptyLabel.text = isProxyMode
            ? "Browse any site in the Browser tab.\nLive HTTP, HTTPS, WebSocket & SSE flows appear here automatically."
            : "No captured requests yet.\nOpen a site in Browser to start recording."
        emptyLabel.font = .systemFont(ofSize: 13)
        emptyLabel.textColor = T4xTheme.muted
        emptyLabel.textAlignment = .center
        emptyLabel.numberOfLines = 0
        emptyLabel.translatesAutoresizingMaskIntoConstraints = false

        addSubview(header)
        addSubview(searchField)
        addSubview(filterSeg)
        addSubview(tableView)
        addSubview(emptyLabel)

        captureToggle.isHidden = !isProxyMode

        NSLayoutConstraint.activate([
            header.topAnchor.constraint(equalTo: topAnchor, constant: 10),
            header.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 12),
            header.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -12),
            header.heightAnchor.constraint(equalToConstant: 54),

            titleLabel.leadingAnchor.constraint(equalTo: header.leadingAnchor, constant: 12),
            titleLabel.topAnchor.constraint(equalTo: header.topAnchor, constant: 9),

            countLabel.leadingAnchor.constraint(equalTo: header.leadingAnchor, constant: 12),
            countLabel.topAnchor.constraint(equalTo: titleLabel.bottomAnchor, constant: 1),

            captureToggle.trailingAnchor.constraint(equalTo: header.trailingAnchor, constant: -10),
            captureToggle.centerYAnchor.constraint(equalTo: header.centerYAnchor),

            clearBtn.trailingAnchor.constraint(equalTo: isProxyMode ? captureToggle.leadingAnchor : header.trailingAnchor, constant: -12),
            clearBtn.centerYAnchor.constraint(equalTo: header.centerYAnchor),

            exportBtn.trailingAnchor.constraint(equalTo: clearBtn.leadingAnchor, constant: -12),
            exportBtn.centerYAnchor.constraint(equalTo: header.centerYAnchor),

            searchField.topAnchor.constraint(equalTo: header.bottomAnchor, constant: 8),
            searchField.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 12),
            searchField.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -12),
            searchField.heightAnchor.constraint(equalToConstant: 36),

            filterSeg.topAnchor.constraint(equalTo: searchField.bottomAnchor, constant: 8),
            filterSeg.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 12),
            filterSeg.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -12),
            filterSeg.heightAnchor.constraint(equalToConstant: 30),

            tableView.topAnchor.constraint(equalTo: filterSeg.bottomAnchor, constant: 6),
            tableView.leadingAnchor.constraint(equalTo: leadingAnchor),
            tableView.trailingAnchor.constraint(equalTo: trailingAnchor),
            tableView.bottomAnchor.constraint(equalTo: bottomAnchor),

            emptyLabel.centerXAnchor.constraint(equalTo: tableView.centerXAnchor),
            emptyLabel.centerYAnchor.constraint(equalTo: tableView.centerYAnchor),
            emptyLabel.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 32),
            emptyLabel.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -32)
        ])
    }

    func refresh() {
        captureToggle.isOn = TrafficStore.shared.captureEnabled
        visibleRecords = TrafficStore.shared.filtered(filter: currentFilter, query: searchField.text ?? "")
        let statusText = TrafficStore.shared.captureEnabled ? "LIVE" : "PAUSED"
        countLabel.text = "\(visibleRecords.count) / \(TrafficStore.shared.records.count) captured · \(statusText)"
        emptyLabel.isHidden = !visibleRecords.isEmpty
        tableView.reloadData()
    }

    @objc private func toggleCapture() {
        TrafficStore.shared.captureEnabled = captureToggle.isOn
        TrafficStore.shared.onChange?()
    }

    @objc private func clearTapped() {
        TrafficStore.shared.clear()
    }

    @objc private func exportTapped() {
        onExportJSON?(TrafficStore.shared.exportJSON())
    }

    @objc private func searchChanged() {
        refresh()
    }

    @objc private func filterChanged() {
        currentFilter = TrafficFilter(rawValue: filterSeg.selectedSegmentIndex) ?? .all
        refresh()
    }

    func textFieldShouldReturn(_ textField: UITextField) -> Bool {
        textField.resignFirstResponder()
        return true
    }

    func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int {
        visibleRecords.count
    }

    func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        guard let cell = tableView.dequeueReusableCell(withIdentifier: FlowCell.reuseId, for: indexPath) as? FlowCell else {
            return UITableViewCell()
        }
        cell.configure(with: visibleRecords[indexPath.row])
        return cell
    }

    func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        onSelectRecord?(visibleRecords[indexPath.row])
    }
}

final class RepeaterPanelView: UIView, UITextFieldDelegate {
    private let methods = ["GET", "POST", "PUT", "PATCH", "DELETE"]
    private let methodSeg = UISegmentedControl(items: ["GET", "POST", "PUT", "PATCH", "DELETE"])
    private let urlField = UITextField()
    private let headersView = UITextView()
    private let bodyView = UITextView()
    private let sendBtn = UIButton(type: .system)
    private let statusLabel = UILabel()
    private let responseView = UITextView()

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = T4xTheme.bg
        setupViews()
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    private func setupViews() {
        let scroll = UIScrollView()
        scroll.keyboardDismissMode = .interactive
        scroll.translatesAutoresizingMaskIntoConstraints = false
        addSubview(scroll)

        let stack = UIStackView()
        stack.axis = .vertical
        stack.spacing = 10
        stack.translatesAutoresizingMaskIntoConstraints = false
        scroll.addSubview(stack)

        let header = UILabel()
        header.text = "HTTP Repeater"
        header.font = .systemFont(ofSize: 16, weight: .bold)
        header.textColor = T4xTheme.gold

        methodSeg.selectedSegmentIndex = 0
        methodSeg.backgroundColor = T4xTheme.surface
        methodSeg.selectedSegmentTintColor = T4xTheme.gold
        methodSeg.setTitleTextAttributes([.foregroundColor: T4xTheme.muted, .font: UIFont.systemFont(ofSize: 11, weight: .semibold)], for: .normal)
        methodSeg.setTitleTextAttributes([.foregroundColor: T4xTheme.bg, .font: UIFont.systemFont(ofSize: 11, weight: .bold)], for: .selected)

        urlField.backgroundColor = T4xTheme.surface
        urlField.textColor = T4xTheme.text
        urlField.tintColor = T4xTheme.gold
        urlField.font = .monospacedSystemFont(ofSize: 12, weight: .regular)
        urlField.attributedPlaceholder = NSAttributedString(
            string: "https://example.com/api/...",
            attributes: [.foregroundColor: T4xTheme.muted]
        )
        urlField.layer.cornerRadius = 10
        urlField.layer.borderWidth = 1
        urlField.layer.borderColor = T4xTheme.border.cgColor
        urlField.autocapitalizationType = .none
        urlField.autocorrectionType = .no
        urlField.keyboardType = .URL
        urlField.leftView = UIView(frame: CGRect(x: 0, y: 0, width: 10, height: 1))
        urlField.leftViewMode = .always
        urlField.delegate = self

        let headersLabel = makeSectionLabel("REQUEST HEADERS (Key: Value)")
        styleEditor(headersView, text: "Accept: application/json")

        let bodyLabel = makeSectionLabel("REQUEST BODY")
        styleEditor(bodyView, text: "")

        sendBtn.setTitle("Send Request", for: .normal)
        sendBtn.setTitleColor(T4xTheme.bg, for: .normal)
        sendBtn.backgroundColor = T4xTheme.gold
        sendBtn.titleLabel?.font = .systemFont(ofSize: 14, weight: .bold)
        sendBtn.layer.cornerRadius = 12
        sendBtn.addTarget(self, action: #selector(sendTapped), for: .touchUpInside)

        statusLabel.text = "Ready · Direct native URLSession (no CORS)"
        statusLabel.font = .monospacedSystemFont(ofSize: 11, weight: .semibold)
        statusLabel.textColor = T4xTheme.muted

        styleEditor(responseView, text: "")
        responseView.isEditable = false

        stack.addArrangedSubview(header)
        stack.addArrangedSubview(methodSeg)
        stack.addArrangedSubview(urlField)
        stack.addArrangedSubview(headersLabel)
        stack.addArrangedSubview(headersView)
        stack.addArrangedSubview(bodyLabel)
        stack.addArrangedSubview(bodyView)
        stack.addArrangedSubview(sendBtn)
        stack.addArrangedSubview(statusLabel)
        stack.addArrangedSubview(responseView)

        NSLayoutConstraint.activate([
            scroll.topAnchor.constraint(equalTo: topAnchor),
            scroll.bottomAnchor.constraint(equalTo: bottomAnchor),
            scroll.leadingAnchor.constraint(equalTo: leadingAnchor),
            scroll.trailingAnchor.constraint(equalTo: trailingAnchor),

            stack.topAnchor.constraint(equalTo: scroll.contentLayoutGuide.topAnchor, constant: 12),
            stack.bottomAnchor.constraint(equalTo: scroll.contentLayoutGuide.bottomAnchor, constant: -20),
            stack.leadingAnchor.constraint(equalTo: scroll.frameLayoutGuide.leadingAnchor, constant: 12),
            stack.trailingAnchor.constraint(equalTo: scroll.frameLayoutGuide.trailingAnchor, constant: -12),

            urlField.heightAnchor.constraint(equalToConstant: 40),
            headersView.heightAnchor.constraint(equalToConstant: 92),
            bodyView.heightAnchor.constraint(equalToConstant: 92),
            sendBtn.heightAnchor.constraint(equalToConstant: 44),
            responseView.heightAnchor.constraint(equalToConstant: 240)
        ])
    }

    private func makeSectionLabel(_ text: String) -> UILabel {
        let l = UILabel()
        l.text = text
        l.font = .monospacedSystemFont(ofSize: 10, weight: .bold)
        l.textColor = T4xTheme.muted
        return l
    }

    private func styleEditor(_ tv: UITextView, text: String) {
        tv.backgroundColor = T4xTheme.surface
        tv.textColor = T4xTheme.text
        tv.tintColor = T4xTheme.gold
        tv.font = .monospacedSystemFont(ofSize: 12, weight: .regular)
        tv.autocapitalizationType = .none
        tv.autocorrectionType = .no
        tv.layer.cornerRadius = 10
        tv.layer.borderWidth = 1
        tv.layer.borderColor = T4xTheme.border.cgColor
        tv.textContainerInset = UIEdgeInsets(top: 8, left: 8, bottom: 8, right: 8)
        tv.text = text
    }

    func loadRecord(_ record: TrafficRecord) {
        if let idx = methods.firstIndex(of: record.method.uppercased()) {
            methodSeg.selectedSegmentIndex = idx
        } else {
            methodSeg.selectedSegmentIndex = 0
        }
        urlField.text = record.url
        headersView.text = record.requestHeaders
        bodyView.text = record.requestBody
    }

    @objc private func sendTapped() {
        endEditing(true)
        let rawUrl = (urlField.text ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard let url = URL(string: rawUrl), rawUrl.hasPrefix("http") else {
            statusLabel.text = "Invalid http/https URL"
            statusLabel.textColor = T4xTheme.crimson
            return
        }

        let method = methods[methodSeg.selectedSegmentIndex]
        let rawHeaders = headersView.text ?? ""
        let rawBody = bodyView.text ?? ""

        if TrafficStore.shared.interceptRequests {
            statusLabel.text = "Paused in Proxy → Intercept..."
            statusLabel.textColor = T4xTheme.gold
            let rawReq = TrafficStore.formatRawHttpRequest(method: method, url: rawUrl, headers: rawHeaders, body: rawBody)
            let item = PausedInterceptItem(
                id: "ir-\(UUID().uuidString)",
                kind: "request",
                method: method,
                url: rawUrl,
                status: 0,
                rawText: rawReq
            ) { [weak self] action, edited in
                DispatchQueue.main.async {
                    guard let self else { return }
                    if action == "drop" {
                        self.statusLabel.text = "Request dropped in Proxy"
                        self.statusLabel.textColor = T4xTheme.crimson
                        return
                    }
                    let parsed = TrafficStore.parseRawHttpRequest(edited ?? rawReq, fallbackMethod: method, fallbackUrl: rawUrl)
                    self.executeSend(method: parsed.method, url: url, rawUrl: rawUrl, rawHeaders: parsed.headers, rawBody: parsed.body)
                }
            }
            TrafficStore.shared.enqueuePaused(item)
            return
        }

        executeSend(method: method, url: url, rawUrl: rawUrl, rawHeaders: rawHeaders, rawBody: rawBody)
    }

    private func executeSend(method: String, url: URL, rawUrl: String, rawHeaders: String, rawBody: String) {
        var req = URLRequest(url: url, timeoutInterval: 30)
        req.httpMethod = method

        for line in rawHeaders.components(separatedBy: .newlines) {
            let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
            guard let colon = trimmed.firstIndex(of: ":") else { continue }
            let key = String(trimmed[..<colon]).trimmingCharacters(in: .whitespaces)
            let val = String(trimmed[trimmed.index(after: colon)...]).trimmingCharacters(in: .whitespaces)
            if !key.isEmpty {
                req.setValue(val, forHTTPHeaderField: key)
            }
        }

        if !rawBody.isEmpty && method != "GET" && method != "HEAD" {
            req.httpBody = rawBody.data(using: .utf8)
        }

        statusLabel.text = "Sending \(method)..."
        statusLabel.textColor = T4xTheme.gold
        sendBtn.isEnabled = false

        let start = Date()
        URLSession.shared.dataTask(with: req) { [weak self] data, response, error in
            let elapsed = Int(Date().timeIntervalSince(start) * 1000)
            DispatchQueue.main.async {
                guard let self else { return }
                self.sendBtn.isEnabled = true

                if let error = error {
                    self.statusLabel.text = "ERROR · \(elapsed)ms"
                    self.statusLabel.textColor = T4xTheme.crimson
                    self.responseView.text = error.localizedDescription
                    return
                }

                let http = response as? HTTPURLResponse
                let code = http?.statusCode ?? 0
                let resHeaders = (http?.allHeaderFields ?? [:]).map { "\($0.key): \($0.value)" }.sorted().joined(separator: "\n")
                let bodyText = data.flatMap { String(data: $0, encoding: .utf8) } ?? "(\(data?.count ?? 0) bytes binary)"
                let mime = http?.mimeType ?? ""

                let finalize: (Int, String, String) -> Void = { [weak self] finalCode, finalHeaders, finalBody in
                    guard let self else { return }
                    self.statusLabel.text = "HTTP \(finalCode) · \(elapsed)ms · \(finalBody.utf8.count) bytes"
                    self.statusLabel.textColor = (200..<300).contains(finalCode) ? T4xTheme.emerald : T4xTheme.amber
                    self.responseView.text = "=== HEADERS ===\n\(finalHeaders)\n\n=== BODY ===\n\(finalBody)"
                    let rec = TrafficRecord(
                        id: UUID().uuidString,
                        timestamp: Date(),
                        transport: .http,
                        method: method,
                        url: rawUrl,
                        status: finalCode,
                        durationMs: elapsed,
                        mimeType: mime,
                        requestHeaders: rawHeaders,
                        requestBody: rawBody,
                        responseHeaders: finalHeaders,
                        responseBody: String(finalBody.prefix(65536)),
                        direction: "REPEATER"
                    )
                    TrafficStore.shared.add(rec)
                }

                if TrafficStore.shared.interceptResponses {
                    self.statusLabel.text = "Response paused in Proxy → Intercept..."
                    self.statusLabel.textColor = T4xTheme.cyan
                    let rawResp = TrafficStore.formatRawHttpResponse(status: code, headers: resHeaders, body: bodyText)
                    let item = PausedInterceptItem(
                        id: "irs-\(UUID().uuidString)",
                        kind: "response",
                        method: method,
                        url: rawUrl,
                        status: code,
                        rawText: rawResp
                    ) { [weak self] action, edited in
                        DispatchQueue.main.async {
                            guard let self else { return }
                            if action == "drop" {
                                self.statusLabel.text = "Response dropped in Proxy"
                                self.statusLabel.textColor = T4xTheme.crimson
                                return
                            }
                            let pr = TrafficStore.parseRawHttpResponse(edited ?? rawResp, fallbackStatus: code)
                            finalize(pr.status, pr.headers, pr.body)
                        }
                    }
                    TrafficStore.shared.enqueuePaused(item)
                } else {
                    finalize(code, resHeaders, bodyText)
                }
            }
        }.resume()
    }

    func textFieldShouldReturn(_ textField: UITextField) -> Bool {
        textField.resignFirstResponder()
        return true
    }
}

final class AboutPanelView: UIView {
    private let statsLabel = UILabel()

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = T4xTheme.bg
        setupViews()
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    private func setupViews() {
        let card = UIView()
        card.backgroundColor = T4xTheme.surface
        card.layer.cornerRadius = 18
        card.layer.borderWidth = 1
        card.layer.borderColor = T4xTheme.gold.withAlphaComponent(0.35).cgColor
        card.translatesAutoresizingMaskIntoConstraints = false
        addSubview(card)

        let logoView = UIImageView()
        if let webRoot = Bundle.main.resourceURL?.appendingPathComponent("web/pwa-192x192.png"),
           let img = UIImage(contentsOfFile: webRoot.path) {
            logoView.image = img
        }
        logoView.contentMode = .scaleAspectFit
        logoView.layer.cornerRadius = 18
        logoView.layer.masksToBounds = true
        logoView.translatesAutoresizingMaskIntoConstraints = false

        let title = UILabel()
        title.text = "T4XSUITE iOS"
        title.font = .systemFont(ofSize: 22, weight: .heavy)
        title.textColor = T4xTheme.gold
        title.textAlignment = .center
        title.translatesAutoresizingMaskIntoConstraints = false

        let version = UILabel()
        version.text = "v1.6.0 · TriggerTap v7.2.3 Bundled"
        version.font = .monospacedSystemFont(ofSize: 12, weight: .medium)
        version.textColor = T4xTheme.emerald
        version.textAlignment = .center
        version.translatesAutoresizingMaskIntoConstraints = false

        statsLabel.font = .monospacedSystemFont(ofSize: 12, weight: .semibold)
        statsLabel.textColor = T4xTheme.text
        statsLabel.textAlignment = .center
        statsLabel.numberOfLines = 0
        statsLabel.translatesAutoresizingMaskIntoConstraints = false

        let note = UILabel()
        note.text = "Includes Browser + TriggerTap Overlay, live in-browser HTTP/HTTPS/WebSocket/SSE Proxy & History capture, native URLSession Repeater, and the offline Hub Workbench.\n\nNote: Apple iOS does not permit Android-style system-wide VPN/MITM interception of other apps."
        note.font = .systemFont(ofSize: 13)
        note.textColor = T4xTheme.muted
        note.textAlignment = .center
        note.numberOfLines = 0
        note.translatesAutoresizingMaskIntoConstraints = false

        card.addSubview(logoView)
        card.addSubview(title)
        card.addSubview(version)
        card.addSubview(statsLabel)
        card.addSubview(note)

        NSLayoutConstraint.activate([
            card.centerYAnchor.constraint(equalTo: centerYAnchor),
            card.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 20),
            card.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -20),

            logoView.topAnchor.constraint(equalTo: card.topAnchor, constant: 24),
            logoView.centerXAnchor.constraint(equalTo: card.centerXAnchor),
            logoView.widthAnchor.constraint(equalToConstant: 72),
            logoView.heightAnchor.constraint(equalToConstant: 72),

            title.topAnchor.constraint(equalTo: logoView.bottomAnchor, constant: 14),
            title.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 16),
            title.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -16),

            version.topAnchor.constraint(equalTo: title.bottomAnchor, constant: 4),
            version.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 16),
            version.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -16),

            statsLabel.topAnchor.constraint(equalTo: version.bottomAnchor, constant: 16),
            statsLabel.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 16),
            statsLabel.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -16),

            note.topAnchor.constraint(equalTo: statsLabel.bottomAnchor, constant: 16),
            note.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 20),
            note.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -20),
            note.bottomAnchor.constraint(equalTo: card.bottomAnchor, constant: -24)
        ])
        refresh()
    }

    func refresh() {
        let state = TrafficStore.shared.captureEnabled ? "ACTIVE" : "PAUSED"
        statsLabel.text = "Captured flows: \(TrafficStore.shared.records.count)\nCapture engine: \(state)"
    }
}
