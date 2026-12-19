package app.libraryproxyreader

import android.os.Bundle
import android.text.InputType
import android.webkit.CookieManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import app.libraryproxyreader.data.ReaderPreferences
import app.libraryproxyreader.data.SecureCredentials
import app.libraryproxyreader.databinding.ActivitySettingsBinding

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.toolbar.setNavigationOnClickListener { finish() }

        if (savedInstanceState == null) {
            supportFragmentManager
                .beginTransaction()
                .replace(R.id.settingsContainer, SettingsFragment())
                .commit()
        }
    }

    class SettingsFragment : PreferenceFragmentCompat() {
        private lateinit var creds: SecureCredentials

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.preferences, rootKey)
            creds = SecureCredentials(requireContext())

            updateCredentialSummary()

            findPreference<ListPreference>("app_night_mode")?.setOnPreferenceChangeListener { _, newValue ->
                val mode = AppNightMode.fromKey(newValue as? String)
                AppCompatDelegate.setDefaultNightMode(mode.delegateMode)
                true
            }

            findPreference<Preference>("configure_credentials")?.setOnPreferenceClickListener {
                showCredentialsDialog()
                true
            }

            findPreference<Preference>("clear_credentials")?.setOnPreferenceClickListener {
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle("Clear saved credentials")
                    .setMessage("Remove your stored library login credentials from this device?")
                    .setPositiveButton(R.string.clear) { _, _ ->
                        creds.clear()
                        updateCredentialSummary()
                        Toast.makeText(
                            requireContext(),
                            "Saved credentials cleared",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
                true
            }

            findPreference<Preference>("open_by_default")?.setOnPreferenceClickListener {
                val ctx = requireContext()
                val pkgUri = android.net.Uri.parse("package:${ctx.packageName}")
                val intent = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    android.content.Intent(
                        android.provider.Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS,
                        pkgUri
                    )
                } else {
                    android.content.Intent(
                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        pkgUri
                    )
                }
                runCatching { startActivity(intent) }.onFailure {
                    startActivity(
                        android.content.Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            pkgUri
                        )
                    )
                }
                true
            }

            findPreference<Preference>("clear_cookies")?.setOnPreferenceClickListener {
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle("Clear login session")
                    .setMessage("This will clear cached cookies so you can sign in to your library portal again.")
                    .setPositiveButton(R.string.clear) { _, _ ->
                        CookieManager.getInstance().removeAllCookies {
                            CookieManager.getInstance().flush()
                            Toast.makeText(
                                requireContext(),
                                "Login cookies cleared",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
                true
            }
        }

        private fun updateCredentialSummary() {
            val pref = findPreference<Preference>("configure_credentials") ?: return
            pref.summary = if (creds.hasCredentials()) {
                "Saved for ${creds.username} (encrypted via Android Keystore)"
            } else {
                "Not set — tap to save library card / username & PIN"
            }
        }

        private fun showCredentialsDialog() {
            val ctx = requireContext()
            val container = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(48, 24, 48, 8)
            }
            val userInput = EditText(ctx).apply {
                hint = "Library card number or username"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                setText(creds.username)
            }
            val passInput = EditText(ctx).apply {
                hint = "PIN or password"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setText(creds.password)
            }
            container.addView(userInput)
            container.addView(passInput)

            MaterialAlertDialogBuilder(ctx)
                .setTitle("Library login credentials")
                .setMessage("Stored encrypted on this device only and used to auto-fill your configured library portal login form.")
                .setView(container)
                .setPositiveButton(R.string.save) { _, _ ->
                    val user = userInput.text?.toString()?.trim().orEmpty()
                    val pass = passInput.text?.toString().orEmpty()
                    if (user.isNotBlank() && pass.isNotBlank()) {
                        creds.username = user
                        creds.password = pass
                        ReaderPreferences(ctx).autoLoginEnabled = true
                        findPreference<SwitchPreferenceCompat>("auto_login_enabled")?.isChecked = true
                        updateCredentialSummary()
                        Toast.makeText(ctx, "Credentials saved & auto-login enabled", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(
                            ctx,
                            "Both username and password/PIN are required",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }
}
