package app.aaps.plugins.source.sibionics.keys

import app.aaps.core.keys.interfaces.StringPreferenceKey
import app.aaps.core.keys.interfaces.TextRef
import app.aaps.plugins.source.sibionics.R
import app.aaps.plugins.source.sibionics.SibionicsAlgorithmSelection

/** Advanced driver settings: STOCK is the default; calibrated modes must not stack with AAPS linear calibration. */
enum class SibionicsAdvancedKey(
    override val key: String,
    override val defaultValue: String,
    override val title: TextRef,
    override val isPassword: Boolean = false,
    override val isPin: Boolean = false,
    override val entries: Map<String, TextRef> = emptyMap(),
    override val summary: TextRef? = null,
) : StringPreferenceKey {

    AlgorithmSelection(
        "sibionics_algorithm_selection",
        SibionicsAlgorithmSelection.STOCK.storageId.toString(),
        TextRef.AndroidRes(R.string.sibionics_algorithm_selection),
        entries = SibionicsAlgorithmSelection.entries.associate { it.storageId.toString() to TextRef.Literal(it.name) },
        summary = TextRef.AndroidRes(R.string.sibionics_algorithm_selection_summary),
    ),
    SensitivityOverride(
        "sibionics_sensitivity_override",
        "",
        TextRef.AndroidRes(R.string.sibionics_sensitivity_override),
    ),
    AutoResetDays(
        "sibionics_auto_reset_days",
        "22",
        TextRef.AndroidRes(R.string.sibionics_auto_reset_days),
        entries = mapOf(
            "22" to TextRef.AndroidRes(R.string.sibionics_auto_reset_22),
            "300" to TextRef.AndroidRes(R.string.sibionics_auto_reset_off),
        ),
        summary = TextRef.AndroidRes(R.string.sibionics_auto_reset_summary),
    ),
}
