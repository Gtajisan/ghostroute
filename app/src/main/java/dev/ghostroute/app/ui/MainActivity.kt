package dev.ghostroute.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import dev.ghostroute.app.R
import dev.ghostroute.app.core.IdentityFactory
import dev.ghostroute.app.core.TunnelMode
import dev.ghostroute.app.data.ProfileStore
import dev.ghostroute.app.databinding.ActivityMainBinding
import dev.ghostroute.app.location.GhostLocationService
import dev.ghostroute.app.net.RotationController
import dev.ghostroute.app.net.RotationEngine
import dev.ghostroute.app.vpn.GhostVpnService
import dev.ghostroute.app.web.ContainerActivity
import dev.ghostroute.app.web.WebViewSupport
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var store: ProfileStore
    private val handler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var suppress = false
    private var pendingTunnel = false

    private val vpnPermission = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && pendingTunnel) {
            GhostVpnService.start(this, store.tunnelMode)
        } else {
            toast("VPN permission not granted")
        }
        pendingTunnel = false
        refresh()
    }

    private val locationPermission = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.any { it }) startMockLocation() else {
            b.switchWechat.isChecked = false
            toast("Location permission needed for mock GPS")
        }
    }

    private val refresher = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 1500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        store = RotationController.store()
        RotationController.bootstrap()

        b.btnConnect.setOnClickListener {
            if (GhostVpnService.running) {
                GhostVpnService.stop(this)
                handler.postDelayed({ refresh() }, 400)
            } else connectTunnel()
        }

        b.btnRotate.setOnClickListener { rotateNow() }

        b.btnProbe.setOnClickListener {
            val node = RotationController.currentNode()
            if (node == null) {
                toast("Add an exit first")
                return@setOnClickListener
            }
            toast("Probing ${node.label.ifBlank { node.endpoint }}...")
            io.execute {
                val r = RotationController.probeNode(node)
                runOnUiThread {
                    refresh()
                    toast(
                        if (r.ok) "Exit IP ${r.exitIp} ${r.country} (${r.latencyMs} ms)"
                        else "Probe failed: ${r.error}"
                    )
                }
            }
        }

        b.btnIdentity.setOnClickListener { newIdentity() }

        b.btnFb.setOnClickListener { openContainer(ContainerActivity.FB_URL) }
        b.btnIg.setOnClickListener { openContainer(ContainerActivity.IG_URL) }

        b.btnExits.setOnClickListener { startActivity(Intent(this, ExitsActivity::class.java)) }
        b.btnProfiles.setOnClickListener { startActivity(Intent(this, ProfilesActivity::class.java)) }
        b.btnLogs.setOnClickListener { startActivity(Intent(this, LogsActivity::class.java)) }

        b.switchAuto.setOnCheckedChangeListener { _, checked ->
            if (!suppress) store.autoRotate = checked
        }

        b.switchWechat.setOnCheckedChangeListener { _, checked ->
            if (suppress) return@setOnCheckedChangeListener
            if (checked) {
                val hasPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED
                if (!hasPerm) {
                    locationPermission.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                    )
                } else startMockLocation()
            } else GhostLocationService.stop(this)
        }

        b.modeGroup.setOnCheckedChangeListener { _, id ->
            if (suppress) return@setOnCheckedChangeListener
            val mode = if (id == R.id.modeFull) TunnelMode.FULL_DEVICE else TunnelMode.CONTAINER_ONLY
            store.tunnelMode = mode
            store.log("INFO", "settings", "Tunnel scope -> ${mode.name.lowercase()}")
            if (GhostVpnService.running) {
                // Re-establish with the new scope.
                GhostVpnService.start(this, mode)
            }
            refresh()
        }

        // Request POST_NOTIFICATIONS once on Android 13+ so the tunnel notification can show.
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
                .launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun connectTunnel() {
        val node = RotationController.currentNode()
        if (node == null) {
            toast("Add an exit first (Exits screen)")
            startActivity(Intent(this, ExitsActivity::class.java))
            return
        }
        val prepare: Intent? = VpnService.prepare(this)
        if (prepare != null) {
            pendingTunnel = true
            vpnPermission.launch(prepare)
        } else {
            GhostVpnService.start(this, store.tunnelMode)
            handler.postDelayed({ refresh() }, 500)
        }
    }

    private fun rotateNow() {
        val all = store.exits()
        val current = RotationController.currentNode()
        val next = RotationEngine.pick(
            all, System.currentTimeMillis(),
            setOfNotNull(current?.id)
        ) ?: RotationEngine.pick(all, System.currentTimeMillis())
        if (next == null) {
            toast("No usable exit")
            return
        }
        RotationController.selectNode(next)
        toast("Exit -> ${next.label.ifBlank { next.endpoint }}")
        refresh()
    }

    private fun newIdentity() {
        val current = RotationController.currentProfile()
            ?: IdentityFactory.create("primary")
        val fresh = IdentityFactory.regenerate(current)
        RotationController.selectProfile(fresh)
        toast("New identity: ${fresh.deviceModel} / ${fresh.timezone}")
        refresh()
    }

    private fun startMockLocation() {
        val p = RotationController.currentProfile() ?: return
        GhostLocationService.start(this, p.latitude, p.longitude, p.accuracyMeters)
        toast("Mock GPS -> %.4f, %.4f".format(Locale.US, p.latitude, p.longitude))
    }

    private fun openContainer(url: String) {
        if (!WebViewSupport.proxyOverrideAvailable(this)) {
            toast("Tunnel required for this WebView build")
        }
        startActivity(
            Intent(this, ContainerActivity::class.java).putExtra(ContainerActivity.EXTRA_URL, url)
        )
    }

    private fun refresh() {
        val running = GhostVpnService.running
        b.statusLine.text = if (running) {
            "Tunnel active · ${store.tunnelMode.name.lowercase().replace('_', ' ')}"
        } else {
            "Disconnected"
        }

        val node = RotationController.currentNode()
        if (node == null) {
            b.exitValue.text = "No exit"
            b.exitMeta.text = "Open Exits and add a SOCKS5 or HTTP CONNECT endpoint"
        } else {
            b.exitValue.text = node.label.ifBlank { node.endpoint }
            val parts = mutableListOf<String>()
            parts.add("${node.protocol.name.lowercase()} ${node.endpoint}")
            if (node.exitIp.isNotBlank()) parts.add("${node.exitIp} ${node.exitCountry}".trim())
            if (node.latencyMs >= 0) parts.add("${node.latencyMs} ms")
            if (node.isCooling()) parts.add("cooling ${((node.cooldownUntil - System.currentTimeMillis()) / 1000)}s")
            b.exitMeta.text = parts.joinToString(" · ")
        }

        val profile = RotationController.currentProfile()
        if (profile == null) {
            b.identityValue.text = "No identity"
            b.identityMeta.text = "Open Identities to create one"
        } else {
            b.identityValue.text = "${profile.name} · ${profile.deviceModel}"
            b.identityMeta.text =
                "Android ${profile.androidVersion} · ${profile.timezone} · ${profile.locale} · " +
                    "GPS %.3f, %.3f".format(Locale.US, profile.latitude, profile.longitude)
        }

        b.btnConnect.text = if (running) "Disconnect tunnel" else "Connect tunnel"

        suppress = true
        b.switchAuto.isChecked = store.autoRotate
        b.switchWechat.isChecked = GhostLocationService.running
        b.modeContainer.isChecked = store.tunnelMode == TunnelMode.CONTAINER_ONLY
        b.modeFull.isChecked = store.tunnelMode == TunnelMode.FULL_DEVICE
        suppress = false
    }

    override fun onResume() {
        super.onResume()
        RotationController.init(this)
        refresh()
        handler.removeCallbacks(refresher)
        handler.postDelayed(refresher, 800)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refresher)
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(refresher)
        io.shutdownNow()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
