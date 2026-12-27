// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0

import SwiftUI

@MainActor
struct AgentWorkspacePanel: View {
    @ObservedObject var bridge: DesktopBridge

    var body: some View {
        VStack(alignment: .leading, spacing: 20) {
            Text("EDITH · 에이전트 작업대")
                .font(.title3.weight(.medium))
            Text("이 PC의 에이전트는 토큰으로 인증된 로컬 HTTP API를 통해 안경 표시, 음성 입력, 할 일 및 기기 설정을 제어합니다. 음성 입력은 필요할 때만 시작합니다.")
                .foregroundStyle(.secondary)
            HStack(spacing: 16) {
                status("안경 연결", value: bridge.connected ? "연결 확인됨" : "연결 미확인", icon: "eyeglasses")
                status("로컬 API", value: apiStatus, icon: "terminal")
                status("PC 제어 기능", value: bridge.activeSession.map(workspaceSessionTitle) ?? "실행 기능 없음", icon: "rectangle.on.rectangle")
            }
            if bridge.apiReady, let verified = bridge.apiVerifiedAt {
                Text("최근 API 확인: " + verified.formatted(date: .omitted, time: .standard))
                    .font(.caption).foregroundStyle(.secondary)
            }
            GroupBox("에이전트 연결") {
                VStack(alignment: .leading, spacing: 12) {
                    if bridge.serviceRunning {
                        Text(bridge.apiAddress).font(.system(.body, design: .monospaced)).textSelection(.enabled)
                        HStack {
                            Button("API 주소 복사") { bridge.copyAPIAddress() }
                            Button("토큰 복사") { bridge.copyAPIToken() }
                            Button("호출 예시 복사 (토큰 포함)") { bridge.copyAPIExample() }
                            Button("서비스 확인") { bridge.checkAPI() }.disabled(bridge.busy)
                        }
                        Button("에이전트 연결 설정 복사 (토큰 포함)", systemImage: "doc.on.doc") { bridge.copyAgentConfiguration() }
                        Text("도구 설명은 앱에 포함되어 있습니다. 저장소 복제 없이 신뢰하는 로컬 에이전트에 연결 설정을 제공할 수 있습니다.")
                            .font(.caption).foregroundStyle(.secondary)
                        Text(bridge.apiExample).font(.system(.caption, design: .monospaced)).textSelection(.enabled)
                    } else {
                        Text("안경을 연결하면 기기 서비스를 준비합니다. 로컬 기록 API만 먼저 시작할 수도 있습니다.")
                        Button("안경 연결 및 서비스 시작") { bridge.connect() }
                            .buttonStyle(.borderedProminent).disabled(bridge.selectedAddress.isEmpty || bridge.busy)
                        Button("로컬 기록·에이전트 서비스만 시작") { bridge.startLocalServices() }.disabled(bridge.busy)
                    }
                    Text("API는 이 PC에서만 수신합니다. 서비스 재시작 후 토큰이 변경될 수 있습니다. 토큰과 토큰이 포함된 복사 내용은 신뢰하는 로컬 에이전트에만 제공하세요.")
                        .font(.caption).foregroundStyle(.secondary)
                }.padding(10).frame(maxWidth: .infinity, alignment: .leading)
            }
            GroupBox("안경 표시·음성 입력") {
                VStack(alignment: .leading, spacing: 12) {
                    HStack {
                        Button("듀얼 마이크 실시간 힌트 시작", systemImage: "mic") { bridge.enterMicrophoneMode() }
                            .disabled(!bridge.connected || bridge.busy)
                        Button("힌트 화면 지우기", systemImage: "eraser") { bridge.clearDisplay(prompt: true) }
                            .disabled(bridge.busy || (bridge.activeSession != .prompts && bridge.activeSession != .assistantAudio))
                        Button("현재 기능 종료", systemImage: "stop") { bridge.stopSession() }
                            .disabled(bridge.busy || bridge.activeSession == nil)
                    }
                    Text("텍스트 전송 시 clear_after_ms를 지정하거나 /v1/prompts/clear 또는 /v1/captions/clear를 호출할 수 있습니다. 화면 지우기는 세션을 유지하며, 기능 종료는 해당 화면을 닫습니다.")
                        .font(.caption).foregroundStyle(.secondary).textSelection(.enabled)
                }.padding(10).frame(maxWidth: .infinity, alignment: .leading)
            }
            GroupBox("음성 에이전트 연결") {
                Text("기본은 음성 인식(ASR)입니다. GET /v1/agent/events?after=CURSOR에서 확정 발화와 replyTarget을 읽습니다. 순정 호출·종료·PCM은 /v1/assistant/native 경로를 사용합니다. 에이전트는 대기·힌트·답변을 결정하고 현재 wakeID 또는 SID로 결과를 회신합니다. 만료된 세션의 덮어쓰기는 거부됩니다. 모델 실험은 AI 비서 화면에서 별도로 시작할 수 있습니다.")
                    .font(.callout).textSelection(.enabled).padding(10)
            }
            RecordSyncPanel(bridge: bridge)
            Label("독립 서비스 모드", systemImage: "network.slash").font(.headline)
            Text("RayNeo 공식 계정, 클라우드 업로드, 펌웨어 다운로드 및 공식 피드백은 비활성화되어 있습니다. 의미 처리 정책은 로컬 에이전트가 담당하며 날씨 등 독립 데이터는 기능 설정에 따라 네트워크를 사용합니다.")
                .foregroundStyle(.secondary)
        }
    }

    // These are the existing desktop bridge facts, not the Android
    // conversation ledger or evidence of a physical HUD result.
    private var apiStatus: String {
        if !bridge.serviceRunning { return "서비스 중지" }
        if !bridge.apiReady { return "확인 필요" }
        return bridge.localServicesOnly ? "로컬 전용 확인됨" : "API 확인됨"
    }

    private func workspaceSessionTitle(_ session: DesktopSession) -> String {
        switch session {
        case .navigation: return "내비게이션 시연"
        case .video: return "문자 영상"
        case .captions: return "실시간 자막"
        case .prompts: return "실시간 힌트"
        case .teleprompter: return "프롬프터"
        case .asr: return "음성 인식"
        case .recording: return "녹음"
        case .lifeLog: return "상시 기록 실험"
        case .assistantAudio: return "AI 듀얼 마이크 인식"
        case .nativeAssistant: return "안경 순정 비서"
        }
    }

    private func status(_ title: String, value: String, icon: String) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            Label(title, systemImage: icon).font(.caption).foregroundStyle(.secondary)
            Text(value).font(.headline)
        }.padding(16).frame(maxWidth: .infinity, alignment: .leading)
            .background(Color.primary.opacity(0.04), in: RoundedRectangle(cornerRadius: 12))
    }
}
