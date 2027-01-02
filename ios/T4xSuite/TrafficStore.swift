import Foundation

enum TrafficTransport: String {
    case http = "HTTP"
    case ws = "WS"
    case sse = "SSE"
}

enum TrafficFilter: Int {
    case all = 0
    case http = 1
    case ws = 2
    case sse = 3
}

struct TrafficRecord {
    let id: String
    let timestamp: Date
    let transport: TrafficTransport
    let method: String
    let url: String
    let status: Int
    let durationMs: Int
    let mimeType: String
    let requestHeaders: String
    let requestBody: String
    let responseHeaders: String
    let responseBody: String
    let direction: String

    var host: String {
        URL(string: url)?.host ?? url
    }

    var pathAndQuery: String {
        guard let comps = URLComponents(string: url) else { return url }
        let p = comps.path.isEmpty ? "/" : comps.path
        if let q = comps.query, !q.isEmpty {
            return "\(p)?\(q)"
        }
        return p
    }

    func toDictionary() -> [String: Any] {
        return [
            "id": id,
            "timestamp": Int64(timestamp.timeIntervalSince1970 * 1000),
            "transport": transport.rawValue,
            "method": method,
            "url": url,
            "status": status,
            "durationMs": durationMs,
            "mimeType": mimeType,
            "requestHeaders": requestHeaders,
            "requestBody": requestBody,
            "responseHeaders": responseHeaders,
            "responseBody": responseBody,
            "direction": direction
        ]
    }

    func toCurl() -> String {
        let escapedUrl = url.replacingOccurrences(of: "'", with: "'\\''")
        var parts = ["curl -i -X \(method) '\(escapedUrl)'"]
        let headerLines = requestHeaders.components(separatedBy: .newlines)
        for line in headerLines {
            let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmed.isEmpty, trimmed.contains(":") {
                let esc = trimmed.replacingOccurrences(of: "'", with: "'\\''")
                parts.append("-H '\(esc)'")
            }
        }
        if !requestBody.isEmpty {
            let esc = requestBody.replacingOccurrences(of: "'", with: "'\\''")
            parts.append("--data-raw '\(esc)'")
        }
        return parts.joined(separator: " \\\n  ")
    }
}

final class TrafficStore {
    static let shared = TrafficStore()

    private let maxRecords = 600
    private(set) var records: [TrafficRecord] = []
    var captureEnabled: Bool = true
    var onChange: (() -> Void)?
    var onNewRecord: ((TrafficRecord) -> Void)?

    private static let timeFormatter: DateFormatter = {
        let f = DateFormatter()
        f.dateFormat = "HH:mm:ss.SSS"
        return f
    }()

    private static let staticAssetRegex: NSRegularExpression? = {
        try? NSRegularExpression(
            pattern: "\\.(?:png|jpe?g|gif|webp|svg|ico|avif|bmp|tiff?|woff2?|ttf|otf|eot|css|map|mp4|webm|mp3|wav|ogg|m4a|wasm)(?:$|[?#])",
            options: [.caseInsensitive]
        )
    }()

    private init() {}

    func add(_ record: TrafficRecord) {
        guard captureEnabled else { return }
        records.insert(record, at: 0)
        if records.count > maxRecords {
            records.removeLast(records.count - maxRecords)
        }
        onNewRecord?(record)
        onChange?()
    }

    static func parseHeadersDict(_ raw: String) -> [String: String] {
        var dict: [String: String] = [:]
        guard !raw.isEmpty else { return dict }
        for line in raw.components(separatedBy: .newlines) {
            guard let colon = line.firstIndex(of: ":") else { continue }
            let key = String(line[..<colon]).trimmingCharacters(in: .whitespaces)
            let val = String(line[line.index(after: colon)...]).trimmingCharacters(in: .whitespaces)
            if !key.isEmpty {
                dict[key] = val
            }
        }
        return dict
    }

    static func isStaticNoise(_ url: String, mime: String, transport: TrafficTransport) -> Bool {
        if transport == .ws || transport == .sse { return false }
        let m = mime.lowercased()
        if m.hasPrefix("image/") || m.hasPrefix("font/") || m.hasPrefix("audio/") || m.hasPrefix("video/") || m.contains("text/css") {
            return true
        }
        guard let regex = staticAssetRegex else { return false }
        let range = NSRange(location: 0, length: (url as NSString).length)
        return regex.firstMatch(in: url, options: [], range: range) != nil
    }

