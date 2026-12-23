// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import app.bystarlight.blizko.data.Computer
import app.bystarlight.blizko.data.ComputerStore
import app.bystarlight.blizko.databinding.ActivityEditComputerBinding
import app.bystarlight.blizko.protocol.BandwidthProfile
import app.bystarlight.blizko.session.ConnectionMode
import app.bystarlight.blizko.session.DisplaySource
import app.bystarlight.blizko.session.HidpiMode
import app.bystarlight.blizko.session.VideoCodecPreference

class EditComputerActivity : AppCompatActivity() {
    private lateinit var binding: ActivityEditComputerBinding
    private lateinit var store: ComputerStore
    private var existing: Computer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityEditComputerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.updatePadding(left = bars.left, right = bars.right, bottom = maxOf(bars.bottom, ime.bottom))
            binding.toolbar.updatePadding(top = bars.top)
            insets
        }
        store = ComputerStore(this)
        existing = store.find(intent.getStringExtra(EXTRA_COMPUTER_ID))
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.title = if (existing == null) "添加电脑" else "编辑电脑"
        binding.deleteButton.visibility = if (existing == null) android.view.View.GONE else android.view.View.VISIBLE

        val loaded = existing
        if (loaded != null) {
            val c = loaded
            // Set text after the first layout pass so the outlined labels settle in their
            // floated position above the fields.
            binding.root.post {
                binding.nameInput.setText(c.name)
                binding.hostInput.setText(c.host)
                binding.portInput.setText(c.port.toString())
                binding.usernameInput.setText(c.username)
                binding.passwordInput.setText(c.password)
            }
            binding.modeGroup.check(when (c.connectionMode) {
                ConnectionMode.AUTO -> R.id.modeAuto
                ConnectionMode.HIGH_PERFORMANCE -> R.id.modeHighPerformance
                ConnectionMode.STANDARD -> R.id.modeStandard
            })
            binding.codecGroup.check(if (c.codec == VideoCodecPreference.HEVC) R.id.codecHevc else R.id.codecH264)
            binding.hidpiGroup.check(when (c.hidpi) {
                HidpiMode.AUTO -> R.id.hidpiAuto
                HidpiMode.RETINA_2X -> R.id.hidpiRetina
                HidpiMode.STANDARD_1X -> R.id.hidpiStandard
            })
            binding.displayGroup.check(if (c.displaySource == DisplaySource.DEVICE) R.id.displayDevice else R.id.displayMac)
            binding.bandwidthGroup.check(if (c.bandwidthProfile == BandwidthProfile.FULL) R.id.bandwidthFull else R.id.bandwidthConstrained)
            binding.hdrSwitch.isChecked = c.hdr
            binding.tailscaleSwitch.isChecked = c.useTailscale
        } else {
            binding.modeGroup.check(R.id.modeAuto)
            binding.codecGroup.check(R.id.codecHevc)
            binding.hidpiGroup.check(R.id.hidpiAuto)
            binding.displayGroup.check(R.id.displayDevice)
            binding.bandwidthGroup.check(R.id.bandwidthFull)
            binding.tailscaleSwitch.isChecked = intent.getBooleanExtra(EXTRA_PREFILL_TAILSCALE, false)
            // A nearby or Tailscale Mac picked from discovery: prefill what the service told us.
            val prefillHost = intent.getStringExtra(EXTRA_PREFILL_HOST)
            val prefillName = intent.getStringExtra(EXTRA_PREFILL_NAME).orEmpty()
            val prefillPort = intent.getIntExtra(EXTRA_PREFILL_PORT, 5900)
            if (!prefillHost.isNullOrBlank()) {
                binding.root.post {
                    if (prefillName.isNotBlank()) binding.nameInput.setText(prefillName)
                    binding.hostInput.setText(prefillHost)
                    binding.portInput.setText(prefillPort.coerceIn(1, 65535).toString())
                }
            }
        }

        binding.saveButton.setOnClickListener { save() }
        binding.deleteButton.setOnClickListener { confirmDelete() }
    }

    private fun save() {
        val host = binding.hostInput.text?.toString()?.trim().orEmpty()
        val port = binding.portInput.text?.toString()?.trim()?.toIntOrNull() ?: 5900
        val username = binding.usernameInput.text?.toString()?.trim().orEmpty()
        val name = binding.nameInput.text?.toString()?.trim().orEmpty().ifBlank { host.substringBefore('.').ifBlank { "Mac" } }
        var valid = true
        if (host.isEmpty()) { binding.hostLayout.error = "请输入 Mac 地址或主机名"; valid = false }
        else binding.hostLayout.error = null
        if (port !in 1..65535) { binding.portLayout.error = "端口范围 1–65535"; valid = false } else binding.portLayout.error = null
        if (username.isEmpty()) { binding.usernameLayout.error = "请输入账户名"; valid = false }
        else binding.usernameLayout.error = null
        if (!valid) return

        val mode = when (binding.modeGroup.checkedButtonId) {
            R.id.modeHighPerformance -> ConnectionMode.HIGH_PERFORMANCE
            R.id.modeStandard -> ConnectionMode.STANDARD
            else -> ConnectionMode.AUTO
        }
        val codec = if (binding.codecGroup.checkedButtonId == R.id.codecH264) VideoCodecPreference.H264 else VideoCodecPreference.HEVC
        val hidpi = when (binding.hidpiGroup.checkedButtonId) {
            R.id.hidpiRetina -> HidpiMode.RETINA_2X
            R.id.hidpiStandard -> HidpiMode.STANDARD_1X
            else -> HidpiMode.AUTO
        }
        val display = if (binding.displayGroup.checkedButtonId == R.id.displayMac) DisplaySource.MAC_DISPLAYS else DisplaySource.DEVICE
        val bandwidth = if (binding.bandwidthGroup.checkedButtonId == R.id.bandwidthConstrained) BandwidthProfile.CONSTRAINED else BandwidthProfile.FULL
        val computer = (existing ?: Computer(name = name, host = host, username = username)).copy(
            name = name, host = host, port = port, username = username,
            password = binding.passwordInput.text?.toString().orEmpty(),
            connectionMode = mode, codec = codec, hidpi = hidpi, hdr = binding.hdrSwitch.isChecked,
            bandwidthProfile = bandwidth, displaySource = display,
            useTailscale = binding.tailscaleSwitch.isChecked,
        )
        store.save(computer)
        setResult(RESULT_OK)
        finish()
    }

    private fun confirmDelete() {
        val c = existing ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle("删除「${c.name}」？")
            .setMessage("保存在此设备上的密码也会一并删除。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ -> store.delete(c.id); setResult(RESULT_OK); finish() }
            .show()
    }

    companion object {
        const val EXTRA_COMPUTER_ID = "computer_id"
        const val EXTRA_PREFILL_NAME = "prefill_name"
        const val EXTRA_PREFILL_HOST = "prefill_host"
        const val EXTRA_PREFILL_PORT = "prefill_port"
        const val EXTRA_PREFILL_TAILSCALE = "prefill_tailscale"
    }
}
