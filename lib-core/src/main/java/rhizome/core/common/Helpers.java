package rhizome.core.common;


public class Helpers {

    private Helpers() {}

    /** Formats a base-unit amount as a decimal RHZ string (e.g. 505000 -> "50.5"). */
    public static String toRHZ(long baseUnits) {
        return java.math.BigDecimal.valueOf(baseUnits)
            .divide(java.math.BigDecimal.valueOf(Constants.DECIMAL_SCALE_FACTOR))
            .stripTrailingZeros()
            .toPlainString();
    }
}
