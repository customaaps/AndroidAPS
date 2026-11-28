package app.aaps.plugins.source.sibionics

import org.junit.Assert.assertEquals
import org.junit.Test

class SibionicsPairingValidationTest {

    /** Structurally valid GS1 label; the GTIN is the public product code, the rest is synthetic. */
    private fun framedQr(serial: String, batch: String = "TESTBATCH01") =
        "\u001D" + "0106972831641476" + "11" + "000101" + "17" + "000101" + "10" + batch + "\u001D21" + serial

    @Test
    fun aFramedEuCodePairsAsEu() {
        assertEquals(
            SibionicsPairingValidation.Result.OK,
            SibionicsPairingValidation.validate(framedQr("ABCDEFGHIJKLMN"), SibionicsConstants.Variant.EU),
        )
        assertEquals(
            SibionicsPairingValidation.Result.OK,
            SibionicsPairingValidation.validate(framedQr("ABCDEFGHIJKLMN"), SibionicsConstants.Variant.HEMATONIX),
        )
    }

    @Test
    fun aFramedCodeOfTheOtherIdentityFamilyIsAVariantMismatch() {
        assertEquals(
            SibionicsPairingValidation.Result.WRONG_VARIANT,
            SibionicsPairingValidation.validate(framedQr("ABCDEFGHIJKLMN"), SibionicsConstants.Variant.SIBIONICS2),
        )
        // EU, Hematonix and Chinese single-use sensors share one identity form; only the V120
        // family is distinguishable from the serial, so a Chinese selection accepts this code.
        assertEquals(
            SibionicsPairingValidation.Result.OK,
            SibionicsPairingValidation.validate(framedQr("ABCDEFGHIJKLMN"), SibionicsConstants.Variant.CHINESE),
        )
    }

    @Test
    fun aTypedV120SerialPairsOnlyAsASibionics2() {
        assertEquals(
            SibionicsPairingValidation.Result.OK,
            SibionicsPairingValidation.validate("XPTTESTSERIAL1", SibionicsConstants.Variant.SIBIONICS2),
        )
        assertEquals(
            SibionicsPairingValidation.Result.WRONG_VARIANT,
            SibionicsPairingValidation.validate("XPTTESTSERIAL1", SibionicsConstants.Variant.EU),
        )
    }

    @Test
    fun aTypedSingleUseSerialPairsAsASingleUseSensor() {
        assertEquals(
            SibionicsPairingValidation.Result.OK,
            SibionicsPairingValidation.validate("EU2VTESTSERIAL", SibionicsConstants.Variant.EU),
        )
    }

    @Test
    fun noiseIsNotACode() {
        assertEquals(
            SibionicsPairingValidation.Result.NOT_A_SIBIONICS_CODE,
            SibionicsPairingValidation.validate("garbage", SibionicsConstants.Variant.EU),
        )
        assertEquals(
            SibionicsPairingValidation.Result.NOT_A_SIBIONICS_CODE,
            SibionicsPairingValidation.validate("", SibionicsConstants.Variant.EU),
        )
    }

    @Test
    fun gs3HasNoAcceptedIdentityForm() {
        assertEquals(
            SibionicsPairingValidation.Result.WRONG_VARIANT,
            SibionicsPairingValidation.validate(framedQr("ABCDEFGHIJKLMN"), SibionicsConstants.Variant.GS3),
        )
        assertEquals(
            SibionicsPairingValidation.Result.WRONG_VARIANT,
            SibionicsPairingValidation.validate("EU2VTESTSERIAL", SibionicsConstants.Variant.GS3),
        )
    }

    @Test
    fun variantIdsMapToTheProtocolVariants() {
        assertEquals(SibionicsConstants.Variant.EU, SibionicsPairingValidation.variantOf("eu"))
        assertEquals(SibionicsConstants.Variant.HEMATONIX, SibionicsPairingValidation.variantOf("hematonix"))
        assertEquals(SibionicsConstants.Variant.CHINESE, SibionicsPairingValidation.variantOf("chinese"))
        assertEquals(SibionicsConstants.Variant.SIBIONICS2, SibionicsPairingValidation.variantOf("sibionics2"))
        assertEquals(SibionicsConstants.Variant.GS3, SibionicsPairingValidation.variantOf("gs3"))
        assertEquals(SibionicsConstants.Variant.EU, SibionicsPairingValidation.variantOf("unknown"))
    }
}
