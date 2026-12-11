package io.github.originos.globalicons.ui

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SearchView
import androidx.core.graphics.drawable.DrawableCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import io.github.originos.globalicons.R
import io.github.originos.globalicons.config.ConfigRepository
import io.github.originos.globalicons.databinding.ActivityExclusionListBinding
import java.util.Locale
import java.util.concurrent.Executors

class ExclusionListActivity : AppCompatActivity() {

    private enum class FilterMode {
        ALL,
        USER_APPS,
        EXCLUDED
    }

    private lateinit var binding: ActivityExclusionListBinding
    private lateinit var adapter: ExclusionAdapter

    private val loadExecutor = Executors.newSingleThreadExecutor()

    private var allApps: List<ExclusionAdapter.AppItem> = emptyList()
    private var excludedPackages: Set<String> = emptySet()
    private var searchQuery: String = ""
    private var filterMode: FilterMode = FilterMode.ALL

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityExclusionListBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setNavigationOnClickListener { finish() }

        adapter = ExclusionAdapter { item, isExcluded ->
            onToggleAppExcluded(item, isExcluded)
        }
        binding.recyclerApps.layoutManager = LinearLayoutManager(this)
        binding.recyclerApps.adapter = adapter

        binding.chipGroupFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            filterMode = when (checkedIds.firstOrNull()) {
                R.id.chipFilterUser -> FilterMode.USER_APPS
                R.id.chipFilterExcluded -> FilterMode.EXCLUDED
                else -> FilterMode.ALL
            }
            applyFilter()
        }

        loadLaunchableApps()
    }

    override fun onDestroy() {
        super.onDestroy()
        loadExecutor.shutdownNow()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_exclusion_list, menu)
        val iconTint = MaterialColors.getColor(
            binding.toolbar,
            com.google.android.material.R.attr.colorOnSurface
        )
        val hintColor = MaterialColors.getColor(
            binding.toolbar,
            com.google.android.material.R.attr.colorOnSurfaceVariant
        )
        for (i in 0 until menu.size()) {
            val item = menu.getItem(i)
            item.icon?.mutate()?.let { drawable ->
                DrawableCompat.setTint(drawable, iconTint)
                item.icon = drawable
            }
        }
        binding.toolbar.overflowIcon?.mutate()?.let { overflow ->
            DrawableCompat.setTint(overflow, iconTint)
            binding.toolbar.overflowIcon = overflow
        }

        val searchItem = menu.findItem(R.id.action_search)
        val searchView = searchItem?.actionView as? SearchView
        searchView?.queryHint = getString(R.string.exclusion_search_hint)
        searchView?.findViewById<EditText>(androidx.appcompat.R.id.search_src_text)?.apply {
            setTextColor(iconTint)
            setHintTextColor(hintColor)
        }
        searchView?.findViewById<ImageView>(androidx.appcompat.R.id.search_close_btn)?.apply {
            imageTintList = ColorStateList.valueOf(iconTint)
        }
        searchView?.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                searchQuery = query.orEmpty().trim()
                applyFilter()
                return true
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                searchQuery = newText.orEmpty().trim()
                applyFilter()
                return true
            }
        })
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            android.R.id.home -> {
                finish()
                true
            }
            R.id.action_clear_all -> {
                confirmClearAllExclusions()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun loadLaunchableApps() {
        binding.progressLoading.visibility = View.VISIBLE
        loadExecutor.execute {
            val config = ConfigRepository.load(this)
            val excludedSet = config.excludedPackages
            val pm = packageManager
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(
                launcherIntent,
                PackageManager.ResolveInfoFlags.of(0L)
            )

            val deduplicated = LinkedHashMap<String, ExclusionAdapter.AppItem>()
            for (info in resolved) {
                val activityInfo = info.activityInfo ?: continue
                val pkg = activityInfo.packageName ?: continue
                if (deduplicated.containsKey(pkg)) continue

                val appInfo = activityInfo.applicationInfo
                val isSystem = appInfo != null &&
                    (appInfo.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
                val label = try {
                    info.loadLabel(pm).toString().trim().ifEmpty { pkg }
                } catch (_: Throwable) {
                    pkg
                }
                val icon = try {
                    info.loadIcon(pm)
                } catch (_: Throwable) {
                    null
                }

                deduplicated[pkg] = ExclusionAdapter.AppItem(
                    packageName = pkg,
                    label = label,
                    icon = icon,
                    isSystemApp = isSystem,
                    isExcluded = excludedSet.contains(pkg)
                )
            }

            val sorted = deduplicated.values.sortedWith(
                compareByDescending<ExclusionAdapter.AppItem> { it.isExcluded }
                    .thenBy { it.label.lowercase(Locale.ROOT) }
                    .thenBy { it.packageName.lowercase(Locale.ROOT) }
            )

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                excludedPackages = excludedSet
                allApps = sorted
                binding.progressLoading.visibility = View.GONE
                applyFilter()
            }
        }
    }

    private fun onToggleAppExcluded(item: ExclusionAdapter.AppItem, isExcluded: Boolean) {
        val updatedConfig = ConfigRepository.setPackageExcluded(this, item.packageName, isExcluded)
        excludedPackages = updatedConfig.excludedPackages
        allApps = allApps.map { existing ->
            if (existing.packageName == item.packageName) {
                existing.copy(isExcluded = isExcluded)
            } else {
                existing
            }
        }
        applyFilter()
    }

    private fun confirmClearAllExclusions() {
        val count = excludedPackages.size
        if (count == 0) {
            Snackbar.make(
                binding.rootCoordinator,
                R.string.exclusion_none_to_clear,
                Snackbar.LENGTH_SHORT
            ).show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.exclusion_clear_confirm_title)
            .setMessage(getString(R.string.exclusion_clear_confirm_message, count))
            .setNegativeButton(R.string.color_picker_cancel, null)
            .setPositiveButton(R.string.exclusion_clear_confirm_action) { _, _ ->
                val updated = ConfigRepository.clearExcludedPackages(this)
                excludedPackages = updated.excludedPackages
                allApps = allApps.map { it.copy(isExcluded = false) }
                applyFilter()
                Snackbar.make(
                    binding.rootCoordinator,
                    R.string.exclusion_cleared_snackbar,
                    Snackbar.LENGTH_SHORT
                ).show()
            }
            .show()
    }

    private fun applyFilter() {
        val q = searchQuery.lowercase(Locale.ROOT)
        val filtered = allApps.filter { item ->
            val matchesMode = when (filterMode) {
                FilterMode.ALL -> true
                FilterMode.USER_APPS -> !item.isSystemApp
                FilterMode.EXCLUDED -> item.isExcluded
            }
            if (!matchesMode) return@filter false
            if (q.isEmpty()) return@filter true
            item.label.lowercase(Locale.ROOT).contains(q) ||
                item.packageName.lowercase(Locale.ROOT).contains(q)
        }
        adapter.submitList(filtered)
        binding.tvEmptyState.visibility =
            if (binding.progressLoading.visibility != View.VISIBLE && filtered.isEmpty()) {
                View.VISIBLE
            } else {
                View.GONE
            }
    }
}