    static func toIngestHistoryItem(_ rec: TrafficRecord) -> [String: Any]? {
        if isStaticNoise(rec.url, mime: rec.mimeType, transport: rec.transport) {
            return nil
        }
        let isWsOut = (rec.transport == .ws && (rec.method == "WS-OUT" || rec.direction == "CLIENT -> SERVER"))
        let isWs = (rec.transport == .ws)
        let isSse = (rec.transport == .sse)

        let src: String
        let kind: String
        let direction: String
        let text: String
        let allowClick: Bool

        if isWs {
            src = "WS"
            if isWsOut {
                kind = "WS-OUT"
                direction = "CLIENT -> SERVER"
                text = rec.requestBody
                allowClick = false
            } else {
                kind = "WS-IN"
                direction = "SERVER -> CLIENT"
                text = rec.responseBody
                allowClick = true
            }
        } else if isSse {
            src = "SSE"
            kind = "SSE"
            direction = "SERVER -> CLIENT"
            text = rec.responseBody
            allowClick = true
        } else {
            src = "HTTP"
            kind = "HTTP"
            direction = "SERVER -> CLIENT"
            text = rec.responseBody
            allowClick = (rec.status > 0)
        }

        let payloadBytes = text.utf8.count
        return [
            "key": rec.id,
            "src": src,
            "kind": kind,
            "direction": direction,
            "text": text,
            "allowClick": allowClick,
            "method": rec.method,
            "url": rec.url,
            "status": rec.status,
            "transport": rec.transport.rawValue,
            "contentType": rec.mimeType,
            "durationMs": rec.durationMs,
            "sizeBytes": payloadBytes,
            "time": timeFormatter.string(from: rec.timestamp),
            "reqBody": rec.requestBody,
            "reqHeaders": parseHeadersDict(rec.requestHeaders),
            "resHeaders": parseHeadersDict(rec.responseHeaders)
        ]
    }

    func clear() {
        records.removeAll()
        onChange?()
    }

    func filtered(filter: TrafficFilter, query: String) -> [TrafficRecord] {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return records.filter { rec in
            switch filter {
            case .all: break
            case .http: if rec.transport != .http { return false }
            case .ws: if rec.transport != .ws { return false }
            case .sse: if rec.transport != .sse { return false }
            }
            if q.isEmpty { return true }
            return rec.url.lowercased().contains(q)
                || rec.method.lowercased().contains(q)
                || String(rec.status).contains(q)
                || rec.responseBody.lowercased().contains(q)
                || rec.requestBody.lowercased().contains(q)
        }
    }

    func exportJSON() -> String {
        let list = records.map { $0.toDictionary() }
        guard let data = try? JSONSerialization.data(withJSONObject: list, options: [.prettyPrinted]),
              let text = String(data: data, encoding: .utf8) else {
            return "[]"
        }
        return text
    }

    static func parseBridgePayload(_ dict: [String: Any]) -> TrafficRecord? {
        guard let rawUrl = dict["url"] as? String, !rawUrl.isEmpty else { return nil }
        let transportRaw = (dict["transport"] as? String ?? "HTTP").uppercased()
        let transport: TrafficTransport
        if transportRaw == "WS" {
            transport = .ws
        } else if transportRaw == "SSE" {
            transport = .sse
        } else {
            transport = .http
        }
        let method = (dict["method"] as? String ?? "GET").uppercased()
        let status = dict["status"] as? Int ?? 0
        let durationMs = dict["durationMs"] as? Int ?? 0
        let mimeType = dict["mimeType"] as? String ?? ""
        let reqHeaders = dict["requestHeaders"] as? String ?? ""
        let reqBody = dict["requestBody"] as? String ?? ""
        let resHeaders = dict["responseHeaders"] as? String ?? ""
        let resBody = dict["responseBody"] as? String ?? ""
        let direction = dict["direction"] as? String ?? ""
        let id = (dict["id"] as? String) ?? UUID().uuidString

        return TrafficRecord(
            id: id,
            timestamp: Date(),
            transport: transport,
            method: method,
            url: rawUrl,
            status: status,
            durationMs: durationMs,
            mimeType: mimeType,
            requestHeaders: reqHeaders,
            requestBody: reqBody,
            responseHeaders: resHeaders,
            responseBody: resBody,
            direction: direction
        )
    }

