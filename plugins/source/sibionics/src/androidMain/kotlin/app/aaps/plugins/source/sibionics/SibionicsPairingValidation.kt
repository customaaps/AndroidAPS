package app.aaps.plugins.source.sibionics

import app.aaps.plugins.source.sibionics.keys.SibionicsPluginKey

/**
 * Decides whether the setup screen may hand a payload to the plugin.
 *
 * The codec's gates existed but were only exercised by tests, so any text could be paired and
 * failed deep in probe/auth with a generic sensor error. This keeps the failure at the screen:
 * a framed QR code must be a Sibionics one and carry the selected sensor type's identity form;
 * a hand-typed serial follows the manual-serial family check.
 */
internal object SibionicsPairingValidation {

    enum class Result { OK, NOT_A_SIBIONICS_CODE, WRONG_VARIANT }

    fun variantOf(id: String): SibionicsConstants.Variant = when (id) {
        SibionicsPluginKey.VARIANT_HEMATONIX -> SibionicsConstants.Variant.HEMATONIX
        SibionicsPluginKey.VARIANT_CHINESE -> SibionicsConstants.Variant.CHINESE
        SibionicsPluginKey.VARIANT_SIBIONICS2 -> SibionicsConstants.Variant.SIBIONICS2
        SibionicsPluginKey.VARIANT_GS3 -> SibionicsConstants.Variant.GS3
        else -> SibionicsConstants.Variant.EU
    }

    fun validate(payload: String, variant: SibionicsConstants.Variant): Result {
        if (SibionicsIdentityCodec.isSupportedQrPayload(payload)) {
            return if (SibionicsIdentityCodec.isSupportedQrPayload(payload, variant)) Result.OK else Result.WRONG_VARIANT
        }
        if (SibionicsIdentityCodec.isManualSerialForVariant(payload, variant)) return Result.OK
        val looksLikeSerial = SibionicsConstants.normalizeBleName(payload).length in 10..20
        return if (looksLikeSerial) Result.WRONG_VARIANT else Result.NOT_A_SIBIONICS_CODE
    }
}
