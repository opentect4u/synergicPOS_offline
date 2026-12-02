package com.example.synergic_pos_offline.fragments

import com.example.synergic_pos_offline.utils.SettingsAutoSave
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.Fragment
import com.example.synergic_pos_offline.R
import com.example.synergic_pos_offline.database.AppSettingsDao
import com.example.synergic_pos_offline.database.GeneralSettingsDao
import com.example.synergic_pos_offline.utils.BiometricLogin
import com.example.synergic_pos_offline.utils.DialogUtils
import com.example.synergic_pos_offline.utils.SettingsCache
import com.example.synergic_pos_offline.utils.ThemeManager
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial

/**
 * App Settings screen, backed by [AppSettingsDao] (md_app_settings, type 'A').
 * Simple ON/OFF toggles for Manual Rate, Cash Reception, Payment Mode and
 * Other Charges.
 */
class AppSettingsFragment : Fragment(), TitledScreen {

    override val screenTitle = "App Settings"

    private val dao: AppSettingsDao by lazy { AppSettingsDao(requireContext()) }

    private lateinit var swManualRate: SwitchMaterial
    private lateinit var swCashReception: SwitchMaterial
    private lateinit var swPaymentMode: SwitchMaterial
    private lateinit var swOtherCharges: SwitchMaterial
    private lateinit var swParcelCharge: SwitchMaterial
    private lateinit var swDirectAddToCart: SwitchMaterial
    // Biometric Login's row is commented out (see the layout), not removed - we
    // may need it back. [storedBiometricLogin] keeps whatever value is already
    // saved surviving every other switch's autosave in the meantime, the same way
    // [storedCouponMode] does for Coupon Mode below.
    // private lateinit var swBiometricLogin: SwitchMaterial
    private var storedBiometricLogin = false
    private lateinit var swShift: SwitchMaterial
    private lateinit var cardRestaurantSettings: View
    // Coupon Mode is commented out rather than removed - we may need it back. Its
    // switch, row and autosave wiring are all commented below; [storedCouponMode]
    // keeps whatever value is already saved surviving every other switch's
    // autosave in the meantime, the same way BillSettingsFragment.currentFormat
    // carries a value this screen no longer edits.
    // private lateinit var swCouponMode: SwitchMaterial
    private lateinit var swKot: SwitchMaterial
    private lateinit var swTableMerge: SwitchMaterial
    private lateinit var swTableShift: SwitchMaterial
    private lateinit var swTableSplit: SwitchMaterial
    private lateinit var cardRestaurantMode: View
    private lateinit var swModeDineIn: SwitchMaterial
    private lateinit var swModeTakeaway: SwitchMaterial
    private lateinit var swModeQsr: SwitchMaterial
    // Grocery only - see llRupeeWiseQuantity in the layout.
    private lateinit var swRupeeWiseQuantity: SwitchMaterial
    // Restaurant only - it sits on cardRestaurantSettings.
    private lateinit var swDepartmentWisePrinter: SwitchMaterial
    private var storedCouponMode = false

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? = inflater.inflate(R.layout.fragment_app_settings, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        swManualRate = view.findViewById(R.id.swManualRate)
        swCashReception = view.findViewById(R.id.swCashReception)
        swPaymentMode = view.findViewById(R.id.swPaymentMode)
        swOtherCharges = view.findViewById(R.id.swOtherCharges)
        swParcelCharge = view.findViewById(R.id.swParcelCharge)
        swDirectAddToCart = view.findViewById(R.id.swDirectAddToCart)
        // swBiometricLogin = view.findViewById(R.id.swBiometricLogin)
        swShift = view.findViewById(R.id.swShift)
        // bindBiometric(view)
        cardRestaurantSettings = view.findViewById(R.id.cardRestaurantSettings)
        // swCouponMode = view.findViewById(R.id.swCouponMode)
        swKot = view.findViewById(R.id.swKot)
        swTableMerge = view.findViewById(R.id.swTableMerge)
        swTableShift = view.findViewById(R.id.swTableShift)
        swTableSplit = view.findViewById(R.id.swTableSplit)
        cardRestaurantMode = view.findViewById(R.id.cardRestaurantMode)
        swModeDineIn = view.findViewById(R.id.swModeDineIn)
        swModeTakeaway = view.findViewById(R.id.swModeTakeaway)
        swModeQsr = view.findViewById(R.id.swModeQsr)
        swRupeeWiseQuantity = view.findViewById(R.id.swRupeeWiseQuantity)
        swDepartmentWisePrinter = view.findViewById(R.id.swDepartmentWisePrinter)

        // The restaurant cards exist in Restaurant mode and nowhere else - the mode is
        // General Settings' own (md_app_settings type 'G', key Mode).
        //
        // The CACHE IS ASKED FIRST AND THE TABLE SECOND, rather than the cache alone.
        // SettingsCache.value returns null when the cache is empty - it is wiped on
        // logout and refilled on the way back in - and null is not "R", so a till that
        // reached this screen before the cache was rebuilt hid both restaurant cards
        // while General Settings plainly said Restaurant. The table is where the mode
        // actually lives; the cache is a fast copy of it, and falling through to the
        // original when the copy has nothing to say is what makes the answer reliable.
        val cachedMode = SettingsCache.value(requireContext(), "G", "Mode")
        val isRestaurant = if (cachedMode.isNullOrBlank()) {
            GeneralSettingsDao(requireContext()).load().mode == GeneralSettingsDao.Mode.RESTAURANT
        } else {
            cachedMode == "R"
        }
        cardRestaurantSettings.visibility = if (isRestaurant) View.VISIBLE else View.GONE
        cardRestaurantMode.visibility = if (isRestaurant) View.VISIBLE else View.GONE

        // Rupee Wise Quantity: Grocery AND Restaurant. It began as grocery-only, but a
        // restaurant sells by amount too - "₹100 of the kebab", sweets and snacks by
        // weight - and both modes add items through the same product popup. Only a
        // Calculator till, which has no products to divide, goes without. Same cache-
        // then-table reading as above; a blank mode is Grocery, the default.
        val isGrocery = if (cachedMode.isNullOrBlank()) {
            GeneralSettingsDao(requireContext()).load().mode == GeneralSettingsDao.Mode.GROCERY
        } else {
            cachedMode == GeneralSettingsDao.Mode.GROCERY.code
        }
        view.findViewById<View>(R.id.llRupeeWiseQuantity).visibility =
            if (isGrocery || isRestaurant) View.VISIBLE else View.GONE

        bind(dao.load())

        // SAVED AS EACH SWITCH IS FLIPPED - there is no Save button any more.
        //
        // Attached after [bind], so loading the stored values does not read as the
        // operator changing them and write straight back over what was just read.
        SettingsAutoSave.onChange(
            ::onSave,
            swManualRate, swCashReception, swPaymentMode, swOtherCharges, swParcelCharge,
            swDirectAddToCart, /* swBiometricLogin, */ swShift,
            /* swCouponMode, */ swKot, swTableMerge, swTableShift, swTableSplit,
            swModeDineIn, swModeTakeaway, swModeQsr, swRupeeWiseQuantity,
            swDepartmentWisePrinter
        )

        // AT LEAST ONE WAY OF SERVING HAS TO STAY ON.
        //
        // All three off is a restaurant that takes no orders at all - every route into
        // the Orders screen closed and nothing on the till to sell by. It is never what
        // anyone means; it is the second or third tap in a row while turning the one
        // they DO use on. So the last one standing refuses to go off, says why, and
        // springs back rather than saving a state the app cannot work in.
        listOf(swModeDineIn, swModeTakeaway, swModeQsr).forEach { sw ->
            sw.setOnClickListener {
                if (!sw.isChecked && !swModeDineIn.isChecked &&
                    !swModeTakeaway.isChecked && !swModeQsr.isChecked
                ) {
                    sw.isChecked = true
                    android.widget.Toast.makeText(
                        requireContext(),
                        "A restaurant has to serve at least one way",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        // Theme accent for switches, header and button.
        ThemeManager.applyTheme(view)
        com.example.synergic_pos_offline.utils.SettingsHighlighter.apply(
            view, arguments?.getString(com.example.synergic_pos_offline.utils.SettingsHighlighter.ARG_SETTING)
        )
    }

    private fun bind(s: AppSettingsDao.AppSettings) {
        swManualRate.isChecked = s.manualRate
        swCashReception.isChecked = s.cashReception
        swPaymentMode.isChecked = s.paymentMode
        swOtherCharges.isChecked = s.otherCharges
        swParcelCharge.isChecked = s.parcelCharge
        swDirectAddToCart.isChecked = s.directAddToCart
        // swBiometricLogin.isChecked = s.biometricLogin
        storedBiometricLogin = s.biometricLogin
        swShift.isChecked = s.shift
        // swCouponMode.isChecked = s.couponMode
        storedCouponMode = s.couponMode
        swKot.isChecked = s.kot
        swTableMerge.isChecked = s.tableMerge
        swTableShift.isChecked = s.tableShift
        swTableSplit.isChecked = s.tableSplit
        swModeDineIn.isChecked = s.modeDineIn
        swModeTakeaway.isChecked = s.modeTakeaway
        swModeQsr.isChecked = s.modeQsr
        swRupeeWiseQuantity.isChecked = s.rupeeWiseQuantity
        swDepartmentWisePrinter.isChecked = s.departmentWisePrinter
    }

    private fun collect(): AppSettingsDao.AppSettings = AppSettingsDao.AppSettings(
        manualRate = swManualRate.isChecked,
        cashReception = swCashReception.isChecked,
        paymentMode = swPaymentMode.isChecked,
        otherCharges = swOtherCharges.isChecked,
        parcelCharge = swParcelCharge.isChecked,
        directAddToCart = swDirectAddToCart.isChecked,
        // biometricLogin = swBiometricLogin.isChecked,
        biometricLogin = storedBiometricLogin,
        shift = swShift.isChecked,
        // couponMode = swCouponMode.isChecked,
        couponMode = storedCouponMode,
        kot = swKot.isChecked,
        tableMerge = swTableMerge.isChecked,
        tableShift = swTableShift.isChecked,
        tableSplit = swTableSplit.isChecked,
        modeDineIn = swModeDineIn.isChecked,
        modeTakeaway = swModeTakeaway.isChecked,
        modeQsr = swModeQsr.isChecked,
        rupeeWiseQuantity = swRupeeWiseQuantity.isChecked,
        departmentWisePrinter = swDepartmentWisePrinter.isChecked
    )

    // bindBiometric and the fingerprint-specific half of onSave are commented out
    // with the row they served - see storedBiometricLogin's own note. Nothing on
    // this now-hidden screen changes biometricLogin any more, so there is nothing
    // for either to say or act on: forget()-on-off and the "just turned on" note
    // both only ever fired off a switch this screen no longer shows.
    //
    // /**
    //  * Says what the fingerprint switch will actually get you on *this* tablet.
    //  *
    //  * A device with no reader, or one with nothing enrolled on it, can have the
    //  * setting switched on all day and the login screen will still show only the
    //  * password form. Said here, where it can be acted on, rather than left to be
    //  * discovered at the login screen - which is the wrong moment to learn that
    //  * nobody has registered a fingerprint yet.
    //  */
    // private fun bindBiometric(view: View) {
    //     val reason = BiometricLogin.unavailableReason(requireContext())
    //     view.findViewById<TextView>(R.id.tvBiometricSub).text = reason
    //         ?: "Offer the fingerprint reader on the login screen, beside the password"
    // }

    /**
     * Writes the switches as they stand. Called by every switch on the screen - see
     * [SettingsAutoSave].
     *
     * NO "SAVED" DIALOG. It was the Save button's receipt, and with the button gone a
     * dialog on every flip would be a box to dismiss for each switch touched. The
     * switch showing its new position is the confirmation.
     */
    private fun onSave() {
        dao.save(collect())
        // if (!settings.biometricLogin) {
        //     BiometricLogin.forget(requireContext())
        //     return
        // }
        // val note = when {
        //     BiometricLogin.unavailableReason(requireContext()) != null ->
        //         "Fingerprint login is on, but this device cannot use it yet: " +
        //             BiometricLogin.unavailableReason(requireContext())
        //     BiometricLogin.offeredUser(requireContext()) == null ->
        //         "Fingerprint login is on. Sign in once with a password, and the " +
        //             "fingerprint reader will be offered next time."
        //     else -> null
        // }
        // if (note != null && !biometricNoteShown) {
        //     biometricNoteShown = true
        //     android.widget.Toast.makeText(requireContext(), note, android.widget.Toast.LENGTH_LONG).show()
        // }
    }

    // /** Whether the fingerprint caveat has already been said this visit. */
    // private var biometricNoteShown = false
}
