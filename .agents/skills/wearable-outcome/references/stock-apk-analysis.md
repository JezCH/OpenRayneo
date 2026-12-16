## Evidence-first stock APK analysis (on demand)

For unresolved stock-app parity, prefer an existing observed trace or direct code evidence over another speculative implementation. REA is an optional research tool, not an EDITH runtime dependency. Use it for E01/E03/E04/E05 when the next discriminating evidence requires APK analysis; keep the existing P0, ownership and review gates.

- Read the [REA 7.1.0 Android guide](https://github.com/morluto/rea/blob/rea-agents-7.1.0/docs/guides/android/android-analysis.md) and [Flutter guide](https://github.com/morluto/rea/blob/rea-agents-7.1.0/docs/guides/android/flutter-analysis.md). Verify the actual host's Node/JDK, CLI, free execution scope and access to the authorized local APK before installation; the release requires Node ^22.23.4, ^24.22.1 or >=26.12.1 and a separately supplied headless JADX 0.8.0 JAR for DEX analysis. Use a user-local isolated environment, no global setup or paid fallback. Pin the reviewed release; verify the JADX JAR against the upstream documented SHA-256. Do not download or upload proprietary APKs to public CI, third-party analysis services or this repository. No APK execution, credentials, access-control bypass, firmware changes or device modifications are authorized by this procedure.
- If available, use the CLI directly; no Work/Codex or new MCP server required. Example with an already installed compatible CLI and authorized APK (set APK to the absolute local path and REA_JADX_MCP_JAR to the verified JAR):

```sh
node --version
java -version
rea --version
sha256sum "$APK"
rea inspect-android-package "$APK"
rea identify-flutter-build "$APK"
rea search-android-classes "$APK" Navigation
# Use exact class/method names returned above, not guessed identifiers.
rea inspect-android-method "$APK" "$CLASS" "$METHOD"
rea trace-android-references "$APK" "$CLASS" --method-name "$METHOD"
```

- Flutter build identification/AOT inspection is partial static evidence, not recovered Dart source. Native analysis needs a separately supported provider (e.g. Ghidra); verify architecture, supported operations and exact binary hash. If REA is blocked, use existing JADX/ELF/trace evidence for the same discriminating question rather than making tool installation a prerequisite to all development.
- First apply to the earliest unresolved boundary after existing fixes: E01 compare stock navigation lifecycle with actual device evidence; E03 compare audio/ASR partial and final output, queue/transport/HUD timing; E04 compare feature readiness and wake/recovery. Use E05 only for a distinct unresolved recording path. Record APK version/hash, provider/version, exact symbol or offset, observed evidence vs inference, unresolved branch, existing EDITH owner/file and one falsifiable acceptance test. Keep raw evidence in the existing ignored analysis location; persist only lawful non-sensitive behavioral facts in existing canonical records. Reconstruct independently rather than copying proprietary code or assets; server/provider access cannot be inferred from static client code. Reuse existing evidence and PRs, no competing rewrite.
- Mark host setup, actual analysis, source adaptation, review/CI, main, release and physical acceptance separately. A CLI help response, inferred call graph or synthetic test alone is not stock parity. If host/APK access is unavailable, record the precise blocker in the existing board and continue independent authorized work.

