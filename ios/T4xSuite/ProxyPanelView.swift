import UIKit

final class ProxyPanelView: UIView, UITableViewDataSource, UITableViewDelegate, UITextViewDelegate {
    private let seg = UISegmentedControl(items: ["Config", "Intercept (0)", "Sitemap"])
    private let configContainer = UIView()
    private let interceptContainer = UIView()
    private let sitemapContainer = UIView()

    private let captureSwitch = UISwitch()
    private let reqIntSwitch = UISwitch()
    private let resIntSwitch = UISwitch()
    private let reqIntSwitch2 = UISwitch()
    private let resIntSwitch2 = UISwitch()
    private let pausedCountLabel = UILabel()
    private let liveCountLabel = UILabel()

    private let liveTable = TrafficListPanelView(isProxyMode: true)
    private let interceptScroll = UIScrollView()
    private let interceptStack = UIStackView()
    private let emptyInterceptLabel = UILabel()
    private let sitemapTable = UITableView()
    private var sitemapData: [(host: String, items: [TrafficRecord])] = []

    var onSelectRecord: ((TrafficRecord) -> Void)? {
        didSet { liveTable.onSelectRecord = onSelectRecord }
    }
    var onExportJSON: ((String) -> Void)? {
        didSet { liveTable.onExportJSON = onExportJSON }
    }
    var onSendToRepeater: ((TrafficRecord) -> Void)?

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = T4xTheme.bg
        setupLayout()
        refresh()
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    private func setupLayout() {
        seg.selectedSegmentIndex = 0
        seg.backgroundColor = T4xTheme.surface
        seg.selectedSegmentTintColor = T4xTheme.gold
        seg.setTitleTextAttributes([.foregroundColor: T4xTheme.muted, .font: UIFont.systemFont(ofSize: 12, weight: .semibold)], for: .normal)
        seg.setTitleTextAttributes([.foregroundColor: T4xTheme.bg, .font: UIFont.systemFont(ofSize: 12, weight: .bold)], for: .selected)
        seg.addTarget(self, action: #selector(segChanged), for: .valueChanged)
        seg.translatesAutoresizingMaskIntoConstraints = false
        addSubview(seg)

        for c in [configContainer, interceptContainer, sitemapContainer] {
            c.backgroundColor = T4xTheme.bg
            c.translatesAutoresizingMaskIntoConstraints = false
            addSubview(c)
            NSLayoutConstraint.activate([
                c.topAnchor.constraint(equalTo: seg.bottomAnchor, constant: 8),
                c.leadingAnchor.constraint(equalTo: leadingAnchor),
                c.trailingAnchor.constraint(equalTo: trailingAnchor),
                c.bottomAnchor.constraint(equalTo: bottomAnchor)
            ])
        }

        setupConfigTab()
        setupInterceptTab()
        setupSitemapTab()
        applySegment()
    }

    private func setupConfigTab() {
        let card = UIView()
        card.backgroundColor = T4xTheme.surface
        card.layer.cornerRadius = 14
        card.layer.borderWidth = 1
        card.layer.borderColor = T4xTheme.border.cgColor
        card.translatesAutoresizingMaskIntoConstraints = false
        configContainer.addSubview(card)

        liveCountLabel.font = .monospacedSystemFont(ofSize: 11, weight: .semibold)
        liveCountLabel.textColor = T4xTheme.emerald
        liveCountLabel.translatesAutoresizingMaskIntoConstraints = false

        pausedCountLabel.font = .monospacedSystemFont(ofSize: 11, weight: .bold)
        pausedCountLabel.textColor = T4xTheme.gold
        pausedCountLabel.translatesAutoresizingMaskIntoConstraints = false

        captureSwitch.onTintColor = T4xTheme.emerald
        captureSwitch.addTarget(self, action: #selector(captureToggled(_:)), for: .valueChanged)

        reqIntSwitch.onTintColor = T4xTheme.gold
        reqIntSwitch.addTarget(self, action: #selector(reqIntToggled(_:)), for: .valueChanged)

        resIntSwitch.onTintColor = T4xTheme.cyan
        resIntSwitch.addTarget(self, action: #selector(resIntToggled(_:)), for: .valueChanged)

        let row1 = makeSwitchRow("Live Capture (HTTP / WS / SSE)", toggle: captureSwitch)
        let row2 = makeSwitchRow("Request Intercept (Edit & Forward)", toggle: reqIntSwitch)
        let row3 = makeSwitchRow("Response Intercept (Edit & Forward)", toggle: resIntSwitch)

        let statusRow = UIStackView(arrangedSubviews: [liveCountLabel, pausedCountLabel])
        statusRow.axis = .horizontal
        statusRow.distribution = .equalSpacing
        statusRow.translatesAutoresizingMaskIntoConstraints = false

        let stack = UIStackView(arrangedSubviews: [statusRow, row1, row2, row3])
        stack.axis = .vertical
        stack.spacing = 8
        stack.translatesAutoresizingMaskIntoConstraints = false
        card.addSubview(stack)

        liveTable.translatesAutoresizingMaskIntoConstraints = false
        configContainer.addSubview(liveTable)

        NSLayoutConstraint.activate([
            seg.topAnchor.constraint(equalTo: topAnchor, constant: 8),
            seg.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 12),
            seg.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -12),
            seg.heightAnchor.constraint(equalToConstant: 32),

            card.topAnchor.constraint(equalTo: configContainer.topAnchor),
            card.leadingAnchor.constraint(equalTo: configContainer.leadingAnchor, constant: 12),
            card.trailingAnchor.constraint(equalTo: configContainer.trailingAnchor, constant: -12),

            stack.topAnchor.constraint(equalTo: card.topAnchor, constant: 12),
            stack.bottomAnchor.constraint(equalTo: card.bottomAnchor, constant: -12),
            stack.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 12),
            stack.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -12),

            liveTable.topAnchor.constraint(equalTo: card.bottomAnchor, constant: 6),
            liveTable.leadingAnchor.constraint(equalTo: configContainer.leadingAnchor),
            liveTable.trailingAnchor.constraint(equalTo: configContainer.trailingAnchor),
            liveTable.bottomAnchor.constraint(equalTo: configContainer.bottomAnchor)
        ])
    }

