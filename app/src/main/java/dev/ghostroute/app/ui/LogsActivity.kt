package dev.ghostroute.app.ui

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import dev.ghostroute.app.data.ProfileStore
import dev.ghostroute.app.databinding.ActivityListBinding
import dev.ghostroute.app.net.RotationController
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class LogsActivity : AppCompatActivity() {

    private lateinit var b: ActivityListBinding
    private lateinit var store: ProfileStore
    private lateinit var adapter: RowAdapter
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityListBinding.inflate(layoutInflater)
        setContentView(b.root)
        store = RotationController.store()

        b.listTitle.text = "Event log"
        b.listHint.text = "Tunnel, rotation and block-wall events for this process"
        b.btnPrimary.text = "Clear"
        b.btnSecondary.text = "Refresh"

        adapter = RowAdapter(onClick = {})
        b.recyclerView.layoutManager = LinearLayoutManager(this)
        b.recyclerView.adapter = adapter

        b.btnPrimary.setOnClickListener {
            store.clearLogs()
            reload()
            Toast.makeText(this, "Log cleared", Toast.LENGTH_SHORT).show()
        }
        b.btnSecondary.setOnClickListener { reload() }
        reload()
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun reload() {
        adapter.submit(store.logs().map { e ->
            Row(
                title = "${timeFormat.format(Date(e.at))}  [${e.level}] ${e.tag}",
                subtitle = e.message
            )
        })
    }
}
