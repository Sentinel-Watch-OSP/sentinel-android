package com.samourai.sentinel.send;

import timber.log.Timber;

import com.samourai.sentinel.core.SentinelState;
import com.samourai.sentinel.util.FormatsUtil;
import com.samourai.wallet.send.MyTransactionOutPoint;

import org.apache.commons.lang3.tuple.Triple;
import org.bitcoinj.core.Address;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Vector;

public class FeeUtil extends com.samourai.wallet.util.FeeUtil {

    private static String[] providers = {
            "Samourai (bitcoind)",
    };

    /**
     * #797: the signed virtual sizes of one input, the same terms the
     * shared extlibj estimator uses (147/91/68; the sweep path has paid
     * those figures since #722 and RealVsizeEstimateTest proves they
     * cover the signed size for every input format). The padded terms
     * this subclass used to carry (158/108/85) made a typical one-in
     * two-out P2WPKH send pay about 12 percent over the chosen rate.
     * The fixed overhead below stays 10 vB.
     */
    private static final int ESTIMATED_INPUT_LEN_P2PKH = 147;       // compressed key (180 uncompressed key)
    private static final int ESTIMATED_INPUT_LEN_P2SH_P2WPKH = 91; // p2sh, includes segwit discount
    private static final int ESTIMATED_INPUT_LEN_P2WPKH = 68;       // bech32, p2wpkh
    /**
     * #722: the size counted for an output with no script to read, the
     * largest standard output (P2WSH, P2TR), so it can never undershoot.
     */
    private static final int ESTIMATED_OUTPUT_LEN_UNKNOWN = 43;

    private static SuggestedFee suggestedFee = null;
    private static SuggestedFee highFee = null;
    private static SuggestedFee normalFee = null;
    private static SuggestedFee lowFee = null;
    private static List<SuggestedFee> estimatedFees = null;

    private static FeeUtil instance = null;

    private FeeUtil() { ; }

    public static FeeUtil getInstance() {

        if(instance == null)    {
            estimatedFees = new ArrayList<SuggestedFee>();
            highFee = new SuggestedFee();
            suggestedFee = new SuggestedFee();
            lowFee = new SuggestedFee();
            instance = new FeeUtil();
        }

        return instance;
    }

    public String[] getProviders()	 {
        return providers;
    }

    public synchronized SuggestedFee getSuggestedFee() {
        if(suggestedFee != null)    {
            return suggestedFee;
        }
        else    {
            SuggestedFee fee = new SuggestedFee();
            fee.setDefaultPerKB(BigInteger.valueOf(10000L));
            return fee;
        }
    }

    public synchronized void setSuggestedFee(SuggestedFee suggestedFee) {
        FeeUtil.suggestedFee = suggestedFee;
    }

    public synchronized SuggestedFee getHighFee() {
        if(highFee == null)    {
            highFee = getSuggestedFee();
        }

        return highFee;
    }

    public synchronized void setHighFee(SuggestedFee highFee) {
        FeeUtil.highFee = highFee;
    }

    public synchronized SuggestedFee getNormalFee() {
        if(normalFee == null)    {
            normalFee = getSuggestedFee();
        }

        return normalFee;
    }

    public synchronized void setNormalFee(SuggestedFee normalFee) {
        FeeUtil.normalFee = normalFee;
    }

    public synchronized SuggestedFee getLowFee() {
        if(lowFee == null)    {
            lowFee = getSuggestedFee();
        }

        return lowFee;
    }

    public synchronized void setLowFee(SuggestedFee lowFee) {
        FeeUtil.lowFee = lowFee;
    }

    public synchronized List<SuggestedFee> getEstimatedFees() {
        return estimatedFees;
    }

    public synchronized void setEstimatedFees(List<SuggestedFee> estimatedFees) {
        FeeUtil.estimatedFees = estimatedFees;

        switch(estimatedFees.size())    {
            case 1:
                suggestedFee = highFee = normalFee = lowFee = estimatedFees.get(0);
                break;
            case 2:
                suggestedFee = highFee = normalFee = estimatedFees.get(0);
                lowFee = estimatedFees.get(1);
                break;
            case 3:
                highFee = estimatedFees.get(0);
                suggestedFee = estimatedFees.get(1);
                normalFee = estimatedFees.get(1);
                lowFee = estimatedFees.get(2);
                break;
            default:
                break;
        }

    }

    /**
     * #722: the fee for a transaction whose outputs are exactly
     * [outputScripts] (the payment and, when there is one, the change),
     * each counted by its own script type.
     */
    public BigInteger estimatedFeeForOutputs(
            final int inputsP2PKH,
            final int inputsP2SHP2WPKH,
            final int inputsP2WPKH,
            final Collection<byte[]> outputScripts)   {
        final int size = estimatedSizeForOutputs(inputsP2PKH, inputsP2SHP2WPKH, inputsP2WPKH, outputScripts);
        return calculateFee(size, getSuggestedFee().getDefaultPerKB());
    }

