package app.aaps.plugins.aps.openAPSAutoISF

import app.aaps.core.data.aps.SMBDefaults
import app.aaps.core.data.time.T
import app.aaps.core.interfaces.aps.GlucoseStatusAutoIsf
import app.aaps.core.interfaces.aps.OapsProfileAutoIsf
import app.aaps.core.interfaces.bgQualityCheck.BgQualityCheck
import app.aaps.core.interfaces.constraints.ConstraintsChecker
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.iob.GlucoseStatusProvider
import app.aaps.core.interfaces.plugin.EnforcedState
import app.aaps.core.keys.BooleanKey
import app.aaps.core.keys.DoubleKey
import app.aaps.core.keys.IntKey
import app.aaps.core.keys.UnitDoubleKey
import app.aaps.shared.tests.TestBaseWithProfile
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mock
import org.mockito.kotlin.any
import org.mockito.kotlin.whenever

class OpenAPSAutoISFPluginTest : TestBaseWithProfile() {

    @Mock lateinit var constraintChecker: ConstraintsChecker
    @Mock lateinit var persistenceLayer: PersistenceLayer
    @Mock lateinit var glucoseStatusProvider: GlucoseStatusProvider
    @Mock lateinit var determineBasalSMB: DetermineBasalAutoISF
    @Mock lateinit var bgQualityCheck: BgQualityCheck
    private lateinit var openAPSAutoISFPlugin: OpenAPSAutoISFPlugin

    @BeforeEach fun prepare() {
        openAPSAutoISFPlugin = OpenAPSAutoISFPlugin(
            aapsLogger, rxBus, constraintChecker, rh, profileFunction, profileUtil, config, activePlugin,
            iobCobCalculator, hardLimits, preferences, dateUtil, processedTbrEbData, persistenceLayer, glucoseStatusProvider,
            bgQualityCheck, notificationManager, determineBasalSMB,
            GlucoseStatusCalculatorAutoIsf(aapsLogger, iobCobCalculator, dateUtil, decimalFormatter, deltaCalculator), { apsResultProvider() }, ch,
            dynamicCarbRatio = app.aaps.core.interfaces.aps.DynamicCarbRatioPolicy.Disabled
        )
    }

    @Test
    fun `an engineering dev build leaves the choice to the user`() {
        whenever(config.isEngineeringMode()).thenReturn(true)
        whenever(config.isDev()).thenReturn(true)
        assertThat(openAPSAutoISFPlugin.enforcedState()).isNull()
    }

    @Test
    fun `no build forces AutoISF off, the fork keeps it selectable outside engineering dev builds`() {
        whenever(config.isEngineeringMode()).thenReturn(false)
        assertThat(openAPSAutoISFPlugin.enforcedState()).isNull()
    }

    @Test
    fun withinISFLimitsTest() {
        val autoIsfMin = 0.7
        val autoIsfMax = 1.2
        var sens = 1.1  // from Autosens
        var exerciseMode = false
        assertThat(openAPSAutoISFPlugin.withinISFlimits(1.7, autoIsfMin, autoIsfMax, sens, exerciseMode, false, false, false)).isEqualTo(1.2) // upper limit
        assertThat(openAPSAutoISFPlugin.withinISFlimits(0.5, autoIsfMin, autoIsfMax, sens, exerciseMode, false, false, false)).isEqualTo(0.7) // lower limit
        sens = 1.5  // from Autosens
        assertThat(openAPSAutoISFPlugin.withinISFlimits(1.7, autoIsfMin, autoIsfMax, sens, exerciseMode, false, false, false)).isEqualTo(1.5) // autosens 1.5 wins
        sens = 0.5  // from Autosens
        assertThat(openAPSAutoISFPlugin.withinISFlimits(0.5, autoIsfMin, autoIsfMax, sens, exerciseMode, false, false, false)).isEqualTo(0.5) // autosens 0.5 wins
        exerciseMode = true
        assertThat(openAPSAutoISFPlugin.withinISFlimits(0.5, autoIsfMin, autoIsfMax, sens, exerciseMode, false, false, false)).isEqualTo(0.35) // exercise mode
    }

