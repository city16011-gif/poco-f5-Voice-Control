# Local-AI takeover audit — Voice-Control

Base: `main@2ab66b56e2c331fe33b458d03776e6ceb5d68dd5`  
Working branch: `takeover/new-core-primary`  
Rule: **replace the decision core, preserve the APP's native hands, mouth, data and UI.**

## Architecture boundary

- `core/` owns the conversation runtime, intent/operation decision, dialogue context, skill availability decision and action authorization.
- `VoiceAssistantCore.kt` is the Android bridge to that runtime.
- `OverlayService.kt` remains the execution adapter: it owns Android speech I/O, TTS, overlay UI, existing APP navigation calls and calls into existing APP data functions.
- `OrderStore`, OCR, report calculations, timers, backup/restore and manual controls remain APP capabilities. They are not to be rewritten as a second assistant.
- Voice writes are limited to cash entry for an explicitly identified order and amount, followed by exact next-turn「確認」. Order-state changes, voice backup and time mutation remain denied.

## Operation authorization contract

- Every executable `AssistantOperation` is declared by exactly one registered skill through `SkillDescriptor.operations`; natural-language phrase matching is not used as the final authorization decision.
- `AssistantRuntime` resolves the parsed operation to a skill only when all required capabilities and permissions are granted. Missing or ambiguous mappings produce clarification and are not dispatched.
- `OverlayService` dispatches an operation only when the core returns `PROPOSE_SKILL`; explicit restricted operations return `DECLINE` and are routed only to the safe refusal response.
- The current executable map covers the 28 allowed APP operations across cash-write, read-query, navigation, home-controls and settings-controls skills. The four restricted operations are APP backgrounding, order mutation, backup and time mutation.
- Dated report questions are also resolved to the read-only period-report operation before host dispatch, so a report parser result cannot bypass the registered read permission.
- Startup diagnostics verify every allowed operation maps to its expected skill and all restricted operations remain unavailable. Core unit tests verify operation matching fails when either capability or permission is absent, and that runtime dispatch decisions distinguish an allowed navigation action from restricted backgrounding.

## Capability crosswalk

| Existing APP capability | Existing native implementation | New-core connection | Current status |
|---|---|---|---|
| Voice capture / wake / double-tap / timeout | `OverlayService` SpeechRecognizer lifecycle | Speech transcript enters `VoiceAssistantCore.interpret` | Preserved host path; device regression still required |
| TTS / Bluetooth audio route / speech animation | `OverlayService` TTS and audio route | Core response is spoken by existing TTS adapter | Preserved; device regression still required |
| Floating ball show/hide | `OverlayService` overlay root | Core operations dispatch to existing overlay controls | Connected |
| APP foreground and tab navigation | `openMainActivity`, existing tab intent | Core operations select home/report/completed/settings | Connected |
| Today / date / period statistics | `ReportQueryParser`, existing report reply functions | Core parses report date/metric; host reads existing store | Connected, query coverage still needs test cases |
| Completed page and completed-order lookup | `OrderStore.getCompletedOrdersByDate`, existing reply functions | Core distinguishes completed-order query; host reads existing data | Connected |
| Today's all orders (active + completed) | `OrderStore.getAllOrders` | `QUERY_TODAY_ORDERS` routes to host read adapter, Uber day uses 04:00 boundary | Newly connected; build/test pending |
| Cash statistics | Existing report/stat functions | Core selects cash-stat operation; host reads existing data | Connected |
| Cash entry | Existing `OrderStore.updateManualCash` | Core proposes cash-write skill; safety gate authorizes exact order/amount only after「確認」 | Connected with confirmation gate |
| Tire pressure preferences | `TirePressurePrefs` | Core selects tire-pressure query; host reads saved front/rear values | Basic saved-value query connected; sensor live-data integration not configured |
| OCR capture and parsing | `AutoScreenshotOcrService`, `ScreenshotOcrParser`, existing order upsert | OCR service sends order ID, cash marker, fare, distance and parsed minutes to `AssistantRuntime.observeOcrOrder` | Connected for each newly parsed order; core checks finite/positive fare, distance and minutes, cash amount validity, and deduplicates reminders per session. Historical comparison still requires a trusted APP-provided history snapshot. |
| Timers / order duration / legal-difference calculation | Existing APP timer and `DiffEngine` paths | Report parser can select related read queries; calculations remain in APP | APP logic preserved; broader natural-language query coverage needs tests |
| Backup / restore | Existing manual UI and backup managers | Voice backup request is denied by core operation | Manual APP path preserved; voice operation intentionally unavailable |
| Order status / cancel / timestamp changes | Existing manual APP controls | Core denies voice mutation operations | Manual APP path preserved; voice mutation intentionally unavailable |
| Startup health checks and recovery | Existing StartupSelfCheck, OverlayService heartbeat guard and OCR service heartbeat | Core startup diagnostics run through VoiceAssistantCore; startup check retries unhealthy overlay/OCR services once, then verifies fresh heartbeats. Spoken「自檢」also attempts overlay reattachment, core restart and OCR restart, waits, then runs the full report | Recovery-and-recheck loop implemented; failures are reported with reasons. Android background restrictions, permission denial and hardware faults may remain non-recoverable and require user action; device regression remains pending |
| Proactive delivery monitoring | Existing OCR/background heartbeat and overlay refresh | OCR order metadata is forwarded to the core and evaluated once | Partial: OCR field-integrity and cash reminders are active; cross-order historical trends and real-time sensor events are not connected. Heartbeat proves observer liveness only, not end-to-end OCR success. |

## Natural-language read coverage