    static let captureBridgeJavaScript: String = #"""
    (function() {
      if (window.__T4X_IOS_CAPTURE__) return;
      if (!/^https?:$/i.test(location.protocol)) return;
      window.__T4X_IOS_CAPTURE__ = true;

      var MAX_BODY = 65536;
      var seq = 0;

      function clip(v) {
        if (v == null) return "";
        var s = "";
        try {
          s = (typeof v === "string") ? v : JSON.stringify(v);
        } catch (e) {
          try { s = String(v); } catch (_) { s = ""; }
        }
        return s.length > MAX_BODY ? s.slice(0, MAX_BODY) : s;
      }

      function headersToText(h) {
        if (!h) return "";
        try {
          var lines = [];
          if (typeof h.forEach === "function") {
            h.forEach(function(val, key) { lines.push(key + ": " + val); });
            return lines.join("\n");
          }
          if (Array.isArray(h)) {
            for (var i = 0; i < h.length; i++) {
              if (h[i] && h[i].length >= 2) lines.push(h[i][0] + ": " + h[i][1]);
            }
            return lines.join("\n");
          }
          if (typeof h === "object") {
            var keys = Object.keys(h);
            for (var j = 0; j < keys.length; j++) {
              lines.push(keys[j] + ": " + h[keys[j]]);
            }
            return lines.join("\n");
          }
        } catch (e) {}
        return "";
      }

      function absUrl(u) {
        try { return new URL(String(u || ""), location.href).href; }
        catch (e) { return String(u || ""); }
      }

      function isStaticUrl(u) {
        return /\.(?:png|jpe?g|gif|webp|svg|ico|avif|bmp|tiff?|woff2?|ttf|otf|eot|css|map|mp4|webm|mp3|wav|ogg|m4a|wasm)(?:$|[?#])/i.test(String(u || ""));
      }

      function send(payload) {
        try {
          if (payload.transport === "HTTP" && isStaticUrl(payload.url)) return;
          if (payload.transport === "HTTP" && payload.mimeType && /^(image|font|audio|video)\/|text\/css/i.test(payload.mimeType)) return;
          payload.id = "ios-" + Date.now() + "-" + (++seq);
          if (window.webkit && window.webkit.messageHandlers && window.webkit.messageHandlers.t4xBridge) {
            window.webkit.messageHandlers.t4xBridge.postMessage(payload);
          }
        } catch (e) {}
      }

      // Hook fetch
      if (typeof window.fetch === "function") {
        var origFetch = window.fetch;
        window.fetch = function(input, init) {
          var start = Date.now();
          var url = "";
          var method = "GET";
          var reqHeaders = "";
          var reqBody = "";
          try {
            if (typeof input === "string" || input instanceof URL) {
              url = absUrl(input);
            } else if (input && input.url) {
              url = absUrl(input.url);
              method = (input.method || "GET").toUpperCase();
              reqHeaders = headersToText(input.headers);
            }
            if (init) {
              if (init.method) method = String(init.method).toUpperCase();
              if (init.headers) reqHeaders = headersToText(init.headers);
              if (init.body != null && typeof init.body === "string") reqBody = clip(init.body);
              else if (init.body != null && typeof URLSearchParams !== "undefined" && init.body instanceof URLSearchParams) reqBody = clip(init.body.toString());
            }
          } catch (e) {}

          return origFetch.apply(this, arguments).then(function(res) {
            try {
              var clone = res.clone();
              var mime = "";
              try { mime = res.headers.get("content-type") || ""; } catch (e) {}
              var resHeaders = headersToText(res.headers);
              var isText = !mime || /json|text|xml|javascript|form-urlencoded|event-stream/i.test(mime);
              if (isText) {
                clone.text().then(function(text) {
                  send({
                    transport: /event-stream/i.test(mime) ? "SSE" : "HTTP",
                    method: method,
                    url: url,
                    status: res.status || 0,
                    durationMs: Date.now() - start,
                    mimeType: mime,
                    requestHeaders: reqHeaders,
                    requestBody: reqBody,
                    responseHeaders: resHeaders,
                    responseBody: clip(text)
                  });
                }).catch(function() {
                  send({
                    transport: "HTTP",
                    method: method,
                    url: url,
                    status: res.status || 0,
                    durationMs: Date.now() - start,
                    mimeType: mime,
                    requestHeaders: reqHeaders,
                    requestBody: reqBody,
                    responseHeaders: resHeaders,
                    responseBody: ""
                  });
                });
              } else {
                send({
                  transport: "HTTP",
                  method: method,
                  url: url,
                  status: res.status || 0,
                  durationMs: Date.now() - start,
                  mimeType: mime,
                  requestHeaders: reqHeaders,
                  requestBody: reqBody,
                  responseHeaders: resHeaders,
                  responseBody: "[" + (mime || "binary") + "]"
                });
              }
            } catch (e) {}
            return res;
          }).catch(function(err) {
            send({
              transport: "HTTP",
              method: method,
              url: url,
              status: 0,
              durationMs: Date.now() - start,
              mimeType: "",
              requestHeaders: reqHeaders,
              requestBody: reqBody,
              responseHeaders: "",
              responseBody: clip(err && err.message ? err.message : "Network error")
            });
            throw err;
          });
        };
      }

      // Hook XMLHttpRequest
      if (typeof XMLHttpRequest === "function") {
        var origOpen = XMLHttpRequest.prototype.open;
        var origSend = XMLHttpRequest.prototype.send;
        var origSetHeader = XMLHttpRequest.prototype.setRequestHeader;

        XMLHttpRequest.prototype.open = function(method, url) {
          this.__t4xMeta = {
            method: String(method || "GET").toUpperCase(),
            url: absUrl(url),
            headers: {},
            start: 0
          };
          return origOpen.apply(this, arguments);
        };

        XMLHttpRequest.prototype.setRequestHeader = function(k, v) {
          try {
            if (this.__t4xMeta) this.__t4xMeta.headers[k] = v;
          } catch (e) {}
          return origSetHeader.apply(this, arguments);
        };

        XMLHttpRequest.prototype.send = function(body) {
          var xhr = this;
          var meta = xhr.__t4xMeta;
          if (meta) {
            meta.start = Date.now();
            var reqBody = (typeof body === "string") ? clip(body) : "";
            xhr.addEventListener("loadend", function() {
              try {
                var mime = "";
                try { mime = xhr.getResponseHeader("content-type") || ""; } catch (e) {}
                var resBody = "";
                try {
                  if (!xhr.responseType || xhr.responseType === "text") {
                    resBody = clip(xhr.responseText || "");
                  } else if (xhr.responseType === "json") {
                    resBody = clip(xhr.response);
                  } else {
                    resBody = "[" + xhr.responseType + "]";
                  }
                } catch (e) {}
                var rawResHeaders = "";
                try { rawResHeaders = xhr.getAllResponseHeaders() || ""; } catch (e) {}
                send({
                  transport: /event-stream/i.test(mime) ? "SSE" : "HTTP",
                  method: meta.method,
                  url: meta.url,
                  status: xhr.status || 0,
                  durationMs: Date.now() - meta.start,
                  mimeType: mime,
                  requestHeaders: headersToText(meta.headers),
                  requestBody: reqBody,
                  responseHeaders: rawResHeaders,
                  responseBody: resBody
                });
              } catch (e) {}
            });
          }
          return origSend.apply(this, arguments);
        };
      }

      // Hook WebSocket
      if (typeof WebSocket === "function") {
        var OrigWS = WebSocket;
        function WrappedWS(url, protocols) {
          var ws = (protocols !== undefined) ? new OrigWS(url, protocols) : new OrigWS(url);
          var fullUrl = absUrl(url);
          var origWsSend = ws.send;
          ws.send = function(data) {
            try {
              send({
                transport: "WS",
                method: "WS-OUT",
                direction: "CLIENT -> SERVER",
                url: fullUrl,
                status: 101,
                durationMs: 0,
                mimeType: "application/websocket",
                requestHeaders: "",
                requestBody: clip(data),
                responseHeaders: "",
                responseBody: ""
              });
            } catch (e) {}
            return origWsSend.apply(this, arguments);
          };
          ws.addEventListener("message", function(ev) {
            try {
              send({
                transport: "WS",
                method: "WS-IN",
                direction: "SERVER -> CLIENT",
                url: fullUrl,
                status: 101,
                durationMs: 0,
                mimeType: "application/websocket",
                requestHeaders: "",
                requestBody: "",
                responseHeaders: "",
                responseBody: clip(ev.data)
              });
            } catch (e) {}
          });
          return ws;
        }
        WrappedWS.prototype = OrigWS.prototype;
        WrappedWS.CONNECTING = OrigWS.CONNECTING;
        WrappedWS.OPEN = OrigWS.OPEN;
        WrappedWS.CLOSING = OrigWS.CLOSING;
        WrappedWS.CLOSED = OrigWS.CLOSED;
        window.WebSocket = WrappedWS;
      }

      // Hook EventSource (SSE)
      if (typeof EventSource === "function") {
        var OrigES = EventSource;
        function WrappedES(url, config) {
          var es = (config !== undefined) ? new OrigES(url, config) : new OrigES(url);
          var fullUrl = absUrl(url);
          es.addEventListener("message", function(ev) {
            try {
              send({
                transport: "SSE",
                method: "SSE",
                direction: "SERVER -> CLIENT",
                url: fullUrl,
                status: 200,
                durationMs: 0,
                mimeType: "text/event-stream",
                requestHeaders: "",
                requestBody: "",
                responseHeaders: "",
                responseBody: clip(ev.data)
              });
            } catch (e) {}
          });
          return es;
        }
        WrappedES.prototype = OrigES.prototype;
        window.EventSource = WrappedES;
      }
    })();
    """#
}