    @Test
    fun determine_varSMBRatioTest() {
        whenever(preferences.get(DoubleKey.ApsAutoIsfSmbDeliveryRatio)).thenReturn(0.55)
        whenever(preferences.get(DoubleKey.ApsAutoIsfSmbDeliveryRatioMin)).thenReturn(0.4)
        whenever(preferences.get(DoubleKey.ApsAutoIsfSmbDeliveryRatioMax)).thenReturn(0.6)
        whenever(preferences.get(DoubleKey.ApsAutoIsfSmbDeliveryRatioBgRange)).thenReturn(20.0)
        //whenever(preferences.get(DoubleKey.ApsAutoIsfSmbMaxRangeExtension)).thenReturn(1.0)

        assertThat(openAPSAutoISFPlugin.determine_varSMBratio(100, 90.0, "fullLoop")).isEqualTo(0.55)
        assertThat(openAPSAutoISFPlugin.determine_varSMBratio(180, 90.0, "fullLoop")).isEqualTo(0.6)
        assertThat(openAPSAutoISFPlugin.determine_varSMBratio(100, 90.0, "enforced")).isEqualTo(0.5)
        assertThat(openAPSAutoISFPlugin.determine_varSMBratio(80, 90.0, "enforced")).isEqualTo(0.4)
        assertThat(openAPSAutoISFPlugin.determine_varSMBratio(180, 90.0, "enforced")).isEqualTo(0.6)
        whenever(preferences.get(DoubleKey.ApsAutoIsfSmbDeliveryRatioBgRange)).thenReturn(0.0)
        assertThat(openAPSAutoISFPlugin.determine_varSMBratio(180, 90.0, "enforced")).isEqualTo(0.55)
        // A stored value below 10 is mmol/L: 1.0 is a range of 18 mg/dL, not of 1 mg/dL (which would give 0.6 here).
        whenever(preferences.get(DoubleKey.ApsAutoIsfSmbDeliveryRatioBgRange)).thenReturn(1.0)
        assertThat(openAPSAutoISFPlugin.determine_varSMBratio(100, 90.0, "enforced")).isWithin(0.001).of(0.511)
        assertThat(openAPSAutoISFPlugin.determine_varSMBratio(110, 90.0, "enforced")).isEqualTo(0.6)
    }

    @Test
    fun interpolateTest() {
        whenever(preferences.get(DoubleKey.ApsAutoIsfLowBgWeight)).thenReturn(10.0)
        whenever(preferences.get(DoubleKey.ApsAutoIsfHighBgWeight)).thenReturn(1.0)
        assertThat(openAPSAutoISFPlugin.interpolate(45.0)).isEqualTo(-5.0)
        assertThat(openAPSAutoISFPlugin.interpolate(55.0)).isEqualTo(-5.0)
        assertThat(openAPSAutoISFPlugin.interpolate(100.0)).isEqualTo(0.0)
        assertThat(openAPSAutoISFPlugin.interpolate(130.0)).isEqualTo(0.25)
        assertThat(openAPSAutoISFPlugin.interpolate(230.0)).isEqualTo(0.7)
    }

