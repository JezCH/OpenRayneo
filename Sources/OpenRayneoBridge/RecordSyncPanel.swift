// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0

import SwiftUI
import Foundation
import CoreFoundation

// Read the existing controller's status response without converting missing
// or malformed observations into a successful zero-count synchronization.
struct RecordSyncStatusPresentation {
    let metrics: String
    let lastExchange: Date?
    let error: String?

    init(_ status: [String: Any]) {
        func count(_ key: String, suffix: String = "개") -> String {
            guard let number = status[key] as? NSNumber,
                  CFGetTypeID(number) != CFBooleanGetTypeID(),
                  let value = number as? Int, value >= 0 else { return "미확인" }
            return "\(value)\(suffix)"
        }
        metrics = "PC 복제본 \(count("recordCount")) · 휴대폰 반영 대기 \(count("pendingCount")) · 원본 미대조 \(count("unconfirmedPeerRecordCount")) · 커서 \(count("cursor", suffix: ""))"
        if let number = status["lastSyncedAt"] as? NSNumber,
           CFGetTypeID(number) != CFBooleanGetTypeID(),
           number.doubleValue.isFinite, number.doubleValue > 0 {
            lastExchange = Date(timeIntervalSince1970: number.doubleValue / 1000)
        } else {
            lastExchange = nil
        }
        error = (status["error"] as? String).flatMap { $0.isEmpty ? nil : $0 }
    }

    static func observedEnabled(_ value: Any?) -> Bool? {
        guard let number = value as? NSNumber,
              CFGetTypeID(number) == CFBooleanGetTypeID() else { return nil }
        return number.boolValue
    }

    func message(prefix: String) -> String {
        var lines = [prefix, metrics]
        if let lastExchange {
            lines.append("최근 교환 저장: " + lastExchange.formatted(date: .abbreviated, time: .standard))
        } else {
            lines.append("최근 교환 저장: 미확인")
        }
        if let error { lines.append("동기화 오류: " + error) }
        return lines.joined(separator: "\n")
    }
}


@MainActor
struct RecordSyncPanel: View {
    @ObservedObject var bridge: DesktopBridge
    @State private var peerURL = ""
    @State private var token = ""
    @State private var enabled = true
    @State private var resetCursor = false
    @State private var message = "휴대폰 전용 동기화 주소를 설정하면 같은 네트워크에서 기록을 가져옵니다. PC 기기 제어 API는 로컬에서만 수신합니다."
    @State private var busy = false

    var body: some View {
        GroupBox("휴대폰 기록 동기화") {
            VStack(alignment: .leading, spacing: 10) {
                TextField("휴대폰 동기화 주소 (예: http://192.168.1.10:8767)", text: $peerURL)
                SecureField("휴대폰 동기화 전용 토큰", text: $token)
                Toggle("15초마다 자동 동기화 시도", isOn: $enabled)
                Toggle("처음부터 다시 동기화 (주소 변경 시 사용, 기존 복제본 유지)", isOn: $resetCursor)
                HStack {
                    Button("연결 설정 저장") { save() }.disabled(!bridge.serviceRunning || busy || peerURL.isEmpty)
                    Button("동기화 요청") { refresh(sync: true) }.disabled(!bridge.serviceRunning || busy)
                    Button("상태 새로고침") { refresh(sync: false) }.disabled(!bridge.serviceRunning || busy)
                }
                Text(busy ? "요청 응답 대기 중…" : message).font(.caption).foregroundStyle(.secondary).textSelection(.enabled)
                Text("기본 동기화 대상은 시각, 전사, 요약, 인물 연결입니다. 음성은 에이전트가 필요할 때 가져옵니다. 기존 기록·프로젝트 화면에서 복제본을 확인하고 /v1/records/query 및 /v1/records/derived API로 관련 분석·태그·메모를 조회하거나 수정할 수 있습니다.")
                    .font(.caption).foregroundStyle(.secondary)
            }.padding(10).frame(maxWidth: .infinity, alignment: .leading)
        }.task { if bridge.serviceRunning { refresh(sync: false) } }
    }
    private func save() {
        busy = true
        Task {
            defer { busy = false }
            do {
                var body: [String: Any] = ["peerURL": peerURL, "enabled": enabled, "resetCursor": resetCursor]
                if !token.isEmpty { body["token"] = token }
                let status = try await bridge.request("/v1/records/sync", method: "PATCH", body: body)
                token = ""; resetCursor = false
                show(status, prefix: "설정 요청 응답 수신 · 후속 동기화 완료 미확인")
            } catch { message = "요청 실패: " + error.localizedDescription }
        }
    }
    private func refresh(sync: Bool) {
        busy = true
        Task {
            defer { busy = false }
            do {
                let status = try await bridge.request("/v1/records/sync", method: sync ? "POST" : "GET")
                if let observedURL = status["peerURL"] as? String { peerURL = observedURL }
                if let observedEnabled = RecordSyncStatusPresentation.observedEnabled(status["enabled"]) { enabled = observedEnabled }
                show(status, prefix: sync ? "동기화 요청 응답 수신 · 실제 완료 미확인" : "현재 상태 응답")
            } catch { message = "요청 실패: " + error.localizedDescription }
        }
    }
    private func show(_ status: [String: Any], prefix: String) {
        message = RecordSyncStatusPresentation(status).message(prefix: prefix)
    }
}