    private func setupInterceptTab() {
        let bar = UIView()
        bar.backgroundColor = T4xTheme.surface
        bar.layer.cornerRadius = 12
        bar.layer.borderWidth = 1
        bar.layer.borderColor = T4xTheme.border.cgColor
        bar.translatesAutoresizingMaskIntoConstraints = false
        interceptContainer.addSubview(bar)

        reqIntSwitch2.onTintColor = T4xTheme.gold
        reqIntSwitch2.addTarget(self, action: #selector(reqIntToggled(_:)), for: .valueChanged)
        resIntSwitch2.onTintColor = T4xTheme.cyan
        resIntSwitch2.addTarget(self, action: #selector(resIntToggled(_:)), for: .valueChanged)

        let reqRow = makeSwitchRow("Intercept Requests", toggle: reqIntSwitch2)
        let resRow = makeSwitchRow("Intercept Responses", toggle: resIntSwitch2)

        let dropAllBtn = UIButton(type: .system)
        dropAllBtn.setTitle("Drop All", for: .normal)
        dropAllBtn.setTitleColor(T4xTheme.crimson, for: .normal)
        dropAllBtn.backgroundColor = T4xTheme.crimson.withAlphaComponent(0.14)
        dropAllBtn.layer.cornerRadius = 10
        dropAllBtn.titleLabel?.font = .systemFont(ofSize: 12, weight: .bold)
        dropAllBtn.addTarget(self, action: #selector(dropAllTapped), for: .touchUpInside)

        let fwdAllBtn = UIButton(type: .system)
        fwdAllBtn.setTitle("Forward All", for: .normal)
        fwdAllBtn.setTitleColor(T4xTheme.bg, for: .normal)
        fwdAllBtn.backgroundColor = T4xTheme.gold
        fwdAllBtn.layer.cornerRadius = 10
        fwdAllBtn.titleLabel?.font = .systemFont(ofSize: 12, weight: .bold)
        fwdAllBtn.addTarget(self, action: #selector(forwardAllTapped), for: .touchUpInside)

        let btnRow = UIStackView(arrangedSubviews: [dropAllBtn, fwdAllBtn])
        btnRow.axis = .horizontal
        btnRow.spacing = 8
        btnRow.distribution = .fillEqually

        let barStack = UIStackView(arrangedSubviews: [reqRow, resRow, btnRow])
        barStack.axis = .vertical
        barStack.spacing = 8
        barStack.translatesAutoresizingMaskIntoConstraints = false
        bar.addSubview(barStack)

        interceptScroll.keyboardDismissMode = .interactive
        interceptScroll.translatesAutoresizingMaskIntoConstraints = false
        interceptContainer.addSubview(interceptScroll)

        interceptStack.axis = .vertical
        interceptStack.spacing = 10
        interceptStack.translatesAutoresizingMaskIntoConstraints = false
        interceptScroll.addSubview(interceptStack)

        emptyInterceptLabel.text = "No paused requests or responses.\nTurn on Request or Response Intercept above, then browse a site or send from Repeater to edit and Forward/Drop."
        emptyInterceptLabel.font = .systemFont(ofSize: 13)
        emptyInterceptLabel.textColor = T4xTheme.muted
        emptyInterceptLabel.textAlignment = .center
        emptyInterceptLabel.numberOfLines = 0
        emptyInterceptLabel.translatesAutoresizingMaskIntoConstraints = false
        interceptContainer.addSubview(emptyInterceptLabel)

        NSLayoutConstraint.activate([
            bar.topAnchor.constraint(equalTo: interceptContainer.topAnchor),
            bar.leadingAnchor.constraint(equalTo: interceptContainer.leadingAnchor, constant: 12),
            bar.trailingAnchor.constraint(equalTo: interceptContainer.trailingAnchor, constant: -12),

            barStack.topAnchor.constraint(equalTo: bar.topAnchor, constant: 10),
            barStack.bottomAnchor.constraint(equalTo: bar.bottomAnchor, constant: -10),
            barStack.leadingAnchor.constraint(equalTo: bar.leadingAnchor, constant: 12),
            barStack.trailingAnchor.constraint(equalTo: bar.trailingAnchor, constant: -12),

            dropAllBtn.heightAnchor.constraint(equalToConstant: 34),
            fwdAllBtn.heightAnchor.constraint(equalToConstant: 34),

            interceptScroll.topAnchor.constraint(equalTo: bar.bottomAnchor, constant: 10),
            interceptScroll.leadingAnchor.constraint(equalTo: interceptContainer.leadingAnchor),
            interceptScroll.trailingAnchor.constraint(equalTo: interceptContainer.trailingAnchor),
            interceptScroll.bottomAnchor.constraint(equalTo: interceptContainer.bottomAnchor),

            interceptStack.topAnchor.constraint(equalTo: interceptScroll.contentLayoutGuide.topAnchor),
            interceptStack.bottomAnchor.constraint(equalTo: interceptScroll.contentLayoutGuide.bottomAnchor, constant: -20),
            interceptStack.leadingAnchor.constraint(equalTo: interceptScroll.frameLayoutGuide.leadingAnchor, constant: 12),
            interceptStack.trailingAnchor.constraint(equalTo: interceptScroll.frameLayoutGuide.trailingAnchor, constant: -12),

            emptyInterceptLabel.centerXAnchor.constraint(equalTo: interceptScroll.centerXAnchor),
            emptyInterceptLabel.centerYAnchor.constraint(equalTo: interceptScroll.centerYAnchor),
            emptyInterceptLabel.leadingAnchor.constraint(equalTo: interceptContainer.leadingAnchor, constant: 28),
            emptyInterceptLabel.trailingAnchor.constraint(equalTo: interceptContainer.trailingAnchor, constant: -28)
        ])
    }

    private func setupSitemapTab() {
        sitemapTable.backgroundColor = .clear
        sitemapTable.separatorStyle = .none
        sitemapTable.dataSource = self
        sitemapTable.delegate = self
        sitemapTable.register(FlowCell.self, forCellReuseIdentifier: FlowCell.reuseId)
        sitemapTable.translatesAutoresizingMaskIntoConstraints = false
        sitemapContainer.addSubview(sitemapTable)

        NSLayoutConstraint.activate([
            sitemapTable.topAnchor.constraint(equalTo: sitemapContainer.topAnchor),
            sitemapTable.leadingAnchor.constraint(equalTo: sitemapContainer.leadingAnchor),
            sitemapTable.trailingAnchor.constraint(equalTo: sitemapContainer.trailingAnchor),
            sitemapTable.bottomAnchor.constraint(equalTo: sitemapContainer.bottomAnchor)
        ])
    }

    private func makeSwitchRow(_ title: String, toggle: UISwitch) -> UIStackView {
        let lbl = UILabel()
        lbl.text = title
        lbl.font = .systemFont(ofSize: 12.5, weight: .semibold)
        lbl.textColor = T4xTheme.text
        toggle.transform = CGAffineTransform(scaleX: 0.82, y: 0.82)
        let row = UIStackView(arrangedSubviews: [lbl, toggle])
        row.axis = .horizontal
        row.alignment = .center
        row.distribution = .equalSpacing
        return row
    }

    private func applySegment() {
        configContainer.isHidden = (seg.selectedSegmentIndex != 0)
        interceptContainer.isHidden = (seg.selectedSegmentIndex != 1)
        sitemapContainer.isHidden = (seg.selectedSegmentIndex != 2)
    }

    @objc private func segChanged() {
        applySegment()
        refresh()
    }

    @objc private func captureToggled(_ sender: UISwitch) {
        TrafficStore.shared.captureEnabled = sender.isOn
        TrafficStore.shared.onChange?()
    }

    @objc private func reqIntToggled(_ sender: UISwitch) {
        TrafficStore.shared.interceptRequests = sender.isOn
        syncSwitches()
    }

    @objc private func resIntToggled(_ sender: UISwitch) {
        TrafficStore.shared.interceptResponses = sender.isOn
        syncSwitches()
    }

    @objc private func dropAllTapped() {
        TrafficStore.shared.resolveAllPaused(action: "drop")
    }

    @objc private func forwardAllTapped() {
        TrafficStore.shared.resolveAllPaused(action: "forward")
    }

    private func syncSwitches() {
        let store = TrafficStore.shared
        captureSwitch.isOn = store.captureEnabled
        reqIntSwitch.isOn = store.interceptRequests
        resIntSwitch.isOn = store.interceptResponses
        reqIntSwitch2.isOn = store.interceptRequests
        resIntSwitch2.isOn = store.interceptResponses
    }

    func refresh() {
        let store = TrafficStore.shared
        syncSwitches()
        let pCount = store.pausedQueue.count
        seg.setTitle("Intercept (\(pCount))", forSegmentAt: 1)
        liveCountLabel.text = "\(store.records.count) CAPTURED · \(store.captureEnabled ? "LIVE" : "PAUSED")"
        pausedCountLabel.text = "\(pCount) PAUSED"

        if seg.selectedSegmentIndex == 0 {
            liveTable.refresh()
        } else if seg.selectedSegmentIndex == 1 {
            rebuildInterceptCards()
        } else {
            sitemapData = store.sitemapGroups()
            sitemapTable.reloadData()
        }
    }

    func refreshPausedOnly() {
        let pCount = TrafficStore.shared.pausedQueue.count
        seg.setTitle("Intercept (\(pCount))", forSegmentAt: 1)
        pausedCountLabel.text = "\(pCount) PAUSED"
        if seg.selectedSegmentIndex == 1 {
            rebuildInterceptCards()
        }
    }

    private func rebuildInterceptCards() {
        for v in interceptStack.arrangedSubviews {
            interceptStack.removeArrangedSubview(v)
            v.removeFromSuperview()
        }
        let queue = TrafficStore.shared.pausedQueue
        emptyInterceptLabel.isHidden = !queue.isEmpty

        for item in queue.prefix(6) {
            let isResp = (item.kind == "response")
            let card = UIView()
            card.backgroundColor = T4xTheme.surface
            card.layer.cornerRadius = 14
            card.layer.borderWidth = 1
            card.layer.borderColor = (isResp ? T4xTheme.cyan : T4xTheme.gold).withAlphaComponent(0.6).cgColor

            let badge = UILabel()
            badge.text = isResp ? " RESPONSE \(item.status) " : " REQUEST \(item.method) "
            badge.font = .monospacedSystemFont(ofSize: 10, weight: .bold)
            badge.textColor = isResp ? T4xTheme.cyan : T4xTheme.gold
            badge.backgroundColor = (isResp ? T4xTheme.cyan : T4xTheme.gold).withAlphaComponent(0.16)
            badge.layer.cornerRadius = 6
            badge.layer.masksToBounds = true

            let dropBtn = ActionIdButton(itemId: item.id, actionName: "drop")
            dropBtn.setTitle("Drop", for: .normal)
            dropBtn.setTitleColor(T4xTheme.crimson, for: .normal)
            dropBtn.backgroundColor = T4xTheme.crimson.withAlphaComponent(0.14)
            dropBtn.titleLabel?.font = .systemFont(ofSize: 12, weight: .bold)
            dropBtn.layer.cornerRadius = 8
            dropBtn.addTarget(self, action: #selector(cardActionTapped(_:)), for: .touchUpInside)

            let fwdBtn = ActionIdButton(itemId: item.id, actionName: "forward")
            fwdBtn.setTitle("Forward", for: .normal)
            fwdBtn.setTitleColor(T4xTheme.bg, for: .normal)
            fwdBtn.backgroundColor = T4xTheme.gold
            fwdBtn.titleLabel?.font = .systemFont(ofSize: 12, weight: .bold)
            fwdBtn.layer.cornerRadius = 8
            fwdBtn.addTarget(self, action: #selector(cardActionTapped(_:)), for: .touchUpInside)

            let topRow = UIStackView(arrangedSubviews: [badge, UIView(), dropBtn, fwdBtn])
            topRow.axis = .horizontal
            topRow.spacing = 6
            topRow.alignment = .center

            let urlLbl = UILabel()
            urlLbl.text = item.url
            urlLbl.font = .monospacedSystemFont(ofSize: 11, weight: .medium)
            urlLbl.textColor = isResp ? T4xTheme.cyan : T4xTheme.gold
            urlLbl.numberOfLines = 2

            let editor = ItemTextView(itemId: item.id)
            editor.backgroundColor = T4xTheme.bg
            editor.textColor = T4xTheme.text
            editor.tintColor = T4xTheme.gold
            editor.font = .monospacedSystemFont(ofSize: 11.5, weight: .regular)
            editor.autocapitalizationType = .none
            editor.autocorrectionType = .no
            editor.layer.cornerRadius = 10
            editor.layer.borderWidth = 1
            editor.layer.borderColor = T4xTheme.border.cgColor
            editor.text = item.rawText
            editor.delegate = self

            let vStack = UIStackView(arrangedSubviews: [topRow, urlLbl, editor])
            vStack.axis = .vertical
            vStack.spacing = 8
            vStack.translatesAutoresizingMaskIntoConstraints = false
            card.addSubview(vStack)

            NSLayoutConstraint.activate([
                vStack.topAnchor.constraint(equalTo: card.topAnchor, constant: 10),
                vStack.bottomAnchor.constraint(equalTo: card.bottomAnchor, constant: -10),
                vStack.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 10),
                vStack.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -10),
                dropBtn.widthAnchor.constraint(equalToConstant: 56),
                dropBtn.heightAnchor.constraint(equalToConstant: 28),
                fwdBtn.widthAnchor.constraint(equalToConstant: 70),
                fwdBtn.heightAnchor.constraint(equalToConstant: 28),
                editor.heightAnchor.constraint(equalToConstant: 140)
            ])
            interceptStack.addArrangedSubview(card)
        }
    }

    @objc private func cardActionTapped(_ sender: ActionIdButton) {
        TrafficStore.shared.resolvePaused(id: sender.itemId, action: sender.actionName, edited: nil)
    }

    func textViewDidChange(_ textView: UITextView) {
        if let tv = textView as? ItemTextView {
            TrafficStore.shared.updatePausedDraft(id: tv.itemId, text: tv.text ?? "")
        }
    }

    // MARK: - Sitemap Table
    func numberOfSections(in tableView: UITableView) -> Int { sitemapData.count }

    func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int {
        sitemapData[section].items.count
    }

    func tableView(_ tableView: UITableView, titleForHeaderInSection section: Int) -> String? {
        "\(sitemapData[section].host) (\(sitemapData[section].items.count))"
    }

    func tableView(_ tableView: UITableView, willDisplayHeaderView view: UIView, forSection section: Int) {
        if let header = view as? UITableViewHeaderFooterView {
            header.textLabel?.textColor = T4xTheme.gold
            header.textLabel?.font = .monospacedSystemFont(ofSize: 12, weight: .bold)
            header.contentView.backgroundColor = T4xTheme.bg
        }
    }

    func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        guard let cell = tableView.dequeueReusableCell(withIdentifier: FlowCell.reuseId, for: indexPath) as? FlowCell else {
            return UITableViewCell()
        }
        cell.configure(with: sitemapData[indexPath.section].items[indexPath.row])
        return cell
    }

    func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        let rec = sitemapData[indexPath.section].items[indexPath.row]
        onSendToRepeater?(rec)
    }
}

private final class ActionIdButton: UIButton {
    let itemId: String
    let actionName: String
    init(itemId: String, actionName: String) {
        self.itemId = itemId
        self.actionName = actionName
        super.init(frame: .zero)
    }
    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }
}

private final class ItemTextView: UITextView {
    let itemId: String
    init(itemId: String) {
        self.itemId = itemId
        super.init(frame: .zero, textContainer: nil)
    }
    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }
}