    @Test
    fun loop_smbTest() {
        val profile = OapsProfileAutoIsf(
            dia = 0.0, // not used
            min_5m_carbimpact = 0.0, // not used
            max_iob = 10.0,
            max_daily_basal = 0.5,
            max_basal = 0.0,
            min_bg = 90.0,
            max_bg = 90.0,
            target_bg = 90.0,
            carb_ratio = 10.0,
            sens = 100.0,
            autosens_adjust_targets = false, // not used
            max_daily_safety_multiplier = preferences.get(DoubleKey.ApsMaxDailyMultiplier),
            current_basal_safety_multiplier = preferences.get(DoubleKey.ApsMaxCurrentBasalMultiplier),
            lgsThreshold = profileUtil.convertToMgdlDetect(preferences.get(UnitDoubleKey.ApsLgsThreshold)).toInt(),
            high_temptarget_raises_sensitivity = false,
            low_temptarget_lowers_sensitivity = preferences.get(BooleanKey.ApsAutoIsfLowTtLowersSens), // was false,
            sensitivity_raises_target = preferences.get(BooleanKey.ApsSensitivityRaisesTarget),
            resistance_lowers_target = preferences.get(BooleanKey.ApsResistanceLowersTarget),
            adv_target_adjustments = SMBDefaults.adv_target_adjustments,
            exercise_mode = SMBDefaults.exercise_mode,
            half_basal_exercise_target = preferences.get(UnitDoubleKey.ApsAutoIsfHalfBasalExerciseTarget).toInt(),
            maxCOB = SMBDefaults.maxCOB,
            skip_neutral_temps = false,
            remainingCarbsCap = SMBDefaults.remainingCarbsCap,
            enableUAM = false,
            A52_risk_enable = SMBDefaults.A52_risk_enable,
            SMBInterval = preferences.get(IntKey.ApsMaxSmbFrequency),
            enableSMB_with_COB = true,
            enableSMB_with_temptarget = true,
            allowSMB_with_high_temptarget = false,
            enableSMB_always = true,
            enableSMB_after_carbs = true,
            maxSMBBasalMinutes = preferences.get(IntKey.ApsMaxMinutesOfBasalToLimitSmb),
            maxUAMSMBBasalMinutes = preferences.get(IntKey.ApsUamMaxMinutesOfBasalToLimitSmb),
            bolus_increment = 0.1,
            carbsReqThreshold = preferences.get(IntKey.ApsCarbsRequestThreshold),
            current_basal = ch.fromPump(activePlugin.activePump.baseBasalRate),
            temptargetSet = true,
            autosens_max = preferences.get(DoubleKey.AutosensMax),
            out_units = "mg/dl",
            variable_sens = 111.1,
            autoISF_version = "3.0",
            enable_autoISF = true,
            autoISF_max = 1.5,
            autoISF_min = 0.7,
            bgAccel_ISF_weight = 0.0,
            bgBrake_ISF_weight = 0.0,
            pp_ISF_weight = 0.0,
            lower_ISFrange_weight = 0.0,
            higher_ISFrange_weight = 0.0,
            dura_ISF_weight = 0.0,
            smb_delivery_ratio = 0.5,
            smb_delivery_ratio_min = 0.6,
            smb_delivery_ratio_max = 1.0,
            smb_delivery_ratio_bg_range = 0.0,
            smb_max_range_extension = 1.0,
            enableSMB_EvenOn_OddOff_always = true,
            iob_threshold_percent = 100,
            profile_percentage = 100
        )
        assertThat(openAPSAutoISFPlugin.loop_smb(false, profile, 11.0, false, 11.1)).isEqualTo("AAPS")
        whenever(preferences.get(BooleanKey.ApsAutoIsfSmbOnEvenTarget)).thenReturn(true)
        assertThat(openAPSAutoISFPlugin.loop_smb(true, profile, 11.0, false, 11.1)).isEqualTo("fullLoop")
        assertThat(openAPSAutoISFPlugin.loop_smb(true, profile, 11.0, true, 10.1)).isEqualTo("iobTH")
        profile.target_bg = 122.0
        assertThat(openAPSAutoISFPlugin.loop_smb(true, profile, 11.0, false, 11.1)).isEqualTo("enforced")
        profile.target_bg = 91.8    //5.1
        profile.out_units = "mmol/L"
        assertThat(openAPSAutoISFPlugin.loop_smb(true, profile, 11.0, false, 11.1)).isEqualTo("blocked")
        profile.target_bg = 149.4   //8.3
        assertThat(openAPSAutoISFPlugin.loop_smb(true, profile, 11.0, false, 11.1)).isEqualTo("blocked")
        profile.target_bg = 147.6   //8.2
        assertThat(openAPSAutoISFPlugin.loop_smb(true, profile, 11.0, false, 11.1)).isEqualTo("enforced")
        profile.target_bg = 145.8   //8.1
        assertThat(openAPSAutoISFPlugin.loop_smb(true, profile, 11.0, false, 11.1)).isEqualTo("blocked")
        profile.target_bg = 144.0   //8.0
        assertThat(openAPSAutoISFPlugin.loop_smb(true, profile, 11.0, false, 11.1)).isEqualTo("enforced")
        whenever(preferences.get(BooleanKey.ApsAutoIsfSmbOnEvenTarget)).thenReturn(false)
        assertThat(openAPSAutoISFPlugin.loop_smb(true, profile, 11.0, false, 11.1)).isEqualTo("AAPS")
    }

