package com.samourai.sentinel.util

import com.samourai.wallet.SamouraiWalletConst
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the line-boundary contract for LogRedaction.redact: joining a
 * wrapped secret must not erase the newline that `\b` needs for
 * HEX_64, BASE58_ADDR, BECH32_ADDR, XPUB, PAYMENT_CODE and at=. A
 * value at the start or end of a line, including Timber's
 * `message + "\n" + stack` shape and the release crash file
 * (`stackTraceToString()`), stays masked, and the line structure of
 * those logs is kept. Wrapped secrets still redact.
 */
class LogRedactionJoinRegressionTest {

    private val txid = "4a5e1e4baab89f3a32518a88c31bc87f618f76673e2cc77ab2127b7afdeda33b"
    private val txid2 = "6b86b273ff34fce19d6b804eff5a3f5747ada4eaa22f1d49c01e52ddb7875b4b"
    private val p2pkh = "1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNa"
    private val bech32 = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
    private val xpub = "xpub6CUGRUonZSQ4TWtTMmzXdrXDtypWKiKrhko4egpiMZbpiaQL2jkwSB1icqYh2cfDfVxdx4df189oLKnC5fSwqPfgyP3hooxujYzAu3fDVmz"
    private val pcode = SamouraiWalletConst.samouraiDonationPCode
    private val token = "tok1234567890abcdef"

    /** TransactionsRepository via Timber 4.7.1 prepareLog (msg + "\n" + stack). */
    @Test
    fun timberMessageEndingInTxidStaysMaskedAndKeepsTheStackLine() {
        val t = IllegalStateException("labeler: no parent")
        val prepared = "badbank labeler failed: $txid\n" + t.stackTraceToString()
        val out = LogRedaction.redact(prepared)
        assertFalse(out.contains(txid))
        assertTrue(out.contains("HEX_REDACTED"))
        assertTrue("line break before the stack must stay", out.contains("\n") || out.contains("\r"))
        assertFalse(
            "joining must not glue the txid line onto the stack",
            out.contains("HEX_REDACTEDjava") || out.contains("HEX_REDACTEDat "),
        )
    }

    /** CrashReportingTree release error_dump.log: redact(t.stackTraceToString()). */
    @Test
    fun exceptionMessageEndingInTxidStaysMaskedInCrashFile() {
        val t = IllegalStateException("tx not found $txid")
        val out = LogRedaction.redact(t.stackTraceToString())
        assertFalse(out.contains(txid))
        assertTrue(out.contains("HEX_REDACTED"))
        assertFalse(out.contains("HEX_REDACTEDat ") || out.contains("HEX_REDACTEDjava"))
    }

    @Test
    fun exceptionMessageEndingInAddressStaysMaskedInCrashFile() {
        val t = IllegalStateException("unknown address $p2pkh")
        val out = LogRedaction.redact(t.stackTraceToString())
        assertFalse(out.contains(p2pkh))
        assertTrue(out.contains("ADDR_REDACTED"))
    }

    @Test
    fun txidsOnePerLineStayMasked() {
        val out = LogRedaction.redact("txids:\n$txid\n$txid2\n")
        assertFalse(out.contains(txid))
        assertFalse(out.contains(txid2))
        assertTrue(out.contains("HEX_REDACTED"))
        assertTrue(out.contains("txids:\nHEX_REDACTED\nHEX_REDACTED\n"))
    }

    @Test
    fun addressAtStartOrEndOfALineStaysMasked() {
        val out = LogRedaction.redact("addrs:\n$p2pkh\n$bech32\n")
        assertFalse(out.contains(p2pkh))
        assertFalse(out.contains(bech32))
        assertTrue(out.contains("ADDR_REDACTED"))
        assertTrue(out.contains("addrs:\nADDR_REDACTED\nADDR_REDACTED\n"))
    }

    @Test
    fun xpubAfterLabelLineStaysMasked() {
        val out = LogRedaction.redact("account 0\n$xpub")
        assertFalse(out.contains(xpub))
        assertTrue(out.contains("XPUB_REDACTED"))
        assertTrue(out.contains("account 0\nXPUB_REDACTED"))
    }

    @Test
    fun paymentCodeAfterLabelLineStaysMasked() {
        val out = LogRedaction.redact("paynym\n$pcode")
        assertFalse(out.contains(pcode))
        assertTrue(out.contains("PAYMENT_CODE_REDACTED"))
        assertTrue(out.contains("paynym\nPAYMENT_CODE_REDACTED"))
    }

    @Test
    fun atTokenAtTheStartOfALineStaysMasked() {
        val out = LogRedaction.redact("GET /v2/wallet\nat=$token")
        assertFalse(out.contains(token))
        assertTrue(out.contains("at=REDACTED"))
        assertTrue(out.contains("/wallet\nat=REDACTED"))
    }

    @Test
    fun paymentCodeSplitAcrossLinesIsRedacted() {
        val split = pcode.take(40) + "\n   " + pcode.drop(40)
        val out = LogRedaction.redact("stack: $split tail")
        assertFalse(out.contains(pcode.take(40)))
        assertFalse(out.contains(pcode.drop(40)))
        assertTrue(out.contains("PAYMENT_CODE_REDACTED"))
        assertTrue(out.contains(" tail"))
    }

    @Test
    fun crlfWrappedPaymentCodeIsMasked() {
        val out = LogRedaction.redact("stack: ${pcode.take(58)}\r\n   ${pcode.drop(58)} tail")
        assertFalse(out.contains(pcode.take(58)))
        assertFalse(out.contains(pcode.drop(58)))
        assertTrue(out.contains("PAYMENT_CODE_REDACTED"))
    }

    @Test
    fun txidSplitAcrossLinesIsRedacted() {
        val out = LogRedaction.redact("sync ${txid.take(32)}\n\t${txid.drop(32)} done")
        assertFalse(out.contains(txid.take(32)))
        assertFalse(out.contains(txid.drop(32)))
        assertTrue(out.contains("HEX_REDACTED"))
    }
}
