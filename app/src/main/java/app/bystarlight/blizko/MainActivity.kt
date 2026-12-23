// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import app.bystarlight.blizko.data.Computer
import app.bystarlight.blizko.data.ComputerStore
import app.bystarlight.blizko.data.DiscoveredMac
import app.bystarlight.blizko.data.NsdMacDiscovery
import app.bystarlight.blizko.databinding.ActivityMainBinding
import app.bystarlight.blizko.tailscale.TailscaleBackendState
import app.bystarlight.blizko.tailscale.TailscaleManager
import app.bystarlight.blizko.tailscale.TailscaleRouting
import app.bystarlight.blizko.tailscale.TailscaleStatus
import app.bystarlight.blizko.ui.ComputerAdapter
import app.bystarlight.blizko.ui.DiscoveredAdapter
import java.util.Locale

class MainActivity : AppCompatActivity(), TailscaleManager.Listener {
    private lateinit var binding: ActivityMainBinding
    private lateinit var store: ComputerStore
    private lateinit var tailscale: TailscaleManager
    private lateinit var adapter: ComputerAdapter
    private lateinit var discoveredAdapter: DiscoveredAdapter
    private lateinit var tailscaleAdapter: DiscoveredAdapter
    private var discovery: NsdMacDiscovery? = null

    private var savedItems: List<Computer> = emptyList()
    private var thumbnails: Map<String, Bitmap?> = emptyMap()
    private var discovered: List<DiscoveredMac> = emptyList()
    private var tailscaleStatus: TailscaleStatus = TailscaleStatus()
    private var discoveryError: String? = null
    private var viewMode: ComputerAdapter.ViewMode = ComputerAdapter.ViewMode.GRID
    private var lastGridSpanCount = 0

    private val editLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { reload() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            insets
        }
        store = ComputerStore(this)
        tailscale = BlizkoApp.tailscale(this)
        val prefs = getSharedPreferences("library_ui", MODE_PRIVATE)
        viewMode = if (prefs.getString("view_mode", "grid") == "list") {
            ComputerAdapter.ViewMode.LIST
        } else {
            ComputerAdapter.ViewMode.GRID
        }
        adapter = ComputerAdapter(
            onOpen = { computer ->
                startActivity(Intent(this, SessionActivity::class.java).putExtra(SessionActivity.EXTRA_COMPUTER_ID, computer.id))
            },
            onEdit = { computer -> openEditor(computer.id) },
        )
        discoveredAdapter = DiscoveredAdapter { mac -> openDiscovered(mac, viaTailscale = false) }
        tailscaleAdapter = DiscoveredAdapter { mac -> openDiscovered(mac, viaTailscale = true) }
        binding.list.adapter = adapter
        binding.list.itemAnimator = null
        binding.discoveryList.adapter = discoveredAdapter
        binding.discoveryList.itemAnimator = null
        binding.tailscaleList.adapter = tailscaleAdapter
        binding.tailscaleList.itemAnimator = null
        applyViewMode()

