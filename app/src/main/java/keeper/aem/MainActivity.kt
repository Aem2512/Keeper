package keeper.aem

import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            val ctx = LocalContext.current
            val scheme = if (isSystemInDarkTheme()) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
            MaterialTheme(colorScheme = scheme) {
                Surface(modifier = Modifier.fillMaxSize()) { SetupScreen() }
            }
        }
    }
}

private fun isServiceEnabled(ctx: Context): Boolean {
    if (KeeperService.instance != null) return true
    val list = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        ?: return false
    val me = ComponentName(ctx, KeeperService::class.java)
    return list.split(':').any { ComponentName.unflattenFromString(it) == me }
}

@Composable
private fun SetupScreen() {
    val ctx = LocalContext.current
    @Suppress("DEPRECATION")
    val owner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    var tick by remember { mutableIntStateOf(0) }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) tick++ }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    val enabled = remember(tick) { isServiceEnabled(ctx) }
    val pinCount = remember(tick) { KeeperService.instance?.pins?.size ?: PinStore(ctx).loadStates().size }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text("Keeper", style = MaterialTheme.typography.headlineLarge)

        Section(if (enabled) "Accessibility: on" else "Accessibility: off") {
            Text("Keeper needs its accessibility service to take the screenshot and show pins on top of everything. It reads nothing on screen.")
            Button(onClick = { ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }) {
                Text("Open accessibility settings")
            }
            Text(
                "Switch greyed out? Open App info, tap ⋮ at the top right, choose Allow restricted settings, then try again.",
                style = MaterialTheme.typography.bodySmall
            )
            OutlinedButton(onClick = {
                ctx.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null))
                )
            }) { Text("App info") }
        }

        Section("Start a snip") {
            Text("Tap the Keeper tile in Quick Settings. You can also turn on the Keeper shortcut in its accessibility page (button, gesture or volume keys).")
            if (Build.VERSION.SDK_INT >= 33) {
                Button(onClick = {
                    val sbm = ctx.getSystemService(StatusBarManager::class.java)
                    sbm?.requestAddTileService(
                        ComponentName(ctx, CaptureTile::class.java),
                        ctx.getString(R.string.tile_label),
                        Icon.createWithResource(ctx, R.drawable.ic_pin),
                        ctx.mainExecutor
                    ) { }
                }) { Text("Add Quick Settings tile") }
            }
        }

        Section("How it works") {
            Text(
                "• Drag to select, then tap the pin button or double-tap the selection. Back or X cancels.\n" +
                    "• Drag a pin to move it, pinch to resize, double-tap to reset its size.\n" +
                    "• Long-press a pin: copy, save to Pictures/Keeper, share, opacity, click-through, close.\n" +
                    "• Click-through pins let touches reach the app below. Tap their small lock to turn it off.\n" +
                    "• Pins come back after a restart. Up to ${KeeperService.MAX_PINS} pins.\n" +
                    "• Apps that block screenshots (banking, some video apps) show up black."
            )
        }

        Section("ColorOS") {
            Text(
                "• Phone Manager: allow Keeper's accessibility if it asks\n" +
                    "• Allow auto-launch for Keeper\n" +
                    "• Battery: set Keeper to Unrestricted\n" +
                    "• Lock Keeper in recent apps"
            )
        }

        OutlinedButton(
            onClick = {
                val svc = KeeperService.instance
                if (svc != null) svc.closeAll() else PinStore(ctx).clear()
                tick++
            },
            enabled = pinCount > 0,
            modifier = Modifier.fillMaxWidth()
        ) { Text(if (pinCount > 0) "Close all pins ($pinCount)" else "No pins") }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}
