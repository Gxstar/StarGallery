package com.gxstar.stargallery.ui.settings

import android.content.SharedPreferences
import androidx.core.content.edit
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatDelegate
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import com.gxstar.stargallery.BuildConfig
import com.gxstar.stargallery.R
import com.gxstar.stargallery.StarGalleryApp
import com.gxstar.stargallery.databinding.FragmentSettingsBinding
import com.gxstar.stargallery.ui.common.constrainContentMaxWidth
import com.gxstar.stargallery.util.ExcludedAlbumManager
import com.gxstar.stargallery.util.FocalDisplayManager
import com.gxstar.stargallery.util.HdrDisplayManager
import com.gxstar.stargallery.util.LocaleManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!

    @Inject
    lateinit var localeManager: LocaleManager

    @Inject
    lateinit var excludedAlbumManager: ExcludedAlbumManager

    @Inject
    lateinit var hdrDisplayManager: HdrDisplayManager

    @Inject
    lateinit var focalDisplayManager: FocalDisplayManager

    @Inject
    lateinit var sharedPreferences: SharedPreferences

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.toolbar.setNavigationOnClickListener {
            findNavController().navigateUp()
        }

        updateThemeSummary()
        updateLanguageSummary()
        updateFocalDisplaySummary()
        updateExcludedSummary()
        binding.tvAboutVersion.text = getString(R.string.version, BuildConfig.VERSION_NAME)
        setupHdrSwitch()
        binding.root.constrainContentMaxWidth()

        binding.itemTheme.setOnClickListener { showThemeDialog() }
        binding.itemLanguage.setOnClickListener { showLanguageDialog() }
        binding.itemFocalDisplay.setOnClickListener { showFocalDisplayDialog() }
        binding.itemExcludedAlbums.setOnClickListener {
            findNavController().navigate(R.id.action_settingsFragment_to_excludedAlbumsFragment)
        }
        binding.itemAbout.setOnClickListener {
            findNavController().navigate(R.id.action_settingsFragment_to_aboutFragment)
        }
    }

    private fun updateThemeSummary() {
        val mode = sharedPreferences.getInt(
            StarGalleryApp.KEY_THEME_MODE,
            StarGalleryApp.DEFAULT_THEME_MODE
        )
        binding.tvThemeSummary.text = when (mode) {
            AppCompatDelegate.MODE_NIGHT_NO -> getString(R.string.theme_light)
            AppCompatDelegate.MODE_NIGHT_YES -> getString(R.string.theme_dark)
            else -> getString(R.string.theme_system)
        }
    }

    private fun showThemeDialog() {
        val currentMode = sharedPreferences.getInt(
            StarGalleryApp.KEY_THEME_MODE,
            StarGalleryApp.DEFAULT_THEME_MODE
        )
        val checkedIndex = when (currentMode) {
            AppCompatDelegate.MODE_NIGHT_NO -> 1
            AppCompatDelegate.MODE_NIGHT_YES -> 2
            else -> 0
        }
        val options = arrayOf(
            getString(R.string.theme_system),
            getString(R.string.theme_light),
            getString(R.string.theme_dark)
        )
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.theme)
            .setSingleChoiceItems(options, checkedIndex) { dialog, which ->
                val mode = when (which) {
                    1 -> AppCompatDelegate.MODE_NIGHT_NO
                    2 -> AppCompatDelegate.MODE_NIGHT_YES
                    else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                }
                sharedPreferences.edit { putInt(StarGalleryApp.KEY_THEME_MODE, mode) }
                AppCompatDelegate.setDefaultNightMode(mode)
                dialog.dismiss()
                requireActivity().recreate()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun updateLanguageSummary() {
        val currentLang = localeManager.currentLanguage.value
        val summary = when (currentLang) {
            LocaleManager.LANG_EN -> getString(R.string.settings_language_en)
            LocaleManager.LANG_ZH -> getString(R.string.settings_language_zh)
            else -> getString(R.string.settings_language_system)
        }
        binding.tvLanguageSummary.text = summary
    }

    private fun showLanguageDialog() {
        val currentLang = localeManager.currentLanguage.value
        val options = arrayOf(
            getString(R.string.settings_language_system),
            getString(R.string.settings_language_zh),
            getString(R.string.settings_language_en)
        )
        val langValues = arrayOf(
            LocaleManager.LANG_SYSTEM,
            LocaleManager.LANG_ZH,
            LocaleManager.LANG_EN
        )
        val checkedItem = langValues.indexOf(currentLang)

        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.settings_language)
            .setSingleChoiceItems(options, checkedItem) { dialog, which ->
                val newLang = langValues[which]
                if (newLang != currentLang) {
                    localeManager.setLanguage(newLang)
                }
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun updateFocalDisplaySummary() {
        binding.tvFocalDisplaySummary.text = if (focalDisplayManager.isShowEquivalentFocal) {
            getString(R.string.settings_focal_equivalent)
        } else {
            getString(R.string.settings_focal_physical)
        }
    }

    private fun showFocalDisplayDialog() {
        val options = arrayOf(
            getString(R.string.settings_focal_equivalent),
            getString(R.string.settings_focal_physical)
        )
        val checkedIndex = if (focalDisplayManager.isShowEquivalentFocal) 0 else 1
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.settings_focal_display)
            .setSingleChoiceItems(options, checkedIndex) { dialog, which ->
                focalDisplayManager.setShowEquivalentFocal(which == 0)
                updateFocalDisplaySummary()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun updateExcludedSummary() {
        val count = excludedAlbumManager.excludedBucketIds.value.size
        binding.tvExcludedSummary.text = if (count > 0) {
            getString(R.string.settings_excluded_count, count)
        } else {
            getString(R.string.settings_excluded_none)
        }
    }

    private fun setupHdrSwitch() {
        binding.switchHdrDisplay.isChecked = hdrDisplayManager.isHdrDisplayEnabled
        binding.switchHdrDisplay.setOnCheckedChangeListener { _, isChecked ->
            hdrDisplayManager.setHdrDisplayEnabled(isChecked)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
