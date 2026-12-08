package rhizome.core.box;

import org.junit.jupiter.api.Test;

import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Pins the I64 register wire bytes that the browser wallet must reproduce: a signed 64-bit value
 * is eight big-endian two's-complement bytes. The dashboard's {@code RzTx.encodeBoxUpdate} is
 * checked against the same literal vector in its render harness (dashboard-harness, lot L33), so
 * a change to either encoder breaks one side of the pair.
 */
class BoxPayloadI64VectorTest {

    /** Payload of a BOX_UPDATE for box id 0x00 * 32 carrying the single register I64(-2):
     *  id(32) || regCount(1) || tag I64(1) || len(2, BE) || payload(8, BE two's complement). */
    private static final String UPDATE_I64_MINUS_TWO =
        "0000000000000000000000000000000000000000000000000000000000000000"
        + "01" + "01" + "0008" + "fffffffffffffffe";

    @Test
    void negativeI64IsEightBigEndianTwosComplementBytes() {
        assertEquals("fffffffffffffffe", HexFormat.of().formatHex(BoxRegister.i64(-2).payload()));
    }

    @Test
    void boxUpdateCarriesTheI64RegisterAsTagLengthPayload() {
        byte[] data = BoxPayload.encodeUpdate(new byte[32], List.of(BoxRegister.i64(-2)));
        assertEquals(UPDATE_I64_MINUS_TWO, HexFormat.of().formatHex(data));
    }
}
