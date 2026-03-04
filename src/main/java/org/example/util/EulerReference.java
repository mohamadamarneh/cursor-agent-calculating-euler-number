package org.example.util;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;

/**
 * Stores a high-precision reference value of Euler's number (e) and provides
 * methods for verifying computation accuracy by numerical difference analysis.
 */
public final class EulerReference {

    private EulerReference() {}

    // 1100 verified decimal digits of e (source: OEIS A001113 / NASA e.2mil)
    private static final String E_DIGITS =
            "2." +
            "71828182845904523536028747135266249775724709369995" + //   1- 50
            "95749669676277240766303535475945713821785251664274" + //  51-100
            "27466391932003059921817413596629043572900334295260" + // 101-150
            "59563073813232862794349076323382988075319525101901" + // 151-200
            "15738341879307021540891499348841675092447614606680" + // 201-250
            "82264800168477411853742345442437107539077744992069" + // 251-300
            "55170276183860626133138458300075204493382656029760" + // 301-350
            "67371132007093287091274437470472306969772093101416" + // 351-400
            "92836819025515108657463772111252389784425056953696" + // 401-450
            "77078544996996794686445490598793163688923009879312" + // 451-500
            "77361782154249992295763514822082698951936680331825" + // 501-550
            "28869398496465105820939239829488793320362509443117" + // 551-600
            "30123819706841614039701983767932068328237646480429" + // 601-650
            "53118023287825098194558153017567173613320698112509" + // 651-700
            "96181881593041690351598888519345807273866738589422" + // 701-750
            "87922849989208680582574927961048419844436346324496" + // 751-800
            "84875602336248270419786232090021609902353043699418" + // 801-850
            "49146314093431738143640546253152096183690888707016" + // 851-900
            "76839642437814059271456354906130310720851038375051" + // 901-950
            "01157477041718986106873969655212671546889570350354" + // 951-1000
            "02123407849819334321068170121005627880235193033224" + //1001-1050
            "74501585390473041995777709350366041699732972508868"; //1051-1100


    public static final int MAX_REFERENCE_DIGITS = E_DIGITS.length() - 2; // subtract "2."

    /**
     * Returns the reference value of e with the given precision.
     */
    public static BigDecimal getReference(int digits) {
        int precision = Math.min(digits + 1, MAX_REFERENCE_DIGITS + 1);
        return new BigDecimal(E_DIGITS).round(new MathContext(precision));
    }

    /**
     * Counts correct decimal digits by computing the absolute difference between
     * the computed value and the reference, then counting leading zeros in the
     * fractional part. This correctly handles rounding in the last digit.
     */
    public static int countCorrectDigits(BigDecimal computed, int maxDigits) {
        int refPrecision = Math.min(maxDigits + 20, MAX_REFERENCE_DIGITS);
        MathContext mc = new MathContext(refPrecision + 1, RoundingMode.HALF_EVEN);
        BigDecimal ref = new BigDecimal(E_DIGITS).round(mc);
        BigDecimal diff = computed.subtract(ref).abs();

        if (diff.signum() == 0) {
            return Math.min(maxDigits, MAX_REFERENCE_DIGITS);
        }

        String diffStr = diff.toPlainString();
        int dotIdx = diffStr.indexOf('.');
        if (dotIdx < 0) {
            return 0;
        }

        int leadingZeros = 0;
        for (int i = dotIdx + 1; i < diffStr.length(); i++) {
            if (diffStr.charAt(i) == '0') {
                leadingZeros++;
            } else {
                break;
            }
        }

        return Math.min(leadingZeros, Math.min(maxDigits, MAX_REFERENCE_DIGITS));
    }

    public static String getReferenceString() {
        return E_DIGITS;
    }
}
