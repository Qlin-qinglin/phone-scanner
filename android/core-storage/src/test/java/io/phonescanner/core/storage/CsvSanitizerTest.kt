package io.phonescanner.core.storage

import org.junit.Assert.assertEquals
import org.junit.Test

class CsvSanitizerTest {
    @Test
    fun neutralizesFormulaPrefixesIncludingLeadingWhitespaceAndTabs() {
        assertEquals("\"'=CMD|' /C calc'!A0\"", CsvSanitizer.escapeCsvCell("=CMD|' /C calc'!A0"))
        assertEquals("\"'+1+1\"", CsvSanitizer.escapeCsvCell("+1+1"))
        assertEquals("\"'-2+3\"", CsvSanitizer.escapeCsvCell("-2+3"))
        assertEquals("\"'@SUM(1+1)\"", CsvSanitizer.escapeCsvCell("@SUM(1+1)"))
        assertEquals("\"'  =HYPERLINK(\"\"http://evil\"\")\"", CsvSanitizer.escapeCsvCell("  =HYPERLINK(\"http://evil\")"))
        assertEquals("\"'\t=1+1\"", CsvSanitizer.escapeCsvCell("\t=1+1"))
    }

    @Test
    fun preservesNormalBarcodesChineseAndEmojiVerbatim() {
        assertEquals("\"6951957218533\"", CsvSanitizer.escapeCsvCell("6951957218533"))
        assertEquals("\"0001234567890\"", CsvSanitizer.escapeCsvCell("0001234567890"))
        assertEquals("\"小米13无线扫码枪 🚀\"", CsvSanitizer.escapeCsvCell("小米13无线扫码枪 🚀"))
        assertEquals("\"https://example.org/a?b=1\"", CsvSanitizer.escapeCsvCell("https://example.org/a?b=1"))
    }

    @Test
    fun outboxProtectionShieldsUnackedBleEventsAndAllowsAckedDeletion() {
        val pendingBle = io.phonescanner.core.model.ScanEvent(
            rawText = "A",
            symbology = io.phonescanner.core.model.BarcodeSymbology.QR_CODE,
            outputMode = io.phonescanner.core.model.OutputMode.DATA_ONLY,
            outputStatus = io.phonescanner.core.model.OutputStatus.PENDING
        )
        val sentBle = pendingBle.copy(outputStatus = io.phonescanner.core.model.OutputStatus.SENT_DATA)
        val failedBle = pendingBle.copy(outputStatus = io.phonescanner.core.model.OutputStatus.FAILED)
        val ackedBle = pendingBle.copy(outputStatus = io.phonescanner.core.model.OutputStatus.ACKNOWLEDGED)
        val clipEv = pendingBle.copy(
            outputMode = io.phonescanner.core.model.OutputMode.CLIPBOARD_ONLY,
            outputStatus = io.phonescanner.core.model.OutputStatus.COPIED_TO_CLIPBOARD
        )

        org.junit.Assert.assertTrue(OutboxProtection.isProtectedUnackedBleEvent(pendingBle))
        org.junit.Assert.assertTrue(OutboxProtection.isProtectedUnackedBleEvent(sentBle))
        org.junit.Assert.assertTrue(OutboxProtection.isProtectedUnackedBleEvent(failedBle))
        org.junit.Assert.assertFalse(OutboxProtection.isProtectedUnackedBleEvent(ackedBle))
        org.junit.Assert.assertFalse(OutboxProtection.isProtectedUnackedBleEvent(clipEv))
    }
}