    @Test
    fun autoISFTest() = kotlinx.coroutines.runBlocking {
        // TODO get profile
        val profile = profileFunction.getProfile(now) ?: return@runBlocking

        val oapsProfile = OapsProfileAutoIsf(
            dia = 0.0, // not used
            min_5m_carbimpact = 0.0, // not used
            max_iob = 10.0,
            max_daily_basal = 0.5,
            max_basal = 0.0,
            min_bg = 91.0,
            max_bg = 91.0,
            target_bg = 91.0,
            carb_ratio = 10.0,
            sens = 100.0,
            autosens_adjust_targets = false, // not used
            max_daily_safety_multiplier = preferences.get(DoubleKey.ApsMaxDailyMultiplier),
            current_basal_safety_multiplier = preferences.get(DoubleKey.ApsMaxCurrentBasalMultiplier),
            lgsThreshold = profileUtil.convertToMgdlDetect(preferences.get(UnitDoubleKey.ApsLgsThreshold)).toInt(),
            high_temptarget_raises_sensitivity = false,
            low_temptarget_lowers_sensitivity = preferences.get(BooleanKey.ApsAutoIsfLowTtLowersSens), // was false,
            sensitivity_raises_target = preferences.get(BooleanKey.ApsSensitivityRaisesTarget),
            resistance_lowers_target = preferences.get(BooleanKey.ApsResistanceLowersTarget),
            adv_target_adjustments = SMBDefaults.adv_target_adjustments,
            exercise_mode = SMBDefaults.exercise_mode,
            half_basal_exercise_target = preferences.get(UnitDoubleKey.ApsAutoIsfHalfBasalExerciseTarget).toInt(),
            maxCOB = SMBDefaults.maxCOB,
            skip_neutral_temps = false,
            remainingCarbsCap = SMBDefaults.remainingCarbsCap,
            enableUAM = false,
            A52_risk_enable = SMBDefaults.A52_risk_enable,
            SMBInterval = preferences.get(IntKey.ApsMaxSmbFrequency),
            enableSMB_with_COB = true,
            enableSMB_with_temptarget = true,
            allowSMB_with_high_temptarget = false,
            enableSMB_always = true,
            enableSMB_after_carbs = true,
            maxSMBBasalMinutes = preferences.get(IntKey.ApsMaxMinutesOfBasalToLimitSmb),
            maxUAMSMBBasalMinutes = preferences.get(IntKey.ApsUamMaxMinutesOfBasalToLimitSmb),
            bolus_increment = 0.1,
            carbsReqThreshold = preferences.get(IntKey.ApsCarbsRequestThreshold),
            current_basal = ch.fromPump(activePlugin.activePump.baseBasalRate),
            temptargetSet = true,
            autosens_max = preferences.get(DoubleKey.AutosensMax),
            out_units = "mg/dl",
            variable_sens = 47.11,
            autoISF_version = "3.0",
            enable_autoISF = false,
            autoISF_max = 1.5,
            autoISF_min = 0.7,
            bgAccel_ISF_weight = 0.0,
            bgBrake_ISF_weight = 0.0,
            pp_ISF_weight = 0.0,
            lower_ISFrange_weight = 0.0,
            higher_ISFrange_weight = 0.0,
            dura_ISF_weight = 0.0,
            smb_delivery_ratio = 0.5,
            smb_delivery_ratio_min = 0.6,
            smb_delivery_ratio_max = 1.0,
            smb_delivery_ratio_bg_range = 0.0,
            smb_max_range_extension = 1.0,
            enableSMB_EvenOn_OddOff_always = true,
            iob_threshold_percent = 100,
            profile_percentage = 100
        )
        assertThat(openAPSAutoISFPlugin.autoISF(profile)).isEqualTo(47.11)                             // inactive
        whenever(oapsProfile.enable_autoISF).thenReturn(true)
        val glucoseStatus = glucoseStatusProvider.glucoseStatusData as GlucoseStatusAutoIsf
        whenever(glucoseStatus.corrSqu).thenReturn(0.4711)
        assertThat(openAPSAutoISFPlugin.autoISF(profile)).isEqualTo(47.11)                             // bad parabola
        whenever(preferences.get(BooleanKey.ApsAutoIsfHighTtRaisesSens)).thenReturn(true)
        whenever(preferences.get(UnitDoubleKey.ApsAutoIsfHalfBasalExerciseTarget)).thenReturn(160.0)
        assertThat(openAPSAutoISFPlugin.autoISF(profile)).isEqualTo(47.11 * 2.0)                       // exercise mode w/o AutoISF
        whenever(glucoseStatus.corrSqu).thenReturn(0.95)
        whenever(glucoseStatus.glucose).thenReturn(90.0)
        whenever(glucoseStatus.a0).thenReturn(90.3)
        whenever(glucoseStatus.a1).thenReturn(2.0)
        whenever(glucoseStatus.a2).thenReturn(3.0)
        whenever(glucoseStatus.bgAcceleration).thenReturn(2.0 * glucoseStatus.a2)
        whenever(preferences.get(DoubleKey.ApsAutoIsfBgAccelWeight)).thenReturn(2.0)
        assertThat(openAPSAutoISFPlugin.autoISF(profile)).isEqualTo(47.11 * 2.0 * 2.0)                 // acce_ISF + exercise mode
        whenever(preferences.get(BooleanKey.ApsAutoIsfHighTtRaisesSens)).thenReturn(false)
        assertThat(openAPSAutoISFPlugin.autoISF(profile)).isEqualTo(47.11 * 2.0)                       // acce_ISF w/o exercise mode
        whenever(preferences.get(DoubleKey.ApsAutoIsfLowBgWeight)).thenReturn(2.0)
        assertThat(openAPSAutoISFPlugin.autoISF(profile)).isEqualTo(47.11 * 1.0)                       // bg_ISF strengthened by acce_ISF

    }

