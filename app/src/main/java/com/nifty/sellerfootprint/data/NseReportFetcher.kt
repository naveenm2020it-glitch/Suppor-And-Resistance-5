package com.nifty.sellerfootprint.data

import java.io.IOException
import java.time.LocalDate

/** Every candidate archive URL answered HTTP 404: holiday / report not (yet) published. */
class NseReportNotFoundException(message: String) : IOException(message)

interface NseReportFetcher {
    fun downloadUdiffBhavcopyCsv(tradeDate: LocalDate): Result<String>
    fun downloadParticipantOiCsv(tradeDate: LocalDate): Result<String>
    fun downloadIndexSnapshotCsv(tradeDate: LocalDate): Result<String>
    fun downloadFoVolatilityCsv(tradeDate: LocalDate): Result<String>
}
