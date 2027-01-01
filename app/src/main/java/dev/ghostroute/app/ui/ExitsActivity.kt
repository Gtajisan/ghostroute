package dev.ghostroute.app.ui

import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import dev.ghostroute.app.core.ExitNode
import dev.ghostroute.app.core.ProtocolKind
import dev.ghostroute.app.data.ProfileStore
import dev.ghostroute.app.databinding.ActivityListBinding
import dev.ghostroute.app.net.RotationController
import java.util.concurrent.Executors

class ExitsActivity : AppCompatActivity() {

    private lateinit var b: ActivityListBinding
    private lateinit var store: ProfileStore
    private lateinit var adapter: RowAdapter
    private val io = Executors.newSingleThreadExecutor()
    private var exits: List<ExitNode> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityListBinding.inflate(layoutInflater)
        setContentView(b.root)
        store = RotationController.store()

        b.listTitle.text = "Exits"
        b.listHint.text = "Tap to activate · long press to delete · Probe all measures exit IP and latency"
        b.btnPrimary.text = "Add"
        b.btnSecondary.text = "Probe all"

        adapter = RowAdapter(
            onClick = { i -> exits.getOrNull(i)?.let { select(it) } },
            onLongClick = { i -> exits.getOrNull(i)?.let { confirmDelete(it) } }
        )
        b.recyclerView.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(this)
        b.recyclerView.adapter = adapter

        b.btnPrimary.setOnClickListener { showAddDialog() }
        b.btnSecondary.setOnClickListener { probeAll() }
        reload()
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun reload() {
        exits = store.exits()
        val activeId = store.activeNodeId
        val now = System.currentTimeMillis()
        adapter.submit(exits.map { node ->
            val active = node.id == activeId
            val status = buildString {
                if (active) append("ACTIVE · ")
                when {
                    !node.enabled -> append("disabled")
                    node.isCooling(now) -> append("cooling ${((node.cooldownUntil - now) / 1000)}s")
                    node.latencyMs >= 0 -> append("${node.latencyMs} ms")
                    else -> append("not probed")
                }
                if (node.exitIp.isNotBlank()) append(" · ${node.exitIp} ${node.exitCountry}")
                if (node.bannedCount > 0) append(" · burns ${node.bannedCount}")
            }
            Row(
                title = (if (active) "> " else "") + node.label.ifBlank { node.endpoint },
                subtitle = "${node.protocol.name.lowercase()} ${node.host}:${node.port}  |  $status",
                accent = active
            )
        })
    }

    private fun select(node: ExitNode) {
        RotationController.selectNode(node)
        Toast.makeText(this, "Active exit: ${node.label.ifBlank { node.endpoint }}", Toast.LENGTH_SHORT).show()
        reload()
    }

    private fun probeAll() {
        Toast.makeText(this, "Probing all exits...", Toast.LENGTH_SHORT).show()
        io.execute {
            RotationController.probeAll()
            runOnUiThread { reload() }
        }
    }

    private fun confirmDelete(node: ExitNode) {
        AlertDialog.Builder(this)
            .setTitle("Delete exit?")
            .setMessage("${node.label.ifBlank { node.endpoint }}")
            .setPositiveButton("Delete") { _, _ ->
                store.deleteExit(node.id)
                store.log("INFO", "exits", "Removed exit ${node.label.ifBlank { node.endpoint }}")
                reload()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun field(hint: String, type: Int = InputType.TYPE_CLASS_TEXT): EditText = EditText(this).apply {
        this.hint = hint
        inputType = type
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun showAddDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val label = field("Label (e.g. US-West-1)")
        val host = field("Host / IP")
        val port = field("Port", InputType.TYPE_CLASS_NUMBER).apply { setText("1080") }
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@ExitsActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("SOCKS5", "HTTP CONNECT")
            )
        }
        val user = field("Username (optional)")
        val pass = field("Password (optional)", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val region = field("Region tag (optional, e.g. us)")
        listOf(label, host, port, spinner, user, pass, region).forEach { box.addView(it) }

        AlertDialog.Builder(this)
            .setTitle("Add exit")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val h = host.text.toString().trim()
                if (h.isBlank()) {
                    Toast.makeText(this, "Host is required", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val p = port.text.toString().trim().toIntOrNull() ?: 1080
                val node = ExitNode(
                    label = label.text.toString().trim().ifBlank { "$h:$p" },
                    host = h,
                    port = p,
                    protocol = if (spinner.selectedItemPosition == 1) ProtocolKind.HTTP_CONNECT else ProtocolKind.SOCKS5,
                    username = user.text.toString().trim(),
                    password = pass.text.toString(),
                    expectedRegion = region.text.toString().trim()
                )
                store.upsertExit(node)
                if (store.activeNodeId.isBlank()) store.activeNodeId = node.id
                store.log("INFO", "exits", "Added exit ${node.label} (${node.protocol.name.lowercase()} ${node.endpoint})")
                reload()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
    }
}
