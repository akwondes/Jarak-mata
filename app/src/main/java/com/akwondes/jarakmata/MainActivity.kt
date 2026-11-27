package com.akwondes.jarakmata

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { Screen() } }
    }
}

@Composable
fun Screen() {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) tick++ }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }

    val camOk = remember(tick) {
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    }
    val overlayOk = remember(tick) { Settings.canDrawOverlays(ctx) }
    val notifOk = remember(tick) {
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    val camLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }

    var th by remember { mutableFloatStateOf(Prefs.threshold(ctx)) }
    var eco by remember { mutableStateOf(Prefs.eco(ctx)) }
    var ipd by remember { mutableFloatStateOf(Prefs.ipd(ctx)) }
    var actual by remember { mutableStateOf("30") }
    val running by Monitor.running.collectAsState()
    val dist by Monitor.distance.collectAsState()
    val raw by Monitor.raw.collectAsState()

    Column(
        Modifier
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Jarak Mata", fontSize = 28.sp)
        Text("Layar merah muncul jika wajah lebih dekat dari batas jarak.")

        Text("1. Izin", fontSize = 18.sp)
        if (camOk) Text("✔ Kamera") else
            Button(onClick = { camLauncher.launch(Manifest.permission.CAMERA) }) { Text("Izinkan kamera") }
        if (overlayOk) Text("✔ Tampil di atas aplikasi lain") else
            Button(onClick = {
                ctx.startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}"))
                )
            }) { Text("Izinkan tampil di atas aplikasi lain") }
        if (notifOk) Text("✔ Notifikasi (boleh dimatikan di pengaturan HP)") else
            Button(onClick = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }) { Text("Izinkan notifikasi (opsional)") }
        OutlinedButton(onClick = {
            ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }) { Text("Atur baterai: pilih Jarak Mata, Tidak dibatasi") }

        Text("2. Batas jarak", fontSize = 18.sp)
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            OutlinedButton(onClick = { th = (th - 1f).coerceAtLeast(15f); Prefs.setThreshold(ctx, th) }) { Text("−") }
            Text("${th.toInt()} cm", fontSize = 22.sp)
            OutlinedButton(onClick = { th = (th + 1f).coerceAtMost(60f); Prefs.setThreshold(ctx, th) }) { Text("+") }
        }

        Row(
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text("Mode hemat baterai", fontSize = 16.sp)
            Switch(checked = eco, onCheckedChange = { eco = it; Prefs.setEco(ctx, it) })
        }
        Text("Saat wajah jauh, kamera dimatikan 3 detik di sela pengecekan. Kamera juga mati saat layar mati.")

        Text("Pemakai", fontSize = 18.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("Dewasa" to 63f, "Anak" to 55f, "Anak kecil" to 50f).forEach { (nama, v) ->
                if (ipd == v) {
                    Button(onClick = {}) { Text(nama) }
                } else {
                    OutlinedButton(onClick = { ipd = v; Prefs.setIpd(ctx, v); Prefs.setCalib(ctx, 1f) }) { Text(nama) }
                }
            }
        }
        Text("Wajah anak lebih kecil. Pilih sesuai pemakai, lalu kalibrasi ulang.")

        Text("3. Jalankan", fontSize = 18.sp)
        Button(
            enabled = camOk && overlayOk,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                val i = Intent(ctx, DistanceService::class.java)
                if (running) ctx.stopService(i) else ContextCompat.startForegroundService(ctx, i)
            }
        ) { Text(if (running) "Hentikan" else "Mulai") }

        val d = dist
        Text(
            when {
                !running -> "Belum berjalan"
                d == null -> "Wajah tidak terdeteksi"
                else -> "Jarak sekarang: ${"%.0f".format(d)} cm"
            },
            fontSize = 20.sp
        )

        Spacer(Modifier.height(8.dp))
        Text("4. Kalibrasi (disarankan)", fontSize = 18.sp)
        Text("Jalankan, pegang HP pada jarak yang diukur dengan penggaris, isi jarak itu, lalu tekan Kalibrasi.")
        OutlinedTextField(
            value = actual,
            onValueChange = { actual = it },
            label = { Text("Jarak sebenarnya (cm)") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth()
        )
        Button(
            enabled = running && raw != null,
            onClick = {
                val a = actual.toFloatOrNull()
                val r = raw
                if (a != null && r != null && r > 0f) Prefs.setCalib(ctx, a / r)
            }
        ) { Text("Kalibrasi") }
        OutlinedButton(onClick = { Prefs.setCalib(ctx, 1f) }) { Text("Reset kalibrasi") }
    }
}
