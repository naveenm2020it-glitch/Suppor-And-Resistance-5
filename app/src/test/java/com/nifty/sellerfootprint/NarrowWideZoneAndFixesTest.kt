package com.nifty.sellerfootprint

import com.nifty.sellerfootprint.data.AnalysisHistoryStore
import com.nifty.sellerfootprint.data.ExpiryResolver
import com.nifty.sellerfootprint.data.NseDataRepository
import com.nifty.sellerfootprint.data.NseReportFetcher
import com.nifty.sellerfootprint.data.NseReportNotFoundException
import com.nifty.sellerfootprint.data.NseReportParsers
import com.nifty.sellerfootprint.data.TempStorageManager
import com.nifty.sellerfootprint.data.TradingCalendarEngine
import com.nifty.sellerfootprint.engine.PatternDiscoveryEngine
import com.nifty.sellerfootprint.engine.ZoneDerivationEngine
import com.nifty.sellerfootprint.model.DailyVolatilityRecord
import com.nifty.sellerfootprint.model.IndexSnapshotRecord
import com.nifty.sellerfootprint.model.OptionContractRecord
import com.nifty.sellerfootprint.model.OptionSide
import com.nifty.sellerfootprint.model.ParticipantOiRecord
import com.nifty.sellerfootprint.model.PatternId
import com.nifty.sellerfootprint.model.SessionMarketData
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.time.LocalDate
import java.util.Locale

class NarrowWideZoneAndFixesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // ---------- wide band geometry ----------

    @Test
    fun wideBand_isExactly100Points_containsNarrowZone_andNeverCrossesSpot() {
        val spot = 24100.0
        // Support: narrow 23890-23900, and a support whose strike sits right under spot
        for ((lo, hi) in listOf(23890.0 to 23900.0, 24080.0 to 24095.0, 23600.0 to 23625.0)) {
            val (wl, wh) = ZoneDerivationEngine.computeWideBand(lo, hi, spot, isSupport = true)
            assertEquals(100.0, wh - wl, 1e-9)
            assertTrue(wl <= lo && wh >= hi)
            assertTrue("support band must stay below spot", wh < spot)
        }
        for ((lo, hi) in listOf(24300.0 to 24310.0, 24105.0 to 24120.0, 24700.0 to 24725.0)) {
            val (wl, wh) = ZoneDerivationEngine.computeWideBand(lo, hi, spot, isSupport = false)
            assertEquals(100.0, wh - wl, 1e-9)
            assertTrue(wl <= lo && wh >= hi)
            assertTrue("resistance band must stay above spot", wl > spot)
        }
    }

    // ---------- narrow zones stay narrow even with big premiums ----------

    @Test
    fun narrowZones_stayWithin30Points_evenWhenPremiumsAreLarge_andEveryZoneHasA100PointBand() {
        for (premiumScale in listOf(1.0, 5.0)) { // 5x premium used to create >50-pt zones that were rejected
            val (sessions, expiry) = buildSessions(premiumScale)
            val discovery = PatternDiscoveryEngine.runTwentyTwoSessionPipeline(sessions, expiry)
            val zones = ZoneDerivationEngine.deriveNarrowZones(sessions[21], sessions[20], expiry, discovery)
            for (z in listOf(zones.s1, zones.s2, zones.r1, zones.r2)) {
                assertTrue("${z.role} must be established (scale $premiumScale)", z.isEstablished)
                assertTrue("${z.role} narrow width ${z.widthPoints}", z.widthPoints!! in 10.0..30.0)
                assertEquals(100.0, z.wideUpperBoundary!! - z.wideLowerBoundary!!, 1e-9)
                assertTrue(z.wideLowerBoundary!! <= z.lowerBoundary!! && z.wideUpperBoundary!! >= z.upperBoundary!!)
            }
            assertTrue(zones.s1.wideUpperBoundary!! < 24100.0)
            assertTrue(zones.r1.wideLowerBoundary!! > 24100.0)
        }
    }

    // ---------- P6 veto / P7 filter must be live even if never seen in history ----------

    @Test
    fun p6VetoFiresOnSession22EvenWhenNeverSeenInSessions1To21() {
        val (sessions, expiry) = buildSessions(1.0)
        val discovery = PatternDiscoveryEngine.runTwentyTwoSessionPipeline(sessions, expiry)
        assertFalse(discovery.phase1LedgerA.any { it.patternId == PatternId.P6_SHORT_COVERING_CAPITULATION })
        val m = discovery.session22StrikeMatches.first { it.strikePrice == 24000.0 && it.optionType == OptionSide.CE }
        assertTrue(m.hasVetoSignal)
    }

    // ---------- top-20% persistence off-by-one ----------

    @Test
    fun secondLargestOiStrike_isCountedAsPersistent_onSmallChains() {
        val (sessions, expiry) = buildSessions(1.0)
        val discovery = PatternDiscoveryEngine.runTwentyTwoSessionPipeline(sessions, expiry)
        val s2Wall = discovery.session22Metrics.first { it.strikePrice == 23700.0 && it.optionType == OptionSide.PE }
        assertTrue("23700 PE persistence=${s2Wall.persistenceSessions}", s2Wall.persistenceSessions >= 2)
    }

    // ---------- FOVOLT real headers carry formulas ----------

    @Test
    fun fovolt_parsesRealHeadersThatContainFormulas() {
        val csv = "Date,Symbol,Underlying Close Price (A),Underlying Previous Day Close Price (B)," +
            "Underlying Log Returns (C) = LN(A/B),Previous Day Underlying Volatility (D)," +
            "Current Day Underlying Daily Volatility (E) = Sqrt(0.995*D*D + 0.005*C*C)," +
            "Underlying Annualised Volatility (F) = E*Sqrt(365),Applicable Annualised Volatility (M) = Maximum of F or L\n" +
            "09-Mar-2026,NIFTY,24150.50,24055.25,0.00395,0.0082,0.0085,0.1624,0.1700\n"
        val rec = NseReportParsers.parseFoVolatilityCsv(csv, LocalDate.of(2026, 3, 9))
        assertNotNull(rec)
        assertEquals(0.0085, rec!!.dailyVolatility, 1e-9)
        assertEquals(24150.50, rec.underlyingClose, 1e-9)
    }

    // ---------- monthly expiry flag ----------

    @Test
    fun monthlyExpiry_followsExchangeRule_notLastListedWeekly() {
        assertTrue(ExpiryResolver.isMonthlyExpiry(LocalDate.of(2026, 12, 29)))
        assertFalse(ExpiryResolver.isMonthlyExpiry(LocalDate.of(2026, 12, 22)))
        assertFalse(ExpiryResolver.isMonthlyExpiry(LocalDate.of(2027, 1, 12))) // a weekly listed early must not look monthly
    }

    // ---------- history survives non-US locales ----------

    @Test
    fun historyStore_roundTripsUnderCommaDecimalLocale() {
        val old = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val (sessions, expiry) = buildSessions(1.0)
            val discovery = PatternDiscoveryEngine.runTwentyTwoSessionPipeline(sessions, expiry)
            val zones = ZoneDerivationEngine.deriveNarrowZones(sessions[21], sessions[20], expiry, discovery)
            val store = AnalysisHistoryStore(tempFolder.newFolder("hist"))
            val result = com.nifty.sellerfootprint.model.AnalysisResult(
                selectedTradingDate = sessions[21].tradeDate,
                selectedExpiry = com.nifty.sellerfootprint.model.ExpiryOption(expiry, 16, true, 1, 1),
                availableExpiries = emptyList(),
                niftyClose = 24100.5, niftyPointsChange = 0.0, niftyPercentChange = 0.0,
                niftyHigh = 24140.0, niftyLow = 24040.0, indiaVix = null, dataStatusMessage = "",
                lastAnalyzedTimestamp = java.time.LocalDateTime.of(2026, 3, 1, 9, 0),
                s1 = zones.s1, s2 = zones.s2, r1 = zones.r1, r2 = zones.r2,
                auditSummary = com.nifty.sellerfootprint.model.ResearchAuditSummary(
                    emptyList(), 0.0, 0.0, 0, 0, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
                    emptyList(), emptyList(), "", "", "", "", "", emptyList()
                )
            )
            store.recordAnalysis(result)
            val loaded = store.loadHistory()
            assertEquals(1, loaded.size)
            assertEquals(24100.5, loaded[0].niftyClose, 1e-9)
        } finally {
            Locale.setDefault(old)
        }
    }

    // ---------- repository: holiday is skipped, network failure is NOT silently skipped ----------

    @Test
    fun repository_skipsRealHolidays_butFailsLoudlyOnNetworkErrors() = runTest {
        val target = LocalDate.of(2026, 3, 9)
        val badDate = LocalDate.of(2026, 3, 4)

        val holidayRepo = NseDataRepository(
            ScriptedFetcher(badDate, NseReportNotFoundException("HTTP 404")), TempStorageManager(tempFolder.newFolder("c1"))
        )
        val ok = holidayRepo.fetchTwentyTwoSessionDataset(target) {}
        assertTrue(ok.isSuccess)
        assertTrue(badDate in ok.getOrThrow().skippedNonTradingDates)
        assertEquals(22, ok.getOrThrow().sessions.size)

        val flakyRepo = NseDataRepository(
            ScriptedFetcher(badDate, IOException("HTTP 503")), TempStorageManager(tempFolder.newFolder("c2"))
        )
        val bad = flakyRepo.fetchTwentyTwoSessionDataset(target) {}
        assertTrue(bad.isFailure)
        assertTrue(bad.exceptionOrNull()!!.message!!.contains("2026-03-04"))
    }

    // ---------- helpers ----------

    private class ScriptedFetcher(private val failDate: LocalDate, private val failure: Throwable) : NseReportFetcher {
        override fun downloadUdiffBhavcopyCsv(tradeDate: LocalDate): Result<String> {
            if (tradeDate == failDate) return Result.failure(failure)
            val sb = StringBuilder("TradDt,FinInstrmTp,TckrSymb,XpryDt,FininstrmActlXpryDt,StrkPric,OptnTp,OpnPric,HghPric,LwPric,ClsPric,PrvsClsgPric,UndrlygPric,SttlmPric,OpnIntrst,ChngInOpnIntrst,TtlTradgVol,TtlTrfVal,TtlNbOfTxsExctd,NewBrdLotQty\n")
            val expiry = LocalDate.of(2026, 3, 10)
            for (k in listOf(24000, 24100, 24200)) {
                sb.append("$tradeDate,IDO,NIFTY,$expiry,$expiry,$k,PE,75,80,60,62,74,24150.0,62,250000,26000,975000,60450000,2500,65\n")
                sb.append("$tradeDate,IDO,NIFTY,$expiry,$expiry,$k,CE,72,78,58,60,71,24150.0,60,260000,32500,975000,58500000,2500,65\n")
            }
            return Result.success(sb.toString())
        }
        override fun downloadParticipantOiCsv(tradeDate: LocalDate): Result<String> = Result.failure(IOException("n/a"))
        override fun downloadIndexSnapshotCsv(tradeDate: LocalDate): Result<String> =
            Result.success("Index Name,Open Index Value,High Index Value,Low Index Value,Closing Index Value,Points Change,Change(%)\nNifty 50,24100.0,24190.0,24080.0,24150.0,45.0,0.19\n")
        override fun downloadFoVolatilityCsv(tradeDate: LocalDate): Result<String> = Result.failure(IOException("n/a"))
    }

    private fun buildSessions(premiumScale: Double): Pair<List<SessionMarketData>, LocalDate> {
        val start = LocalDate.of(2026, 2, 1)
        val expiry = LocalDate.of(2026, 3, 10)
        val sessions = (0 until 22).map { idx ->
            val date = start.plusDays(idx.toLong())
            val spot = 24100.0
            val contracts = mutableListOf<OptionContractRecord>()
            for (k in listOf(22800.0, 23700.0, 23900.0, 24000.0, 24100.0, 24300.0, 24500.0, 25400.0)) {
                val peOi = when (k) { 23900.0 -> 14000L; 23700.0 -> 12500L; 22800.0 -> 9000L; else -> 2200L }
                val peDelta = when (k) { 23900.0 -> 3400L; 23700.0 -> 2800L; 22800.0 -> 2500L; else -> 150L }
                val peSettle = if (k == 22800.0) 6.5 else 48.0 * premiumScale
                val ceOi = when (k) { 24300.0 -> 15000L; 24500.0 -> 13000L; 25400.0 -> 8500L; else -> 2100L }
                val ceDelta = when (k) {
                    24300.0 -> 3600L; 24500.0 -> 2900L
                    24000.0 -> if (idx == 21) -4200L else 200L
                    else -> 140L
                }
                val ceSettle = if (k == 25400.0) 5.5 else 46.0 * premiumScale
                val cePrev = if (k == 24000.0 && idx == 21) 80.0 else 62.0 * premiumScale
                val ceCur = if (k == 24000.0 && idx == 21) 145.0 else ceSettle
                contracts.add(contract(date, expiry, k, OptionSide.PE, spot, peOi, peDelta, peSettle, peSettle + 14.0))
                contracts.add(contract(date, expiry, k, OptionSide.CE, spot, ceOi, ceDelta, ceCur, cePrev))
            }
            val proShort = 500_000L + idx * 12_000L
            SessionMarketData(
                sessionIndex = idx + 1, tradeDate = date, contracts = contracts,
                participantOi = listOf(
                    ParticipantOiRecord(date, "Pro", 300_000L, 300_000L, proShort, proShort),
                    ParticipantOiRecord(date, "FII", 250_000L, 250_000L, proShort, proShort)
                ),
                indexSnapshot = IndexSnapshotRecord(date, 24060.0, 24140.0, 24040.0, spot, 35.0, 0.15, 13.4),
                volatilityRecord = DailyVolatilityRecord(date, spot, 0.0085, 0.1624)
            )
        }
        return sessions to expiry
    }

    private fun contract(
        tradeDate: LocalDate, expiryDate: LocalDate, strike: Double, side: OptionSide, spot: Double,
        oiLots: Long, deltaOiLots: Long, settle: Double, prevClose: Double
    ) = OptionContractRecord(
        tradeDate = tradeDate, expiryDate = expiryDate, strikePrice = strike, optionType = side,
        openPrice = prevClose, highPrice = maxOf(prevClose, settle) + 5.0, lowPrice = minOf(prevClose, settle) - 5.0,
        closePrice = settle, prevClosePrice = prevClose, settlePrice = settle, underlyingPrice = spot,
        openInterestUnits = oiLots * 65L, changeInOiUnits = deltaOiLots * 65L,
        totalTradedVolumeUnits = maxOf(kotlin.math.abs(deltaOiLots) * 4L, 1000L) * 65L,
        totalTurnoverValue = 50_000_000.0, totalTradesExecuted = 1500L, lotSize = 65
    )
}
