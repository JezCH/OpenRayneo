# EDITH → Muse (opt-in reviewed webhook)

This adapter uses the already merged EDITH external webhook workspace (#557), not a new model provider. It forwards only the exact approved `message` argument to the **already paired** official Linux Gadget SDK local socket. No general shell bridge, no silent context/audio forwarding, no credential extraction, no new device permissions or automatic retries.

## Prerequisites and permission boundary

- Official SDK revision examined: [83e5d885](https://github.com/facebookincubator/muse-gadget-sdk/tree/83e5d88501520f8a19561782234369e4b00ef87e/linux), Apache-2.0. See [Linux instructions](https://github.com/facebookincubator/muse-gadget-sdk/blob/83e5d88501520f8a19561782234369e4b00ef87e/linux/README.md), [local socket and wait contract](https://github.com/facebookincubator/muse-gadget-sdk/blob/83e5d88501520f8a19561782234369e4b00ef87e/linux/src/musegadget/service.py), [SDK terms](https://gadgets.muse.ai/sdk-terms).
- A user's own already paired, online Linux gadget host with access to /run/musegadget/musegadget.sock. The official installer grants Muse shell/file access as the chosen account; **do not install it on a work or privileged account** merely to try this bridge. Use a separately approved, restricted account and review the SDK's capabilities/terms before pairing. No installation, service creation or cloud provisioning is performed by this repository.
- Start manually as the existing socket-authorized, non-root account. Set EDITH_MUSE_BRIDGE_TOKEN privately to a strong random secret (at least 32 printable ASCII characters), never commit or log it. Run `uv run python integrations/muse-gadget/bridge.py`. The HTTP server listens on 127.0.0.1:8789 only. For a separate phone, use an already authorized HTTPS reverse proxy with authentication, bounded request/time limits and no body/token logging; do not expose this plaintext listener or the SDK socket to the network. This adapter does not provision that proxy. No new paid service is assumed.

## Connect the real EDITH route

In AI → external tools → webhook import, use this JSON definition, replacing the sample URL and Authorization value with your own already approved HTTPS endpoint and secret. The sample is not a live endpoint.

```json
{
  "name": "muse_delegate",
  "description": "사용자가 승인한 현재 요청만 Muse에 위임. 결과는 접수/답변/미확인으로 구분하며 실제 작업 성공을 보증하지 않음.",
  "url": "https://YOUR-APPROVED-HOST/muse/delegate",
  "method": "POST",
  "headers": {"Authorization": "Bearer REPLACE_WITH_YOUR_PRIVATE_SECRET"},
  "inputSchema": {
    "type": "object",
    "properties": {"message": {"type": "string", "description": "사용자가 명시적으로 위임한 업무 내용"}},
    "required": ["message"],
    "additionalProperties": false
  }
}
```

Select this webhook; invoke manually or grant this exact tool to the selected direct model and explicitly say "웹훅으로 Muse에 오늘 AI 뉴스 조사해 달라고 해". Inspect the exact argument and endpoint in EDITH's existing approval card before sending. A rejected/expired approval must not contact the bridge. Do not grant automatic background context. The phone's existing reviewed webhook HTTP response is visible in its external tools workspace; **full Muse reply is not currently routed to the HUD**.

## Receipt semantics

A separate random side chat per call avoids main-chat cross-talk. SDK local socket sends one JSON line with message, session_id and wait=12, then reads one result. Local deadline 17 s leaves margin for EDITH's 20 s read / 25 s call timeout. 200 reply_received is a text reply, NOT independent proof of work. 202 accepted_no_reply / partial_reply requires an actual acknowledgement bound to the exact generated session_id and is_thread=true; accepts the official result-wrapped or flat message_id/reply_to_message_id contract. A missing or mismatched chat identity returns 502 unknown without exposing a potentially unrelated reply; verify progress/result in Muse. A malformed partial marker never upgrades a reply to final. The SDK warns a freshly created side chat can miss a reply that finishes before subscription opens. 502 unknown means it may have been sent: inspect Muse, do not retry automatically. 503 not_submitted means no local dispatch or SDK reported disconnected. The official SDK [MuseTurn](https://github.com/facebookincubator/muse-gadget-sdk/blob/83e5d88501520f8a19561782234369e4b00ef87e/linux/src/musegadget/muse_turn.py) distinguishes task status and answer completion; the local `subscribe_chat` socket operation streams current events only and terminal chat explicitly does not fetch history. A later subscription is not a verified historical result lookup. No polling, persistent queue, cancel, work completion, shared chat context, or free allowance verified. HTTP response has effect_verified=false for every dispatched request. All results are bounded; no raw SDK errors are returned. Muse may still perform actions after the client disconnects, so a phone cancellation is not a remote cancellation. Do not request irreversible actions as the first test.

## Direct Android path

Upstream `android/musegadgetstest` is a phone-to-ESP32 camera/video test application; `android/lc3-kotlin` is codec code, not an Android cloud agent SDK. The published BLE gadget protocol includes token proof, setup and device-session framing; a phone-only gadget would need legitimate pairing, SDK token, supported Android peripheral mode, device-session implementation, consent, and real compatibility testing. No proprietary app credential extraction or spoofed manufacturer identity. Linux remains the only implemented bridge path here.

## Acceptance

First test with a non-sensitive harmless question, confirm the side chat and acknowledgement in Muse, then compare the phone's reviewed result. A second test should reject the EDITH approval and confirm no new Muse chat. A long-running task must not be marked complete on an acknowledgement or partial reply. The adapter is a candidate source integration only; real SDK account, network, Android UI, device, cost and ongoing task completion remain unverified.
