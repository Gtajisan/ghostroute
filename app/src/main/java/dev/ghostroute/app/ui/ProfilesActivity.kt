package dev.ghostroute.app.ui

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import dev.ghostroute.app.core.IdentityFactory
import dev.ghostroute.app.core.IdentityProfile
import dev.ghostroute.app.data.ProfileStore
import dev.ghostroute.app.databinding.ActivityListBinding
import dev.ghostroute.app.net.RotationController
import java.util.Locale

class ProfilesActivity : AppCompatActivity() {

    private lateinit var b: ActivityListBinding
    private lateinit var store: ProfileStore
    private lateinit var adapter: RowAdapter
    private var profiles: List<IdentityProfile> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityListBinding.inflate(layoutInflater)
        setContentView(b.root)
        store = RotationController.store()
        RotationController.bootstrap()

        b.listTitle.text = "Identities"
        b.listHint.text = "Tap to activate · long press to delete · each identity is a consistent fake device + location"
        b.btnPrimary.text = "New"
        b.btnSecondary.text = "Regenerate"

        adapter = RowAdapter(
            onClick = { i -> profiles.getOrNull(i)?.let { select(it) } },
            onLongClick = { i -> profiles.getOrNull(i)?.let { confirmDelete(it) } }
        )
        b.recyclerView.layoutManager = LinearLayoutManager(this)
        b.recyclerView.adapter = adapter

        b.btnPrimary.setOnClickListener {
            val p = IdentityFactory.create()
            RotationController.selectProfile(p)
            Toast.makeText(this, "Identity ${p.name} created", Toast.LENGTH_SHORT).show()
            reload()
        }
        b.btnSecondary.setOnClickListener {
            val current = RotationController.currentProfile() ?: return@setOnClickListener
            val fresh = IdentityFactory.regenerate(current)
            RotationController.selectProfile(fresh)
            Toast.makeText(this, "Identity regenerated", Toast.LENGTH_SHORT).show()
            reload()
        }
        reload()
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun reload() {
        profiles = store.profiles()
        val activeId = store.activeProfileId
        adapter.submit(profiles.map { p ->
            val active = p.id == activeId
            Row(
                title = (if (active) "> " else "") + p.name,
                subtitle = "${p.deviceModel} · Android ${p.androidVersion} · Chrome ${p.chromeMajor}\n" +
                    "${p.timezone} · ${p.locale} · GPS %.3f, %.3f".format(Locale.US, p.latitude, p.longitude) +
                    "\nUA: ${p.userAgent.take(70)}...",
                accent = active
            )
        })
    }

    private fun select(p: IdentityProfile) {
        RotationController.selectProfile(p)
        Toast.makeText(this, "Active identity: ${p.name}", Toast.LENGTH_SHORT).show()
        reload()
    }

    private fun confirmDelete(p: IdentityProfile) {
        if (profiles.size <= 1) {
            Toast.makeText(this, "Keep at least one identity", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Delete identity?")
            .setMessage(p.name)
            .setPositiveButton("Delete") { _, _ ->
                store.deleteProfile(p.id)
                RotationController.bootstrap()
                reload()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
