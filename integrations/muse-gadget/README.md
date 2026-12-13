# EDITH → Muse (opt-in reviewed webhook)

This adapter uses the already merged EDITH external webhook workspace (#557), not a new model provider. The normal delegate forwards only the exact approved `message` argument to the **already paired** official Linux Gadget SDK local socket. No general shell bridge, no silent context/audio forwarding, no credential extraction, no new device permissions or automatic retries.

## Prerequisites and permission boundary

- Official SDK revision examined: [83e5d885](https://github.com/facebookincubator/muse-gadget-sdk/tree/83e5d88501520f8a19561782234369e4b00ef87e/linux), Apache-2.0. See [Linux instructions](https://github.com/facebookincubator/muse-gadget-sdk/blob/83e5d88501520f8a19561782234369e4b00ef87e/linux/README.md), [local socket and wait contract](https://github.com/facebookincubator/muse-gadget-sdk/blob/83e5d88501520f8a19561782234369e4b00ef87e/linux/src/musegadget/service.py), [SDK terms](https://gadgets.muse.ai/sdk-terms).
- A user's own already paired, online Linux gadget host with access to /run/musegadget/musegadget.sock. The official installer grants Muse shell/file access as the chosen account; **do not install it on a work or privileged account** merely to try this bridge. Use a separately approved, restricted account and review the SDK's capabilities/terms before pairing. No installation, service creation or cloud provisioning is performed by this repository.
- Start manually as the existing socket-authorized, non-root account. Set EDITH_MUSE_BRIDGE_TOKEN privately to a strong random secret (at least 32 printable ASCII characters), never commit or log it. Run `uv run python integrations/muse-gadget/bridge.py`. The HTTP server listens on 127.0.0.1:8789 only. For a tethered first trial, use the optional existing authorized USB reverse-forwarding path below. For untethered use, use an already authorized HTTPS reverse proxy with authentication, bounded request/time limits and no body/token logging; do not expose this plaintext listener or the SDK socket to the network. This adapter does not provision that proxy. No new paid service is assumed.

## Existing restricted-account host compatibility

The current official SDK [7f359a4 config.py](https://github.com/facebookincubator/muse-gadget-sdk/blob/7f359a414aafd5cfc8757cab6a6c06edcb840d03/linux/src/musegadget/config.py) recognizes `MUSEGADGET_STATE_DIR` and `MUSEGADGET_SOCKET`; its [CLI](https://github.com/facebookincubator/muse-gadget-sdk/blob/7f359a414aafd5cfc8757cab6a6c06edcb840d03/linux/src/musegadget/cli.py) runs commands as the current account when not root. The default installation still keeps pairing credentials root-only. Only where the existing, separately approved non-root account can legitimately pair and run the SDK with its own private state directory and Bluetooth permissions, start this adapter under that same account with the same absolute `MUSEGADGET_SOCKET` path and SDK state-dir setting. If unset the adapter uses /run/musegadget/musegadget.sock. No new service, pairing, directory, permission or credentials are created by the adapter. BlueZ permissions and real pairing must be established by the host owner, not bypassed. SDK registration still exposes the selected account's shell/file capabilities; do not use a personal/work/admin account. A non-registering Link session avoids registering another control stream for readback only; a service-free delegation/refresh path has not been implemented.

For optional history/report readback, require SDK owner support (`pairing_owner`, `pairing_is`, `vm_session_id`, LinkSession owner guard; reviewed at 7f359a4). The bridge pins the existing pairing at startup and derives purpose-specific signing keys from its stable identity, so token refresh preserving that identity does not invalidate receipts but a new pairing does. Existing pre-owner-bound tickets are incompatible; use Muse itself for those tasks, do not resend. Missing or unreadable pairing prevents optional-mode startup; delegate-only mode remains independent of SDK imports. On owner change the running bridge refuses further upstream requests, discards results and tickets observed across the change, and requires operator restart/reapproval of the configured host/VM. Child readback independently verifies the pinned owner before any network request, uses the SDK send-lock guard and exact canonical VM, and checks ownership before returning text. A pairing change after local-socket dispatch can still leave an ambiguous external effect: the bridge cannot atomically fence the separate service or establish its actual VM from the ACK. The service may fall back to its default VM; the operator must verify service and configured readback VM agree. Do not reuse or automatically retry an old task after a pairing change.

## Optional cloud-only SDK runner (no local command capability)

**Prefer this candidate for cloud-only EDITH use rather than granting the full stock shell/file executor.** The official [SDK 6a1630e service seam](https://github.com/facebookincubator/muse-gadget-sdk/blob/6a1630e38ee1444b648beea70b02a2ef10bc9ac1/linux/src/musegadget/service.py) supports `run_service(..., make_service=...)`, `Service.serve` and `run_command`. [Command guard](https://github.com/facebookincubator/muse-gadget-sdk/blob/6a1630e38ee1444b648beea70b02a2ef10bc9ac1/linux/examples/command_guard/README.md) is a useful upstream example, but even its default policy allows some reads/writes and has no live user-approval round trip. EDITH cloud delegation does not require these host commands. The optional `cloud_only.py` supplies an empty command catalog, no device guide, no drop-ins and unconditional denial of incoming local commands, while reusing the official registered session, message socket, reconnect and token rotation. It refuses a fallback VM or changed pairing before running a new Link session. Existing webhook and readback routes are unchanged.

Prerequisites: SDK revision with the 6a1630e runner/owner contracts, already valid pairing and identity under a separately approved restricted non-root account, exact leased VM, absolute existing owner-private state directory and separate owner-private socket directory. Use a socket path that does not exist. Stop the other service for that device identity **only with the host owner's authorization** and confirm it is stopped before starting; two registrations for one identity can replace each other. The launcher does not stop a service, unlink an existing socket, install SDK software, change permissions, generate an identity or pair. The SDK's own socket startup is not an atomic exclusive-process lock; use a dedicated private directory and no competing service. Keep the socket outside the pairing state directory.

After those prerequisites are satisfied, run manually on that host (SDK import must work in the selected Python environment):

```sh
# Existing SDK state and socket directories; do not create or copy credentials here.
export MUSEGADGET_STATE_DIR=/absolute/existing/private-sdk-state
export MUSEGADGET_SOCKET=/absolute/existing/private-socket-dir/edith-muse.sock
export EDITH_MUSE_HISTORY_VM_ID=EXACT_EXISTING_VM_ID
uv run python integrations/muse-gadget/cloud_only.py
```

Run the existing bridge with the same socket path/account and the already approved configuration. A missing exact VM, invalid pairing, root account or occupied socket fails closed. The official SDK may still update its own pairing tokens/state, reconnect, or process unpair notifications; this is an alternative runtime for the existing device, not a new background service to install alongside it. Its base loop can perform account lookup/refresh before the new-session check, so do not re-pair while it is running. No local shell/file/health/drop-in commands are provided by this runner, but Muse's own cloud tools may still have effects. No assertion that the cloud server accepts empty command catalogs or that actual delegation succeeds yet. This is not a sandbox for another SDK service and does not override the account's OS permissions. Do not use a personal/work/admin account. Actual pairing, registration, chat and report readback must be verified on the authorized host before use.

## Connect the real EDITH route

### First trial without a new HTTPS server (optional USB)

Use an already authorized, trusted USB ADB connection to the phone and the PC hosting the restricted SDK/bridge (or a WSL2 host reachable from that PC's loopback). Open the official Muse app and verify the intended SDK session is connected first. Do not enable new debugging permissions, wireless ADB, or LAN forwarding merely for this trial. The [Android reverse forwarding instructions](https://developer.android.com/develop/ui/views/layout/webapps/access-local-server) and [ADB command reference](https://android.googlesource.com/platform/packages/modules/adb/+/refs/heads/main/docs/user/adb.1.md) support this approach; EDITH's [endpoint policy](https://github.com/JezCH/OpenRayneo/blob/10aceb9888cce7296511defd49950e3e1c8cbfc3/android/app/src/main/java/com/openrayneo/android/RemoteMcpClient.kt#L27-L35) and [network security configuration](https://github.com/JezCH/OpenRayneo/blob/10aceb9888cce7296511defd49950e3e1c8cbfc3/android/app/src/main/res/xml/network_security_config.xml) allow loopback HTTP. This is a source-supported trial, not a verified physical connection.

From the PC on which the ADB server runs, verify the already running bridge is reachable without sending a task:

```sh
curl -i -X POST -H "Content-Type: application/json" -d "{}" http://127.0.0.1:8789/muse/delegate
adb -d reverse --list
```

On Windows PowerShell use `curl.exe` in place of `curl`. The unauthenticated POST must return HTTP 401 with `state=not_submitted`; do not include any bearer. [WSL localhost forwarding](https://learn.microsoft.com/windows/wsl/networking) must actually work from the Windows host; stop if it does not. Do not change firewall settings or expose the listener. Inspect the current reverse mappings. With the owner's permission, a single authorized USB device and an unused device port 8789, create the mapping:

```sh
adb -d reverse --no-rebind tcp:8789 tcp:8789
```

Do not replace any existing mapping. When multiple USB devices are present, explicitly select the correct authorized device with `adb -s SERIAL` instead of `adb -d`; do not share its serial. In the JSON below use `http://127.0.0.1:8789/muse/delegate` (and the corresponding sibling paths for optional readback). Complete the approved test, disconnect its webhook connections, and remove **only** the mapping created for this session using the same device selection: `adb -d reverse --remove tcp:8789`. This is a local tethered trial, not an untethered service.

### Register the reviewed webhook

In AI → external tools → webhook import, use this JSON definition, replacing the sample URL with your already approved HTTPS endpoint (or the USB loopback URL above) and entering the bridge bearer privately in the app. The sample is not a live endpoint. Register one webhook per import; EDITH keeps at most four resident external connections, and setup does not itself approve a task.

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

A separate random side chat per call avoids main-chat cross-talk. SDK local socket sends one JSON line with message, session_id and wait=12, then reads one result. Local deadline 17 s leaves margin for EDITH's 20 s read / 25 s call timeout. 200 reply_received is a text reply, NOT independent proof of work. 202 accepted_no_reply / partial_reply requires an actual acknowledgement bound to the exact generated session_id and is_thread=true; accepts the official result-wrapped or flat message_id/reply_to_message_id contract. A missing or mismatched chat identity returns 502 unknown without exposing a potentially unrelated reply; verify progress/result in Muse. A malformed partial marker never upgrades a reply to final. The SDK warns a freshly created side chat can miss a reply that finishes before subscription opens. 502 unknown means it may have been sent: inspect Muse, do not retry automatically. 503 not_submitted means no local dispatch or an exact SDK pre-send refusal (disconnected, same-chat wait expired, or subscription failed before send). An explicit sent marker or any other failure remains unknown. The bridge allows one active upstream operation across delegate/history/report routes, with at most eight HTTP workers. A valid overlapping request returns 503 not_submitted with reason=bridge_busy immediately; it is never queued for the active operation to finish. Requests whose handler admission exceeds three seconds before dispatch return 503 not_submitted with reason=admission_expired. Under HTTP worker saturation the connection is closed without dispatch; the phone may see a transport error rather than a receipt. Existing proxy must not queue or retry POSTs, and should enforce its own total request deadline. These protections do not cancel an operation already sent or prove end-to-end timing through the proxy. Review any fresh approval rather than automatically resending. The official SDK [MuseTurn](https://github.com/facebookincubator/muse-gadget-sdk/blob/83e5d88501520f8a19561782234369e4b00ef87e/linux/src/musegadget/muse_turn.py) distinguishes task status and answer completion; the local `subscribe_chat` socket operation streams current events only and terminal chat explicitly does not fetch history. A later subscription is not a verified historical result lookup. No polling, persistent queue, cancel, work completion, shared chat context, or free allowance verified. The optional readback below uses direct SDK Link, not the service socket. HTTP response has effect_verified=false for every dispatched request. All results are bounded; no raw SDK errors are returned. Muse may still perform actions after the client disconnects, so a phone cancellation is not a remote cancellation. Do not request irreversible actions as the first test.

The HTTP response serializer budgets the **complete JSON receipt** to the existing Android client's 16,384-byte body and 4,096 UTF-16-unit preview limits. A long reply/report preview may be shortened further, with its existing truncation flag set; ACK IDs, both tickets, state and fixed report path are never shortened. If unexpected metadata alone cannot fit, return HTTP 502 with an unknown/unavailable state rather than an invalid or misleading receipt. Do not resend on this outcome. This prevents bridge-side JSON clipping by the current client, not proof of real server replies, proxy behavior or HUD delivery.

## Optional explicit result readback (disabled by default)

Official [Linux README, history and user-VM files](https://github.com/facebookincubator/muse-gadget-sdk/blob/6649734181e019e242607db6569e344e70c6f59a/linux/README.md) documents device-token `GET /chat/history?limit=1` on enabled servers. [SDK issue #673](https://github.com/facebookincubator/muse-gadget-sdk/issues/673) reports a separate gadget-service history route and requests a socket operation, which is not implemented. [muse-mcp's scoped history and non-registering Link reference](https://github.com/niclydon/muse-mcp/blob/43299b2f4270e8994eff3978a72d1345abf93e4d/server.py) reports `session_id` scoping and canonical chat events on direct Link. These are third-party reports, not EDITH live verification. Official [voice-call CLI](https://github.com/facebookincubator/muse-gadget-sdk/blob/6649734181e019e242607db6569e344e70c6f59a/linux/src/musegadget/cli.py) provides the exact VM/non-registering session pattern.

Only enable when the bridge's **already authorized non-root SDK account** can import the official SDK and legitimately read its own saved pairing. Never copy root-only pairing files, change permissions, use sudo, or install another service to make this work. Use the exact leased VM ID for the existing paired account as `EDITH_MUSE_HISTORY_VM_ID`, and a different strong host-only secret (32–256 printable ASCII characters) as `EDITH_MUSE_HISTORY_SIGNING_KEY`. Never enter this signing key in EDITH or give it to the reverse proxy. Both settings are required; omit both for the original delegate-only behavior. When using HTTPS, the same existing authorized proxy must explicitly permit the second path; for the tethered trial use the same loopback origin. No real server or credential is configured by this PR.

Before delegating, register a **separate** webhook with name `muse_history`, method POST, same bridge bearer, same exact origin and prefix, URL ending in `/muse/history`, and a closed object schema containing one required string `ticket`. For the existing USB trial, use the following one-definition import, entering the actual bearer privately (for HTTPS replace the URL):

```json
{
  "name": "muse_history",
  "description": "승인된 기존 Muse 업무 답변 조회. 원래 업무를 다시 실행하지 않습니다.",
  "url": "http://127.0.0.1:8789/muse/history",
  "method": "POST",
  "headers": {"Authorization": "Bearer REPLACE_WITH_YOUR_PRIVATE_SECRET"},
  "inputSchema": {
    "type": "object",
    "properties": {"ticket": {"type": "string"}},
    "required": ["ticket"],
    "additionalProperties": false
  }
}
```

With [#625](https://github.com/JezCH/OpenRayneo/pull/625) installed, an accepted ordinary delegate receipt in the external-tools panel can offer **Muse 답변 조회 승인 요청**. It prepares the registered matching sibling request; nothing is sent before the existing explicit approval. The receipt must still be live, complete and attributable, with an accepted status and a matching registered schema. For older builds or when the button is absent, manual entry remains available: `{"ticket":"<copied history_ticket>"}`. Keep any needed ticket privately before starting the next task, because the workspace shows the latest task and live results can be evicted; a 30-day nonsecret task receipt does not preserve the response or ticket. App restart does not restore these capabilities. Never put tickets in a chat, diagnostic export, or shared note. Review the readback separately. Tickets are signed using the host-only key, bound to the pinned pairing, configured VM and accepted side-chat/ACK IDs, and expire after seven days; pairing, key or VM changes invalidate them. They are not encrypted: treat them as private receipt data. A missing ACK cannot issue a ticket. No automatic history polling, new agent prompt, re-send, permission fallback, or global chat lookup.

A read-only child uses official SDK `register_device=False` and one `GET /chat/history?limit=1&session_id=...` within a 17-second parent deadline. The newest row must be an assistant message with explicit parent ID matching the original ACK, and any session identifier must agree. Otherwise it returns `history_unconfirmed` without text; newer unrelated rows or server schema variations may prevent retrieval. `history_reply_observed` means bounded text was observed, **not** that external effects or the task completed. `history_unavailable` means missing SDK access, denied route, timeout or incompatible response; do not escalate or retry the original work. This is a conservative first readback, not full historical pagination, artifact retrieval, live task-state tracking, or verified cloud entitlement. A timeout or missing history result is not evidence that the task failed. The default delegate-only behavior remains unchanged.

## Optional report preview (separate explicit approval; disabled by default)

The official [Linux SDK file contract](https://github.com/facebookincubator/muse-gadget-sdk/blob/6649734181e019e242607db6569e344e70c6f59a/linux/README.md#history-and-user-vm-files) documents `GET /fs/raw/<path>` and Range on entitled servers. The SDK's buffered `request()` parses JSON or returns up to 2,000 decoded characters, so do not use it for raw files. The implementation uses the official [stream_http() byte stream](https://github.com/facebookincubator/muse-gadget-sdk/blob/6649734181e019e242607db6569e344e70c6f59a/linux/src/musegadget/link_client.py) with the existing non-registering, exact-VM connection. The current EDITH [webhook client](https://github.com/JezCH/OpenRayneo/blob/4bb62dc02fa9e5ef3136dc2f10344d630432040a/android/app/src/main/java/com/openrayneo/android/RemoteMcpClient.kt) accepts textual responses up to 16,384 bytes and previews at most 4,096 UTF-16 units; it is not a binary file downloader.

Enable only on the existing authorized history-capable host with `EDITH_MUSE_REPORTS=1` (requires both history settings and the same account's existing file-read entitlement). No permissions, host, proxy, SDK credentials or billing are changed by this code. If the route is denied, stop. For HTTPS, explicitly allow the two new paths on the existing approved proxy only when choosing this feature; USB uses the same loopback mapping.

Import a separate POST webhook with the same bearer and the closed `message` schema above, name `muse_delegate_report`, URL ending in `/muse/delegate-report`. Use this exact description or an equivalent visible consent disclosure:

> 현재 업무를 Muse에 위임하고, 업무별 고유 gadget-data/edith/<UUID>/report.md 파일 생성을 요청합니다. 메시지 뒤에 해당 경로의 UTF-8 Markdown 저장 및 필요 시 부모 폴더 생성 지시가 추가됩니다. 일반 위임이 아닌 보고서 생성용이며 별도 승인 필요.

The generated UUID is used for both the side chat and the fixed report path. No raw file paths are accepted from the phone or Muse reply. This endpoint explicitly asks Muse to write that single report, never uses a direct upload or arbitrary VM write. The ordinary delegate remains unchanged. On a valid ACK, a separate `report_ticket` is returned before the reply preview; it is signed with a domain-separated host-only key, bound to the same VM/chat/ACK and seven-day expiry. The ordinary `history_ticket` does not authorize report reads. Keep both private.

Before report delegation, register a separate POST webhook with name `muse_report`, URL ending in `/muse/report`, same exact origin/prefix and bearer, and the same closed ticket schema above (replace name, description and URL only). With #625 installed, a valid live report-delegate receipt offers **Muse 보고서 조회 승인 요청**; approve separately. Otherwise manually submit the report ticket through the existing user approval. The report-delegate button defaults to the report, not history; if the original receipt will be needed again, privately preserve its tickets before initiating another task. No automatic ticket persistence. A single GET with `Range: bytes=0-4095` reads only that report. A 206 must have an exact consistent Content-Range and byte count; a 200 must fit the 4 KiB bound. A partial Korean UTF-8 code point at the range boundary is not decoded as garbage. Results are plain text with at most 1,000 characters, reported bytes and explicit truncation; binary/invalid/control text, inconsistent ranges and denied routes are refused. A 404 is `report_not_found`, not evidence that the task failed. `report_preview_observed` means the path's bounded text was observed, not verified task completion or file provenance. No re-send, polling, listing, arbitrary path, full download, PDF/XLSX, automatic attachment storage, or HUD routing. This is a bounded report preview, not full artifact recovery. Real entitlement, returned file and Android result are unverified. A full-file export would need a distinct approved binary transport and real device acceptance, not an enlarged generic webhook preview.

## Direct Android path

Upstream `android/musegadgetstest` is a phone-to-ESP32 camera/video test application; `android/lc3-kotlin` is codec code, not an Android cloud agent SDK. The published BLE gadget protocol includes token proof, setup and device-session framing; a phone-only gadget would need legitimate pairing, SDK token, supported Android peripheral mode, device-session implementation, consent, and real compatibility testing. No proprietary app credential extraction or spoofed manufacturer identity. Linux remains the only implemented bridge path here.

## Acceptance

First manually prepare a non-sensitive harmless question and reject the approval; confirm no new Muse chat. Then approve one request, confirm the side chat and acknowledgement in Muse, and compare the phone's reviewed result. If the existing optional readback is enabled and the current installed build contains #625, check that the appropriate readback button creates only a review, reject it first and verify no request was sent (the latest workspace task may change; retain the ticket privately if needed). Then explicitly approve a fresh readback of the original ticket, not a second delegate. Check the observed answer/report against the original Muse chat. A long-running task must not be marked complete on an acknowledgement or partial reply. The adapter is a candidate source integration only; real SDK account, network, Android UI, device, cost and ongoing task completion remain unverified.
