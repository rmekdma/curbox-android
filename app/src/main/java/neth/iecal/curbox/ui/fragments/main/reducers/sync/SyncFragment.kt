package neth.iecal.curbox.ui.fragments.main.reducers.sync

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import neth.iecal.curbox.R
import neth.iecal.curbox.ui.activity.isGuardianSessionValid

/**
 * Standalone account and sync screen, reached from the Settings tab. Lives on its
 * own so the keyboard has room and never shoves the bottom bar around. Reuses
 * [AccountController] so it matches everywhere else. Never shown on F-Droid.
 */
class SyncFragment : Fragment() {

    companion object {
        const val FRAGMENT_ID = "sync"
    }

    private lateinit var controller: AccountController

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents ?: return@registerForActivityResult
        // A scanner left on screen outlives the session, and anyone could finish that scan.
        if (!isGuardianSessionValid()) {
            Toast.makeText(requireContext(), R.string.warning_scan_cancelled, Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        controller.pairWith(contents)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val v = inflater.inflate(R.layout.fragment_sync, container, false)
        v.findViewById<MaterialButton>(R.id.btn_back).setOnClickListener {
            requireActivity().onBackPressedDispatcher.onBackPressed()
        }
        controller = AccountController(v, this) {
            requireActivity().window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            scanLauncher.launch(ScanOptions().setOrientationLocked(true).setPrompt("Point at the pairing code"))
        }
        controller.bind()
        return v
    }
}