    @Test
    fun `getAverageIsfMgdl returns the 24 hour mean of the seeded results`() = runBlocking {
        val now = dateUtil.now()
        fun resultAt(timestamp: Long, glucose: Double, variableSens: Double?) =
            apsResultProvider().also {
                it.date = timestamp
                it.glucoseStatus = GlucoseStatusAutoIsf(glucose = glucose)
                it.variableSens = variableSens
            }
        whenever(persistenceLayer.getApsResults(any(), any())).thenReturn(
            listOf(
                resultAt(now - T.hours(2).msecs(), 100.0, 200.0),
                resultAt(now - T.hours(6).msecs(), 110.0, 220.0),
                resultAt(now - T.hours(25).msecs(), 100.0, 1000.0),                                    // older than the window
                resultAt(now - T.hours(3).msecs(), 100.0, 0.0),                                        // never seeded
                resultAt(now - T.hours(4).msecs(), 100.0, null)                                        // never seeded
            )
        )
        openAPSAutoISFPlugin.onStart()

        assertThat(openAPSAutoISFPlugin.getAverageIsfMgdl(now, "Test")).isEqualTo(210.0)
        assertThat(openAPSAutoISFPlugin.getAverageIsfMgdl(now + T.hours(30).msecs(), "Test")).isNull()  // window has moved away
    }

    @Test
    fun `getAverageIsfMgdl returns null when the database has no results`() = runBlocking {
        whenever(persistenceLayer.getApsResults(any(), any())).thenReturn(emptyList())
        openAPSAutoISFPlugin.onStart()

        assertThat(openAPSAutoISFPlugin.getAverageIsfMgdl(dateUtil.now(), "Test")).isNull()
    }
}
