# EDITH → Muse (opt-in reviewed webhook)

This adapter uses the already merged EDITH external webhook workspace (#557), not a new model provider. The normal delegate forwards only the exact approved `message` argument to the **already paired** official Linux Gadget SDK local socket. No general shell bridge, no silent context/audio forwarding, no credential extraction, no new device permissions or automatic retries.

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

A separate random side chat per call avoids main-chat cross-talk. SDK local socket sends one JSON line with message, session_id and wait=12, then reads one result. Local deadline 17 s leaves margin for EDITH's 20 s read / 25 s call timeout. 200 reply_received is a text reply, NOT independent proof of work. 202 accepted_no_reply / partial_reply requires an actual acknowledgement bound to the exact generated session_id and is_thread=true; accepts the official result-wrapped or flat message_id/reply_to_message_id contract. A missing or mismatched chat identity returns 502 unknown without exposing a potentially unrelated reply; verify progress/result in Muse. A malformed partial marker never upgrades a reply to final. The SDK warns a freshly created side chat can miss a reply that finishes before subscription opens. 502 unknown means it may have been sent: inspect Muse, do not retry automatically. 503 not_submitted means no local dispatch or SDK reported disconnected. The official SDK [MuseTurn](https://github.com/facebookincubator/muse-gadget-sdk/blob/83e5d88501520f8a19561782234369e4b00ef87e/linux/src/musegadget/muse_turn.py) distinguishes task status and answer completion; the local `subscribe_chat` socket operation streams current events only and terminal chat explicitly does not fetch history. A later subscription is not a verified historical result lookup. No polling, persistent queue, cancel, work completion, shared chat context, or free allowance verified. The optional readback below uses direct SDK Link, not the service socket. HTTP response has effect_verified=false for every dispatched request. All results are bounded; no raw SDK errors are returned. Muse may still perform actions after the client disconnects, so a phone cancellation is not a remote cancellation. Do not request irreversible actions as the first test.

## Optional explicit result readback (disabled by default)

Official [Linux README, history and user-VM files](https://github.com/facebookincubator/muse-gadget-sdk/blob/6649734181e019e242607db6569e344e70c6f59a/linux/README.md) documents device-token `GET /chat/history?limit=1` on enabled servers. [SDK issue #673](https://github.com/facebookincubator/muse-gadget-sdk/issues/673) reports a separate gadget-service history route and requests a socket operation, which is not implemented. [muse-mcp's scoped history and non-registering Link reference](https://github.com/niclydon/muse-mcp/blob/43299b2f4270e8994eff3978a72d1345abf93e4d/server.py) reports `session_id` scoping and canonical chat events on direct Link. These are third-party reports, not EDITH live verification. Official [voice-call CLI](https://github.com/facebookincubator/muse-gadget-sdk/blob/6649734181e019e242607db6569e344e70c6f59a/linux/src/musegadget/cli.py) provides the exact VM/non-registering session pattern.

Only enable when the bridge's **already authorized non-root SDK account** can import the official SDK and legitimately read its own saved pairing. Never copy root-only pairing files, change permissions, use sudo, or install another service to make this work. Use the exact leased VM ID for the existing paired account as `EDITH_MUSE_HISTORY_VM_ID`, and a different strong host-only secret (32–256 printable ASCII characters) as `EDITH_MUSE_HISTORY_SIGNING_KEY`. Never enter this signing key in EDITH or give it to the reverse proxy. Both settings are required; omit both for the original delegate-only behavior. The same existing authorized HTTPS proxy must explicitly permit the second path. No real server or credential is configured by this PR.

After an accepted delegate ACK, copy the returned `history_ticket` from the reviewed response. Import a **separate** approved webhook with name `muse_history`, method POST, same bridge bearer, URL ending in `/muse/history`, and a closed object schema containing one required string `ticket`. For example, the exact argument is `{"ticket":"<copied history_ticket>"}`. Execute manually and review the result in the existing external-tools workspace. Tickets are signed using the host-only key, bound to the configured VM and accepted side-chat/ACK IDs, and expire after seven days; key or VM changes invalidate them. They are not encrypted: treat them as private receipt data. A missing ACK cannot issue a ticket. No automatic history polling, new agent prompt, re-send, permission fallback, or global chat lookup.

A read-only child uses official SDK `register_device=False` and one `GET /chat/history?limit=1&session_id=...` within a 17-second parent deadline. The newest row must be an assistant message with explicit parent ID matching the original ACK, and any session identifier must agree. Otherwise it returns `history_unconfirmed` without text; newer unrelated rows or server schema variations may prevent retrieval. `history_reply_observed` means bounded text was observed, **not** that external effects or the task completed. `history_unavailable` means missing SDK access, denied route, timeout or incompatible response; do not escalate or retry the original work. This is a conservative first readback, not full historical pagination, artifact retrieval, live task-state tracking, or verified cloud entitlement. A timeout or missing history result is not evidence that the task failed. The default delegate-only behavior remains unchanged.

## Optional report preview (separate explicit approval; disabled by default)

The official [Linux SDK file contract](https://github.com/facebookincubator/muse-gadget-sdk/blob/6649734181e019e242607db6569e344e70c6f59a/linux/README.md#history-and-user-vm-files) documents `GET /fs/raw/<path>` and Range on entitled servers. The SDK's buffered `request()` parses JSON or returns up to 2,000 decoded characters, so do not use it for raw files. The implementation uses the official [stream_http() byte stream](https://github.com/facebookincubator/muse-gadget-sdk/blob/6649734181e019e242607db6569e344e70c6f59a/linux/src/musegadget/link_client.py) with the existing non-registering, exact-VM connection. The current EDITH [webhook client](https://github.com/JezCH/OpenRayneo/blob/4bb62dc02fa9e5ef3136dc2f10344d630432040a/android/app/src/main/java/com/openrayneo/android/RemoteMcpClient.kt) accepts textual responses up to 16,384 bytes and previews at most 4,096 UTF-16 units; it is not a binary file downloader.

Enable only on the existing authorized history-capable host with `EDITH_MUSE_REPORTS=1` (requires both history settings and the same account's existing file-read entitlement). No permissions, host, proxy, SDK credentials or billing are changed by this code. If the route is denied, stop. Explicitly allow the two new paths on the existing approved HTTPS proxy only when choosing this feature.

Import a separate POST webhook with the same bearer and the closed `message` schema above, name `muse_delegate_report`, URL ending in `/muse/delegate-report`. Use this exact description or an equivalent visible consent disclosure:

> 현재 업무를 Muse에 위임하고, 업무별 고유 gadget-data/edith/<UUID>/report.md 파일 생성을 요청합니다. 메시지 뒤에 해당 경로의 UTF-8 Markdown 저장 및 필요 시 부모 폴더 생성 지시가 추가됩니다. 일반 위임이 아닌 보고서 생성용이며 별도 승인 필요.

The generated UUID is used for both the side chat and the fixed report path. No raw file paths are accepted from the phone or Muse reply. This endpoint explicitly asks Muse to write that single report, never uses a direct upload or arbitrary VM write. The ordinary delegate remains unchanged. On a valid ACK, a separate `report_ticket` is returned before the reply preview; it is signed with a domain-separated host-only key, bound to the same VM/chat/ACK and seven-day expiry. The ordinary `history_ticket` does not authorize report reads. Keep both private.

Import a separate POST webhook with name `muse_report`, URL ending in `/muse/report`, same bearer, closed object schema with exactly one required string `ticket`. Submit the report ticket manually through the existing user approval. A single GET with `Range: bytes=0-4095` reads only that report. A 206 must have an exact consistent Content-Range and byte count; a 200 must fit the 4 KiB bound. A partial Korean UTF-8 code point at the range boundary is not decoded as garbage. Results are plain text with at most 1,000 characters, reported bytes and explicit truncation; binary/invalid/control text, inconsistent ranges and denied routes are refused. A 404 is `report_not_found`, not evidence that the task failed. `report_preview_observed` means the path's bounded text was observed, not verified task completion or file provenance. No re-send, polling, listing, arbitrary path, full download, PDF/XLSX, automatic attachment storage, or HUD routing. This is a bounded report preview, not full artifact recovery. Real entitlement, returned file and Android result are unverified. A full-file export would need a distinct approved binary transport and real device acceptance, not an enlarged generic webhook preview.

## Direct Android path

Upstream `android/musegadgetstest` is a phone-to-ESP32 camera/video test application; `android/lc3-kotlin` is codec code, not an Android cloud agent SDK. The published BLE gadget protocol includes token proof, setup and device-session framing; a phone-only gadget would need legitimate pairing, SDK token, supported Android peripheral mode, device-session implementation, consent, and real compatibility testing. No proprietary app credential extraction or spoofed manufacturer identity. Linux remains the only implemented bridge path here.

## Acceptance

First test with a non-sensitive harmless question, confirm the side chat and acknowledgement in Muse, then compare the phone's reviewed result. A second test should reject the EDITH approval and confirm no new Muse chat. A long-running task must not be marked complete on an acknowledgement or partial reply. The adapter is a candidate source integration only; real SDK account, network, Android UI, device, cost and ongoing task completion remain unverified.