    public int estimatedSizeForOutputs(
            final int inputsP2PKH,
            final int inputsP2SHP2WPKH,
            final int inputsP2WPKH,
            final Collection<byte[]> outputScripts)   {
        int outputsLen = 0;
        for (final byte[] script : outputScripts) {
            outputsLen += estimatedOutputLen(script);
        }
        return outputsLen + inputsAndOverhead(inputsP2PKH, inputsP2SHP2WPKH, inputsP2WPKH);
    }

    /**
     * #722: the serialized size of one output with this [script], in vB:
     * 8 (value) + the script length as a compact size + the script. That is
     * P2WPKH 31, P2SH 32, P2PKH 34 and the 32-byte witness programs
     * (P2WSH, P2TR) 43. A null or empty script counts as 43.
     */
    public static int estimatedOutputLen(final byte[] script) {
        if (script == null || script.length == 0) {
            return ESTIMATED_OUTPUT_LEN_UNKNOWN;
        }
        final int length = script.length;
        final int lengthPrefix = length < 0xfd ? 1 : (length <= 0xffff ? 3 : 5);
        return 8 + lengthPrefix + length;
    }

    /**
     * #797: the inputs at their signed virtual sizes (the shared
     * estimator's terms, 147/91/68) plus 10 vB of fixed transaction
     * overhead (version 4, input count, output count; the segwit
     * marker and flag are discounted to a half vB each, so the 10.5
     * rounds up under the weight math and the figure stays 10).
     */
    private int inputsAndOverhead(int inputsP2PKH, int inputsP2SHP2WPKH, int inputsP2WPKH)   {
        return (inputsP2PKH * ESTIMATED_INPUT_LEN_P2PKH) + (inputsP2SHP2WPKH * ESTIMATED_INPUT_LEN_P2SH_P2WPKH) + (inputsP2WPKH * ESTIMATED_INPUT_LEN_P2WPKH) + inputsP2PKH + inputsP2SHP2WPKH + inputsP2WPKH + 8 + 1 + 1;
    }

    /**
     * The fee for [txSize] vB at [feePerKb] sat per 1000 vB, rounded up so
     * it is never below size x rate (#722: it used to truncate a double
     * and could land a sat under). A rate under 1 sat/vB is raised to
     * the size plus 5%, as before.
     */
    public BigInteger calculateFee(int txSize, BigInteger feePerKb)   {
        final BigInteger size = BigInteger.valueOf(txSize);
        final BigInteger fee = feePerKb.multiply(size).add(BigInteger.valueOf(999L)).divide(BigInteger.valueOf(1000L));
        if(fee.compareTo(size) < 0)    {
            Timber.d("adjusted fee:" + BigInteger.valueOf((long)(txSize + (txSize / 20))).longValue());
            return BigInteger.valueOf((long)(txSize + (txSize / 20)));
        }
        else    {
            return fee;
        }
    }

    /**
     * #722: a fee in sats that must fit in a signed long. Overflow throws
     * rather than wrapping to a negative, which BigInteger.longValue() does.
     * Uses bitLength and longValue instead of longValueExact, which is API 31
     * and crashes on Android 11 and below (#770).
     */
    public static long feeSats(final BigInteger fee) {
        if (fee.bitLength() >= 64) {
            throw new ArithmeticException("fee out of long range");
        }
        return fee.longValue();
    }

    public Triple<Integer,Integer,Integer> getOutpointCount(Vector<MyTransactionOutPoint> outpoints) {

        int p2wpkh = 0;
        int p2sh_p2wpkh = 0;
        int p2pkh = 0;

        for(MyTransactionOutPoint out : outpoints)   {
            if(FormatsUtil.Companion.isValidBech32(out.getAddress()))    {
                p2wpkh++;
            }
            else if(Address.fromBase58(SentinelState.Companion.getNetworkParam(), out.getAddress()).isP2SHAddress())    {
                p2sh_p2wpkh++;
            }
            else   {
                p2pkh++;
            }
        }

        return Triple.of(p2pkh, p2sh_p2wpkh, p2wpkh);
    }

    public void sanitizeFee()  {
        if(FeeUtil.getInstance().getSuggestedFee().getDefaultPerKB().longValue() < 1000L)    {
            SuggestedFee suggestedFee = new SuggestedFee();
            suggestedFee.setDefaultPerKB(BigInteger.valueOf(1200L));
            Timber.d("adjusted fee:" + suggestedFee.getDefaultPerKB().longValue());
            FeeUtil.getInstance().setSuggestedFee(suggestedFee);
        }
    }

}
