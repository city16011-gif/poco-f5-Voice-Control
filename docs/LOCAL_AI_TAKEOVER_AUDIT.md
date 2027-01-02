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
| OCR capture and parsing | `AutoScreenshotOcrService`, `ScreenshotOcrParser`, existing order upsert | OCR service sends order ID, cash marker, fare, distance and parsed minutes to `AssistantRuntime.observeOcrOrder` | Connected: one-time cash reminder and missing/nonpositive field warning; historical comparison and richer anomaly detection remain open |
| Timers / order duration / legal-difference calculation | Existing APP timer and `DiffEngine` paths | Report parser can select related read queries; calculations remain in APP | APP logic preserved; broader natural-language query coverage needs tests |
| Backup / restore | Existing manual UI and backup managers | Voice backup request is denied by core operation | Manual APP path preserved; voice operation intentionally unavailable |
| Order status / cancel / timestamp changes | Existing manual APP controls | Core denies voice mutation operations | Manual APP path preserved; voice mutation intentionally unavailable |
| Startup health checks | Existing `StartupSelfCheck` checks overlay/OCR/voice prerequisites | `VoiceAssistantCore.start()` runs core diagnostics for conversation, navigation, cash parsing, date parsing, today's orders, cash/period queries, denied mutation and report detail parsing | Connected at OverlayService startup; diagnostics currently log failure, and full device lifecycle regression remains pending |
| Proactive delivery monitoring | Existing OCR/background heartbeat and overlay refresh | No structured APP-event stream into runtime yet | Partial: service health monitoring exists; semantic order anomaly reminders are not wired |

## Remaining blockers before calling this a complete takeover

1. **Finish eliminating host-side decision logic.** Cash amount/ordinal parsing, completed-order date and detail parsing, the 30-second completed-order follow-up state, report period/metric routing (week, last week, month, last month and biweek), and cash-stat versus amount-bearing request routing have moved into `LocalAiEngine` / `AssistantRuntime`. A scan of `OverlayService` confirms no remaining `contains("...`) keyword router in the voice handler; it dispatches typed core operations and invokes APP data/UI adapters. The host resolves core-selected order references against `OrderStore` and performs only the permitted read/write.
2. **Expand APP-event coverage.** OCR now forwards newly parsed order metadata to the core runtime. The core proactively checks each new OCR order once: it reminds when OCR marks it as cash but no manual cash amount exists, and flags missing/nonpositive fare, distance or an explicitly present invalid time value. It does not yet compare values against historical patterns or detect all timing anomalies.
3. **Implement broader evidence-based proactive checks.** Cash-order reminder is connected; amount/time/distance anomaly checks remain to be added carefully using actual OCR fields and existing APP rules.
4. **Complete tire-pressure source integration.** Saved manual baseline can be queried; live sensor values require the sensor's actual binding/configuration and must not be fabricated.
5. **Exercise natural speech and follow-ups.** `LocalAiEngine` is currently a deterministic offline rule-based engine, not a general LLM. Test Taiwanese colloquial phrasing, jokes, negation, ambiguous requests and multi-turn references; don't claim broad semantic understanding until these pass.
6. **Run verification.** Build and signing verification passed for head `97e0cf752adaae8d56d9e0b212a9a11df2a2d708` (run `53311109967`); regression-test on the POCO F5 Pro for ASR, TTS, Bluetooth, background floating ball, OCR recovery, navigation, queries and guarded cash writes remains pending.

## Protected files and boundaries

- Do not change `OrderStore.kt`, `AndroidManifest.xml`, OCR parser rules, timer formulas, legal-difference formula, stacked-order grouping, SAF restore or manual cash UI merely to make the core integration easier.
- Do not change `poco-f5-2` or `poco-f5-Local-AI` during this Voice-Control integration.
- Do not merge this draft PR or replace the installed app until the signed build and device regression are verified.