- Relative-date shorthand such as「昨天收入」and「前天工時」is classified as a read query. Follow-ups such as「那現金」reuse the last report date and still pass through the read-query skill permission gate.
- Period queries cover today, this week, last week, this month, last month and the configured 14-day biweekly period. Metrics include net income, gross fare, cash, bonus/reward, completed count, distance, work duration, law difference, per-kilometer rate, average fare, average hourly rate and full report.
- Today and biweekly voice income are calculated from the selected completed-order range; this avoids returning the weekly accumulator for a daily or 14-day question. This-week and saved last-week behavior remain aligned with the APP's existing weekly accumulator/snapshot.
-「看每一筆訂單的明細」routes to the existing read-only today-order summary. Completed-date queries open the matching calendar date; ordinal follow-ups select the same newest-first order numbering used by the completed list.

## Self-check and recovery behavior

- On each new APP foreground session, StartupSelfCheck checks the prior overlay/OCR health snapshot, requests startup for enabled services, waits for fresh heartbeats, retries an unhealthy service once, and verifies again before reporting.
- A spoken「自檢」is routed by the new core to the existing host diagnostic adapter. The adapter attempts safe recovery of the overlay window, restarts the core if it is not ready, and restarts the OCR monitor only when the user had enabled it and the required gallery permission remains granted.
- The manual diagnostic waits for service startup, then records the final diagnostic report and recovery outcome. A start request alone is never treated as proof of recovery.
- Recovery does not silently grant permissions, start microphone capture, change Bluetooth routing, alter order data, or bypass Android background-execution restrictions. If a service still has no fresh heartbeat, the report identifies it as unrecovered and gives the reason/action needed.
- Heartbeats prove service-loop liveness, not successful OCR recognition of every screenshot. Hardware-dependent voice/BT behavior and actual screenshot recognition still require device validation.

## Remaining work and verification boundaries

1. **Historical OCR anomaly comparison.** Core now rejects non-finite and non-positive OCR fare/distance/time values, validates cash amounts and prevents duplicate reminders per order during a session. It cannot safely compare with previous orders until the APP supplies a read-only, timestamped history snapshot with explicit field provenance; no history is fabricated in core.
2. **Broader proactive APP-event coverage.** OCR order events are connected. Other app lifecycle and order-state events are not yet a structured stream into the core. Add only events that the existing APP can reliably emit without changing OrderStore or the OCR parser.
3. **Tire-pressure live data.** The core can route a query to the existing saved front/rear baseline. Live values remain unavailable until the actual sensor is paired and its protocol/binding is implemented; never report the saved baseline as a live reading.
4. **Natural language coverage.** The engine is a deterministic offline rule-based engine, not a general LLM. Colloquial phrasing, negation, jokes, ambiguity and multi-turn follow-ups need ongoing test expansion; unsupported or ambiguous requests must not trigger actions.
5. **Full integration verification.** CI can verify compile/tests/signing. It cannot prove ASR, TTS, Bluetooth routing, floating-ball interaction, Android background lifecycle or actual gallery OCR end-to-end without a device. OCR heartbeat indicates observer liveness only.
6. **Host adapter boundary.** Remaining host-side checks that validate a selected order, enforce pending confirmation, and call existing APP APIs are execution/data-safety responsibilities, not legacy semantic routing. Do not move Android UI, speech I/O, OrderStore writes or business calculations into the portable core.

## Protected files and boundaries

- Do not change `OrderStore.kt`, `AndroidManifest.xml`, OCR parser rules, timer formulas, legal-difference formula, stacked-order grouping, SAF restore or manual cash UI merely to make the core integration easier.
- Do not change `poco-f5-2` or `poco-f5-Local-AI` during this Voice-Control integration.
- Do not merge this draft PR or replace the installed app until the signed build and device regression are verified.

## Expanded native voice-control routes

The voice host now routes additional requests to the same native UI handlers used by the APP buttons. These are UI-entry actions only; they do not silently write settings or order data.

| Voice request | Existing native handler | Safety boundary |
|---|---|---|
| 「開始監聽截圖」 | MainActivity screenshot-monitor permission flow | Android permission must still be granted by the user |
| 「重新讀取截圖」 | Existing latest-screenshot OCR flow | Existing gallery/source selection behavior is preserved |
| 「切到外送模式」 / 「切換手動模式」 | Existing home mode selector | Changes the visible input mode only |
| 「設定專法參數」 | Existing law-configuration dialog | User reviews and taps Save in the native dialog |
| 「設定前後輪胎壓」 | Existing tire-pressure dialog | User reviews and taps Save in the native dialog |
| 「修改總收入」 | Existing total-income editor | User reviews and confirms in the native dialog |
| 「查看雙週結算」 | Existing biweekly settlement drawer | Read-only expansion |
| 「互換夾疊截圖」 | Existing stacked screenshot swap mode | User must select two orders from the same stacked group in the UI |

Additional native controls are now routed as well: voice can expand/collapse the active-order list, open the manual-order input mode, open the biweekly settlement-entry dialog (the user still confirms settlement), and open the completed-calendar page at the requested date/order. These remain UI-entry actions; no order status or settlement record is silently written.

These routes are included in the core route self-check and LocalAiEngineTest. They reuse MainActivity's existing methods via an explicit voice-action intent; the portable core does not call Android UI or persistence APIs.

Order cancellation, pickup/delivery status changes, backup/restore, and timestamp edits remain explicitly denied by voice. Cash entry remains a separate exact-order/exact-amount confirmation flow.

The expanded route set is not the final definition of full APP coverage. Any remaining native control that is safe to expose should be mapped to an explicit operation, host adapter, and test; operations that mutate orders or perform destructive backup/time changes remain restricted.
