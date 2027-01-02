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
| OCR capture and parsing | `AutoScreenshotOcrService`, `ScreenshotOcrParser`, existing order upsert | No APP-event/OCR-result handoff into runtime yet | APP OCR preserved; AI anomaly analysis is a gap |
| Timers / order duration / legal-difference calculation | Existing APP timer and `DiffEngine` paths | Report parser can select related read queries; calculations remain in APP | APP logic preserved; broader natural-language query coverage needs tests |
| Backup / restore | Existing manual UI and backup managers | Voice backup request is denied by core operation | Manual APP path preserved; voice operation intentionally unavailable |
| Order status / cancel / timestamp changes | Existing manual APP controls | Core denies voice mutation operations | Manual APP path preserved; voice mutation intentionally unavailable |
| Startup health checks | Existing `StartupSelfCheck` checks overlay/OCR/voice prerequisites | Core startup diagnostics now probe conversation, navigation intent and report parser | Core checks added; full device lifecycle check remains pending |
| Proactive delivery monitoring | Existing OCR/background heartbeat and overlay refresh | No structured APP-event stream into runtime yet | Partial: service health monitoring exists; semantic order anomaly reminders are not wired |

## Remaining blockers before calling this a complete takeover

1. **Remove host-side semantic leftovers.** `OverlayService.handleVoiceUtterance` still extracts cash amount/order ordinal and handles a completed-order follow-up date/ordinal. Those are decision/parsing responsibilities that should move into core contracts; host should receive structured operation data and execute only.
2. **Connect APP events to core.** OCR/order updates currently remain in the APP path. `InputSource.APP_EVENT` exists but no verified event bridge feeds OCR results or order changes into `AssistantRuntime`.
3. **Implement evidence-based proactive checks.** The current heartbeat recovery is not the same as detecting cash-order inconsistencies or order amount/time/distance anomalies. Add only checks grounded in existing APP data and the user's approved scope.
4. **Complete tire-pressure source integration.** Saved manual baseline can be queried; live sensor values require the sensor's actual binding/configuration and must not be fabricated.
5. **Exercise natural speech and follow-ups.** `LocalAiEngine` is currently a deterministic offline rule-based engine, not a general LLM. Test Taiwanese colloquial phrasing, jokes, negation, ambiguous requests and multi-turn references; don't claim broad semantic understanding until these pass.
6. **Run verification.** Build and signing verification must pass; then regression-test on the POCO F5 Pro for ASR, TTS, Bluetooth, background floating ball, OCR recovery, navigation, queries and guarded cash writes.

## Protected files and boundaries

- Do not change `OrderStore.kt`, `AndroidManifest.xml`, OCR parser rules, timer formulas, legal-difference formula, stacked-order grouping, SAF restore or manual cash UI merely to make the core integration easier.
- Do not change `poco-f5-2` or `poco-f5-Local-AI` during this Voice-Control integration.
- Do not merge this draft PR or replace the installed app until the signed build and device regression are verified.
