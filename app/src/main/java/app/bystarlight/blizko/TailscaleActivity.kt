// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import app.bystarlight.blizko.databinding.ActivityTailscaleBinding
import app.bystarlight.blizko.tailscale.TailscaleBackendState
import app.bystarlight.blizko.tailscale.TailscaleManager
import app.bystarlight.blizko.tailscale.TailscaleStatus

class TailscaleActivity : AppCompatActivity(), TailscaleManager.Listener {
    private lateinit var binding: ActivityTailscaleBinding
    private lateinit var tailscale: TailscaleManager
    private var suppressSwitchCallback = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityTailscaleBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.updatePadding(left = bars.left, right = bars.right, bottom = maxOf(bars.bottom, ime.bottom))
            binding.toolbar.updatePadding(top = bars.top)
            insets
        }
        tailscale = BlizkoApp.tailscale(this)
        binding.toolbar.setNavigationOnClickListener { finish() }

        val config = tailscale.store.load()
        suppressSwitchCallback = true
        binding.enabledSwitch.isChecked = config.enabled
        suppressSwitchCallback = false
        binding.root.post {
            binding.authKeyInput.setText(config.authKey)
            binding.hostnameInput.setText(config.hostname)
        }
        updateClearButtonVisibility()

        binding.enabledSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallback) return@setOnCheckedChangeListener
            val key = binding.authKeyInput.text?.toString()?.trim().orEmpty()
            if (isChecked && key.isEmpty() && !tailscale.store.hasPersistedNodeState()) {
                binding.authKeyLayout.error = "请先输入 Tailscale Auth Key"
                suppressSwitchCallback = true
                binding.enabledSwitch.isChecked = false
                suppressSwitchCallback = false
                return@setOnCheckedChangeListener
            }
            binding.authKeyLayout.error = null
            tailscale.setEnabled(isChecked)
        }

        binding.saveButton.setOnClickListener { saveAndConnect() }
        binding.logsButton.setOnClickListener { showLogsDialog() }
        binding.clearButton.setOnClickListener { confirmClear() }
    }

    override fun onStart() {
        super.onStart()
        tailscale.addListener(this)
    }

    override fun onStop() {
        tailscale.removeListener(this)
        super.onStop()
    }

    override fun onTailscaleStatus(status: TailscaleStatus) {
        renderStatus(status)
    }

    private fun saveAndConnect() {
        val authKey = binding.authKeyInput.text?.toString()?.trim().orEmpty()
        val hostname = binding.hostnameInput.text?.toString()?.trim().orEmpty()
        if (authKey.isEmpty() && !tailscale.store.hasPersistedNodeState()) {
            binding.authKeyLayout.error = "请输入 Tailscale Auth Key"
            return
        }
        binding.authKeyLayout.error = null
        suppressSwitchCallback = true
        binding.enabledSwitch.isChecked = true
        suppressSwitchCallback = false
        tailscale.saveAndApply(authKey = authKey, hostname = hostname, enabled = true)
        updateClearButtonVisibility()
    }

    private fun confirmClear() {
        MaterialAlertDialogBuilder(this)
            .setTitle("断开并清除 Tailscale 密钥？")
            .setMessage("此设备会退出当前 Tailscale 网络，并删除已保存的 Auth Key。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清除") { _, _ ->
                tailscale.disconnectAndClear()
                suppressSwitchCallback = true
                binding.enabledSwitch.isChecked = false
                suppressSwitchCallback = false
                binding.authKeyInput.setText("")
                binding.hostnameInput.setText(tailscale.store.defaultHostname())
                updateClearButtonVisibility()
            }
            .show()
    }

    private fun showLogsDialog() {
        val logText = tailscale.logs().ifBlank { "暂无 Tailscale 日志。" }
        MaterialAlertDialogBuilder(this)
            .setTitle("Tailscale 连接日志")
            .setMessage(logText)
            .setNeutralButton("复制") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Tailscale Logs", logText))
                Toast.makeText(this, "已复制日志", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun updateClearButtonVisibility() {
        binding.clearButton.visibility = if (tailscale.store.isConfigured()) View.VISIBLE else View.GONE
    }

    private fun renderStatus(status: TailscaleStatus) {
        updateClearButtonVisibility()
        val configured = tailscale.store.isConfigured()
        val enabled = tailscale.store.load().enabled

        val dotColor: Int
        val title: String
        var showProgress = false

        when {
            !configured -> {
                dotColor = ContextCompat.getColor(this, R.color.outline)
                title = "未配置"
            }
            !enabled && status.state == TailscaleBackendState.STOPPED -> {
                dotColor = ContextCompat.getColor(this, R.color.outline)
                title = "已关闭"
            }
            status.isRunning -> {
                dotColor = ContextCompat.getColor(this, R.color.success)
                title = "已连接"
            }
            status.state == TailscaleBackendState.STARTING -> {
                dotColor = ContextCompat.getColor(this, R.color.warning)
                title = "正在连接…"
                showProgress = true
            }
            status.state == TailscaleBackendState.NEEDS_MACHINE_AUTH -> {
                dotColor = ContextCompat.getColor(this, R.color.warning)
                title = "等待管理后台批准"
            }
            status.state == TailscaleBackendState.NEEDS_LOGIN || status.state == TailscaleBackendState.ERROR -> {
                dotColor = ContextCompat.getColor(this, R.color.error)
                title = "连接失败"
            }
            else -> {
                dotColor = ContextCompat.getColor(this, R.color.outline)
                title = "未连接"
            }
        }

        binding.statusDot.backgroundTintList = ColorStateList.valueOf(dotColor)
        binding.statusTitle.text = title
        binding.statusProgress.visibility = if (showProgress) View.VISIBLE else View.GONE

        val detailParts = ArrayList<String>()
        if (status.selfIp.isNotBlank()) detailParts.add("本机 IP：${status.selfIp}")
        if (status.selfDnsName.isNotBlank()) detailParts.add("主机名：${status.selfDnsName}")
        if (status.isRunning) {
            val onlineMacs = status.onlineMacPeers.size
            val onlinePeers = status.peers.count { it.online }
            detailParts.add(
                if (onlineMacs > 0) "在线 Mac：$onlineMacs 台（共 $onlinePeers 台在线节点）"
                else "在线节点：$onlinePeers 台"
            )
        }
        if (detailParts.isNotEmpty()) {
            binding.statusDetail.text = detailParts.joinToString("\n")
            binding.statusDetail.visibility = View.VISIBLE
        } else {
            binding.statusDetail.visibility = View.GONE
        }

        val errMsg = when {
            status.error.isNotBlank() -> status.error
            status.state == TailscaleBackendState.NEEDS_MACHINE_AUTH -> "请在 Tailscale 管理后台批准此设备。"
            else -> ""
        }
        if (errMsg.isNotBlank()) {
            binding.statusError.text = errMsg
            binding.statusError.visibility = View.VISIBLE
        } else {
            binding.statusError.visibility = View.GONE
        }
    }
}