        binding.root.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft && viewMode == ComputerAdapter.ViewMode.GRID) {
                val span = computeGridSpanCount()
                if (span != lastGridSpanCount) applyViewMode()
            }
        }

        binding.tailscaleButton.setOnClickListener {
            startActivity(Intent(this, TailscaleActivity::class.java))
        }
        binding.viewModeButton.setOnClickListener { toggleViewMode() }
        binding.addButton.setOnClickListener { openEditor(null) }
        binding.emptyAdd.setOnClickListener { openEditor(null) }
        binding.rescanButton.setOnClickListener { rescan() }
        TooltipCompat.setTooltipText(binding.tailscaleButton, "Tailscale")
        TooltipCompat.setTooltipText(binding.rescanButton, "重新搜索")
        TooltipCompat.setTooltipText(binding.addButton, "添加电脑")

        discovery = NsdMacDiscovery(this, object : NsdMacDiscovery.Listener {
            override fun onDiscovered(macs: List<DiscoveredMac>, searching: Boolean, error: String?) {
                discovered = macs
                discoveryError = error
                renderContent()
            }
        })
    }

    override fun onStart() {
        super.onStart()
        discovery?.start()
        tailscale.addListener(this)
    }

    override fun onStop() {
        tailscale.removeListener(this)
        discovery?.stop()
        super.onStop()
    }

    override fun onTailscaleStatus(status: TailscaleStatus) {
        tailscaleStatus = status
        renderTailscaleBadge(status)
        renderContent()
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun toggleViewMode() {
        viewMode = if (viewMode == ComputerAdapter.ViewMode.GRID) {
            ComputerAdapter.ViewMode.LIST
        } else {
            ComputerAdapter.ViewMode.GRID
        }
        getSharedPreferences("library_ui", MODE_PRIVATE)
            .edit()
            .putString("view_mode", if (viewMode == ComputerAdapter.ViewMode.GRID) "grid" else "list")
            .apply()
        applyViewMode()
    }

    private fun computeGridSpanCount(): Int {
        val density = resources.displayMetrics.density
        val widthPx = binding.root.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val widthDp = (widthPx / density).toInt()
        return if (widthDp >= 600) (widthDp / 260).coerceIn(3, 4) else 2
    }

    private fun applyViewMode() {
        val isGrid = viewMode == ComputerAdapter.ViewMode.GRID
        val gridPad = if (isGrid) (12 * resources.displayMetrics.density).toInt() else 0
        binding.list.updatePadding(left = gridPad, right = gridPad)
        binding.discoveryList.updatePadding(left = gridPad, right = gridPad)
        binding.tailscaleList.updatePadding(left = gridPad, right = gridPad)
        if (isGrid) {
            val span = computeGridSpanCount()
            lastGridSpanCount = span
            binding.list.layoutManager = GridLayoutManager(this, span)
            binding.discoveryList.layoutManager = GridLayoutManager(this, span)
            binding.tailscaleList.layoutManager = GridLayoutManager(this, span)
        } else {
            lastGridSpanCount = 0
            binding.list.layoutManager = LinearLayoutManager(this)
            binding.discoveryList.layoutManager = LinearLayoutManager(this)
            binding.tailscaleList.layoutManager = LinearLayoutManager(this)
        }
        adapter.setViewMode(viewMode)
        discoveredAdapter.setViewMode(viewMode)
        tailscaleAdapter.setViewMode(viewMode)
        binding.viewModeButton.setImageResource(if (isGrid) R.drawable.ic_view_list else R.drawable.ic_view_grid)
        val desc = if (isGrid) "切换为列表视图" else "切换为网格视图"
        binding.viewModeButton.contentDescription = desc
        TooltipCompat.setTooltipText(binding.viewModeButton, desc)
    }

    private fun reload() {
        savedItems = store.all()
        thumbnails = savedItems.associate { it.id to store.loadThumbnail(it.id) }
        renderContent()
    }

    private fun renderTailscaleBadge(status: TailscaleStatus) {
        val dot = binding.tailscaleStatusDot
        when {
            status.isRunning -> {
                dot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.success))
                dot.visibility = View.VISIBLE
            }
            status.state == TailscaleBackendState.STARTING -> {
                dot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.warning))
                dot.visibility = View.VISIBLE
            }
            status.state == TailscaleBackendState.ERROR ||
                status.state == TailscaleBackendState.NEEDS_LOGIN ||
                status.state == TailscaleBackendState.NEEDS_MACHINE_AUTH -> {
                dot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.error))
                dot.visibility = View.VISIBLE
            }
            else -> dot.visibility = View.GONE
        }
    }

    private fun renderContent() {
        val onlinePeers = if (tailscaleStatus.isRunning) tailscaleStatus.peers.filter { it.online } else emptyList()
        val onlineIds = savedItems
            .filter { saved ->
                discovered.any { mac -> sameMac(saved, mac) } ||
                    onlinePeers.any { peer -> TailscaleRouting.matchesPeer(saved.host, peer) }
            }
            .map { it.id }
            .toSet()
        adapter.submit(savedItems, onlineIds, thumbnails)
        val nearby = discovered.filter { mac -> savedItems.none { sameMac(it, mac) } }
        discoveredAdapter.submit(nearby)
        val tailscaleMacs = if (tailscaleStatus.isRunning) {
            tailscaleStatus.onlineMacPeers
                .filter { peer -> peer.preferredIp.isNotBlank() }
                .filter { peer -> savedItems.none { TailscaleRouting.matchesPeer(it.host, peer) } }
                .map { peer -> DiscoveredMac(name = peer.displayName, host = peer.preferredIp, port = 5900) }
        } else {
            emptyList()
        }
        tailscaleAdapter.submit(tailscaleMacs)
        val hasSaved = savedItems.isNotEmpty()
        val hasNearby = nearby.isNotEmpty()
        val hasTailscale = tailscaleMacs.isNotEmpty()
        val error = discoveryError
        binding.list.visibility = if (hasSaved) View.VISIBLE else View.GONE
        binding.savedEmpty.visibility = if (!hasSaved && !hasNearby && !hasTailscale) View.VISIBLE else View.GONE
        binding.nearbyHeader.visibility = if (hasNearby) View.VISIBLE else View.GONE
        binding.discoveryList.visibility = if (hasNearby) View.VISIBLE else View.GONE
        binding.tailscaleHeader.visibility = if (hasTailscale) View.VISIBLE else View.GONE
        binding.tailscaleList.visibility = if (hasTailscale) View.VISIBLE else View.GONE
        if (error != null && discovered.isEmpty()) {
            binding.discoveryErrorText.text = error
            binding.discoveryErrorText.visibility = View.VISIBLE
        } else {
            binding.discoveryErrorText.visibility = View.GONE
        }
    }

    private fun rescan() {
        discovered = emptyList()
        discoveryError = null
        renderContent()
        discovery?.restart()
        tailscale.refreshStatusAsync()
    }

    private fun sameMac(saved: Computer, mac: DiscoveredMac): Boolean {
        if (saved.port != mac.port) return false
        if (normalizeHost(saved.host) == normalizeHost(mac.host)) return true
        return saved.name.equals(mac.name, ignoreCase = true) && normalizeHost(saved.host).endsWith(".local")
    }

    private fun normalizeHost(host: String): String =
        host.trim().removePrefix("[").removeSuffix("]").trimEnd('.').lowercase(Locale.ROOT)

    private fun openEditor(id: String?) {
        editLauncher.launch(Intent(this, EditComputerActivity::class.java).putExtra(EditComputerActivity.EXTRA_COMPUTER_ID, id))
    }

    private fun openDiscovered(mac: DiscoveredMac, viaTailscale: Boolean) {
        editLauncher.launch(
            Intent(this, EditComputerActivity::class.java)
                .putExtra(EditComputerActivity.EXTRA_PREFILL_NAME, mac.name)
                .putExtra(EditComputerActivity.EXTRA_PREFILL_HOST, mac.host)
                .putExtra(EditComputerActivity.EXTRA_PREFILL_PORT, mac.port)
                .putExtra(EditComputerActivity.EXTRA_PREFILL_TAILSCALE, viaTailscale)
        )
    }
}
