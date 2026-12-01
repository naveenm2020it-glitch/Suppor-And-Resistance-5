# Fix log (this revision)

## Zones: narrow + 100-pt wide
* Narrow zone is now always 10-30 pts (premium cushion clamped to 10-25 pts + 5-pt wick buffer).
  Before, a cushion above 50 pts was not clamped, so any near-ATM strike (premium x 0.22-0.35 > 50) produced an
  oversized zone that was rejected as INCONCLUSIVE and also blocked S2/R2.
* Runs of adjacent strikes no longer widen the zone or get rejected: the dominant strike's narrow zone is kept and the
  other strikes are listed as supporting evidence.
* Every established zone also carries a **100-pt wide band** (`wideLowerBoundary / wideUpperBoundary`) centred on the
  narrow zone, never crossing spot, always containing the narrow zone (`ZoneDerivationEngine.computeWideBand`).
  The UI card shows both.

## Bugs fixed
| # | Where | Bug | Fix |
|---|-------|-----|-----|
| 1 | `AnalysisOrchestrator` | Whole 22-session pipeline ran on the Main thread (UI freeze / ANR) and any exception crashed the app | Runs on `Dispatchers.Default`, exceptions become `Result.failure` |
| 2 | `PatternDiscoveryEngine` | P6 (short-covering veto) and P7 (tail filter) were dropped unless they had already triggered in Sessions 1-21, so a first-time capitulation on Session 22 was NOT vetoed | P6/P7 always active |
| 3 | `MultiStrikeAnalyzer` | "Top 20% OI" used `floor(n*0.2)-1`; on small chains only the single top strike counted as persistent, so S2/R2 walls lost their evidence | `ceil`, min 1 |
| 4 | `MultiStrikeAnalyzer` | Persistence re-filtered every prior session's full chain for every strike | Indexed once per call (about 2x faster on the desktop JVM, more on a phone) |
| 5 | `NseReportParsers` | FOVOLT header lookup was an exact match, but real NSE headers contain formulas, so the file was always discarded and volatility fell back to a default | Prefix match |
| 6 | `NseDataRepository` | Any download failure (timeout, 403, 503) was treated as a holiday and silently shifted the 22-session window | Only genuine 404 / `NseReportNotFoundException` is skipped; other errors abort with a clear message |
| 7 | `NseNetworkClient` | No retry on transient errors | 3 attempts with back-off on I/O errors, 429 and 5xx |
| 8 | `TempStorageManager` / repository | Non-atomic cache write; a truncated file was trusted forever | Write-then-rename; corrupt cached Bhavcopy is deleted and re-downloaded once |
| 9 | `AnalysisHistoryStore` | `String.format("%.2f")` is locale-dependent; comma-decimal locales made saved history unreadable | `Locale.US` |
| 10 | `ExpiryResolver` | "Monthly" = last expiry *listed* in the month, mislabelling weeklies when next month was only partly listed | Exchange rule: last Tuesday (Thursday before Sep 2025), holiday-adjusted |
| 11 | `MainViewModel` | Overlapping analysis runs (date/expiry change, history tap) raced each other | Previous job cancelled |
| 12 | `NseReportParsers` (legacy) | Legacy `prevClosePrice` was set to today's close | 0 (unknown) |
| 13 | CI | `.github/workflows/build-apk.yml` documented in README but missing | Added |

## Verification actually performed
* Core engine, parsers, calendar, storage, repository and orchestrator compiled with kotlinc 1.9.24 and all
  17 unit tests passed (8 original, 1 original that failed before the fixes, 8 new regression tests) using a
  JUnit/coroutines shim.
* Not verified here: the Jetpack Compose UI and the Gradle/Android APK build (no Android SDK / Maven access in the
  sandbox). Run the GitHub Action or `gradle testDebugUnitTest assembleDebug` to confirm.
