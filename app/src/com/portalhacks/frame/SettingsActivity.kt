package com.portalhacks.frame

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Bundle
import android.net.Uri
import android.provider.Settings
import android.util.Log
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.net.NetworkInterface
import java.util.Collections
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.foundation.border
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.Surface
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import android.widget.Toast
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.isActive
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.roundToInt

/**
 * The Photos setup/settings screen, in Jetpack Compose (migration Milestone 3).
 * Replaces the view-based status screen; reuses the existing prefs
 * ({@link ConfigReceiver}) and hands off to the Java {@link PhotosActivity} for
 * the camera scanner / manual entry (those flows are ported in a later milestone).
 */
class SettingsActivity : ComponentActivity() {

    private val TAG = "SettingsActivity"

    private val prefs: SharedPreferences
        get() = getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)

    // Used to load the album's first photo for the preview thumbnail (reuses the
    // slideshow's on-disk image cache).
    private val loader by lazy { ImageLoader(this) }

    // Bumped on resume so the screen re-reads prefs after returning from the scanner /
    // manual entry (the album may have changed there).
    private val resumeTick = mutableIntStateOf(0)

    override fun onResume() {
        super.onResume()
        resumeTick.intValue++
        // Re-assert Frame (and restart the guard if it was killed) when opted in.
        ScreensaverGuardService.startIfEnabled(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AlbumCache.setContext(this)
        setContent {
            val fontScaleState = rememberPrefFloat(ConfigReceiver.KEY_FONT_SCALE, ConfigReceiver.DEFAULT_FONT_SCALE)
            val currentDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(
                    density = currentDensity.density,
                    fontScale = currentDensity.fontScale * fontScaleState.value
                )
            ) {
                MaterialTheme(
                    colorScheme = darkColorScheme(
                        primary = PortalColors.Blue,
                        onPrimary = PortalColors.OnPrimary,
                        background = PortalColors.Bg,
                        surface = PortalColors.Surface,
                    ),
                    typography = rememberInterTypography(this, fontScaleState.value),
                ) {
                    SettingsScreen(fontScaleState)
                }
            }
        }
    }

    private fun openScreensaver() {
        try {
            startActivity(Intent(Settings.ACTION_DREAM_SETTINGS))
        } catch (_: Exception) {
        }
    }

    /**
     * Make Frame the screensaver. With WRITE_SECURE_SETTINGS we set it directly and
     * start the guard so the launcher can't reclaim the slot on rotation; otherwise we
     * fall back to the system Screen-saver picker.
     */
    private fun enableScreensaver() {
        prefs.edit().putBoolean(ConfigReceiver.KEY_GUARD, true).apply()
        if (Screensaver.claim(this)) {
            ScreensaverGuardService.start(this)
        } else {
            openScreensaver()
        }
    }

    private fun gotoPhotos(goto: String) {
        startActivity(Intent(this, PhotosActivity::class.java).putExtra("goto", goto))
    }

    private fun startScreensaverNow() {
        startActivity(Intent(this, SlideshowComposeActivity::class.java))
    }

    private fun refreshAlbumsNow(
        urls: List<String>,
        onStatus: (String) -> Unit,
        onFinished: () -> Unit,
    ) {
        if (urls.isEmpty()) {
            onStatus("No albums to refresh.")
            onFinished()
            return
        }
        val remaining = java.util.concurrent.atomic.AtomicInteger(urls.size)
        val refreshed = java.util.concurrent.atomic.AtomicInteger(0)
        val failed = java.util.concurrent.atomic.AtomicInteger(0)
        onStatus("Refreshing ${urls.size} album" + if (urls.size == 1) "" else "s" + "…")
        for (url in urls) {
            loader.executor().execute {
                try {
                    val album = PhotoSources.fetch(url)
                    AlbumCache.write(prefs, url, album.slides, album.title)
                    refreshed.incrementAndGet()
                } catch (_: Exception) {
                    failed.incrementAndGet()
                } finally {
                    if (remaining.decrementAndGet() == 0) {
                        runOnUiThread {
                            val ok = refreshed.get()
                            val bad = failed.get()
                            onStatus(
                                when {
                                    bad == 0 -> "Refreshed $ok album" + if (ok == 1) "" else "s" + "."
                                    ok == 0 -> "Couldn't refresh albums right now."
                                    else -> "Refreshed $ok album" + if (ok == 1) "" else "s" +
                                        "; $bad failed."
                                },
                            )
                            onFinished()
                        }
                    }
                }
            }
        }
    }

    private fun checkForUpdates(
        onResult: (UpdateChecker.UpdateManifest?, String) -> Unit,
    ) {
        loader.executor().execute {
            val manifest = UpdateChecker.fetchManifest()
            val current = UpdateChecker.currentVersionCode(this)
            runOnUiThread {
                when {
                    manifest == null ->
                        onResult(null, "Couldn't reach GitHub — try again later.")
                    manifest.versionCode <= current ->
                        onResult(null, "You're on the latest version (${UpdateChecker.currentVersionName(this)}).")
                    else ->
                        onResult(
                            manifest,
                            "Version ${manifest.versionName} is available (you have " +
                                "${UpdateChecker.currentVersionName(this)}).",
                        )
                }
            }
        }
    }

    private fun downloadAndInstallUpdate(
        manifest: UpdateChecker.UpdateManifest,
        onProgress: (Int, Float, Float) -> Unit,
        onStatus: (String) -> Unit,
        onFinished: (Boolean) -> Unit,
    ) {
        val cached = UpdateInstaller.isCachedAndValid(this, manifest)
        if (cached != null) {
            onStatus("Installing update automatically…")
            ScreenControl.enableAccessibility(this)
            PortalAccessibilityService.armAutoInstall()
            val launched = UpdateInstaller.promptInstall(this, cached)
            if (launched) {
                onStatus("Installing update automatically in background…")
            } else {
                onStatus("Permission required: allow Frame to install unknown apps, then tap Install.")
            }
            onFinished(launched)
            return
        }

        loader.executor().execute {
            runOnUiThread { onStatus("Starting download…") }
            val result = UpdateInstaller.download(this, manifest) { pct, curMb, totMb ->
                runOnUiThread {
                    onProgress(pct, curMb, totMb)
                    if (totMb > 0) {
                        onStatus("Downloading update… $pct% (${"%.1f".format(curMb)} / ${"%.1f".format(totMb)} MB)")
                    } else {
                        onStatus("Downloading update… ${"%.1f".format(curMb)} MB")
                    }
                }
            }
            runOnUiThread {
                when (result) {
                    is UpdateInstaller.Result.Ready -> {
                        onStatus("Installing update automatically…")
                        ScreenControl.enableAccessibility(this)
                        PortalAccessibilityService.armAutoInstall()
                        val launched = UpdateInstaller.promptInstall(this, result.file)
                        if (launched) {
                            onStatus("Installing update automatically in background…")
                        } else {
                            onStatus("Permission required: allow Frame to install unknown apps, then tap Install.")
                        }
                        onFinished(launched)
                    }
                    is UpdateInstaller.Result.Error -> {
                        onStatus(result.message)
                        onFinished(false)
                    }
                }
            }
        }
    }

    private fun isOurScreensaver(): Boolean = try {
        val enabled = Settings.Secure.getInt(contentResolver, "screensaver_enabled", 0) == 1
        val comp = Settings.Secure.getString(contentResolver, "screensaver_components")
        enabled && comp != null && comp.contains(packageName)
    } catch (_: Exception) {
        false
    }

    @Composable
    private fun rememberPrefFloat(key: String, defaultValue: Float): MutableState<Float> {
        val state = remember(key) { mutableStateOf(prefs.getFloat(key, defaultValue)) }
        DisposableEffect(key) {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changedKey ->
                if (changedKey == key) {
                    state.value = prefs.getFloat(key, defaultValue)
                }
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            onDispose {
                prefs.unregisterOnSharedPreferenceChangeListener(listener)
            }
        }
        return state
    }

    @Composable
    private fun rememberPrefBoolean(key: String, defaultValue: Boolean): MutableState<Boolean> {
        val state = remember(key) { mutableStateOf(prefs.getBoolean(key, defaultValue)) }
        DisposableEffect(key) {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changedKey ->
                if (changedKey == key) {
                    state.value = prefs.getBoolean(key, defaultValue)
                }
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            onDispose {
                prefs.unregisterOnSharedPreferenceChangeListener(listener)
            }
        }
        return state
    }

    @Composable
    private fun rememberPrefInt(key: String, defaultValue: Int): MutableState<Int> {
        val state = remember(key) { mutableIntStateOf(prefs.getInt(key, defaultValue)) }
        DisposableEffect(key) {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changedKey ->
                if (changedKey == key) {
                    state.value = prefs.getInt(key, defaultValue)
                }
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            onDispose {
                prefs.unregisterOnSharedPreferenceChangeListener(listener)
            }
        }
        return state
    }

    @Composable
    private fun rememberPrefLong(key: String, defaultValue: Long): MutableState<Long> {
        val state = remember(key) { mutableLongStateOf(prefs.getLong(key, defaultValue)) }
        DisposableEffect(key) {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changedKey ->
                if (changedKey == key) {
                    state.value = prefs.getLong(key, defaultValue)
                }
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            onDispose {
                prefs.unregisterOnSharedPreferenceChangeListener(listener)
            }
        }
        return state
    }

    @Composable
    private fun rememberPrefString(key: String, defaultValue: String?): MutableState<String?> {
        val state = remember(key) { mutableStateOf(prefs.getString(key, defaultValue)) }
        DisposableEffect(key) {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changedKey ->
                if (changedKey == key) {
                    state.value = prefs.getString(key, defaultValue)
                }
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            onDispose {
                prefs.unregisterOnSharedPreferenceChangeListener(listener)
            }
        }
        return state
    }

    @Composable
    private fun rememberPrefAlbums(): MutableState<List<String>> {
        val state = remember { mutableStateOf(Albums.list(prefs)) }
        DisposableEffect(Unit) {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changedKey ->
                if (changedKey == ConfigReceiver.KEY_ALBUMS) {
                    state.value = Albums.list(prefs)
                }
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            onDispose {
                prefs.unregisterOnSharedPreferenceChangeListener(listener)
            }
        }
        return state
    }

    // ----------------------------------------------------------------- UI

    enum class SettingsSection(val title: String) {
        ROOT("Settings"),
        PLAYBACK("Slideshow Playback"),
        SUB_BACKGROUND_BLUR("Background Fill Blur"),
        SUB_SHOWCASE("Photo Showcase & Filter"),
        PHOTO_ALBUMS("Photo Albums & Sources"),
        DISPLAY_NIGHT("Display & Night Mode"),
        CLOCK_CHIME("Clock, Weather & Chime"),
        MEDIA_STREAMING("Media & Audio Streaming"),
        HOME_ASSISTANT("Home Assistant & Web Remote"),
        SYSTEM_UPDATE("Software Update & System"),
        UNINSTALL("Revert & Uninstall Frame"),
    }

    @Composable
    private fun IosTopBar(
        title: String,
        backText: String = "Settings",
        onBack: (() -> Unit)? = null,
        onDone: (() -> Unit)? = null,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            if (onBack != null) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onBack() }
                        .padding(vertical = 6.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "‹ ",
                        color = PortalColors.Blue,
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Light,
                    )
                    Text(
                        backText,
                        color = PortalColors.Blue,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            } else {
                Spacer(Modifier.width(1.dp))
            }

            Text(
                text = title,
                color = PortalColors.Text,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )

            if (onDone != null) {
                Text(
                    "Done",
                    color = PortalColors.Blue,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onDone() }
                        .padding(vertical = 6.dp, horizontal = 8.dp),
                )
            } else {
                Spacer(Modifier.width(1.dp))
            }
        }
    }

    @Composable
    private fun IosMenuRow(
        title: String,
        subtitle: String? = null,
        iconRes: Int = 0,
        iconBg: Color = Color.Gray,
        badge: String? = null,
        onClick: () -> Unit,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable { onClick() }
                .padding(horizontal = 4.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RowIcon(iconRes, iconBg)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = PortalColors.Text,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = subtitle,
                        color = PortalColors.TextMuted,
                        fontSize = 13.sp,
                        lineHeight = 17.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (!badge.isNullOrEmpty()) {
                Text(
                    text = badge,
                    color = PortalColors.TextMuted,
                    fontSize = 13.5.sp,
                    modifier = Modifier.padding(end = 6.dp)
                )
            }
            Text(
                text = "›",
                color = Color(0xFF636366),
                fontSize = 20.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }

    @Composable
    private fun IosGroupHeader(title: String) {
        Text(
            text = title.uppercase(Locale.getDefault()),
            color = PortalColors.TextMuted,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.8.sp,
            modifier = Modifier.padding(start = 12.dp, top = 20.dp, bottom = 4.dp)
        )
    }

    @Composable
    private fun PhotoFillBlurSubView() {
        var blurVal by rememberPrefInt(ConfigReceiver.KEY_BLUR_RADIUS, ConfigReceiver.DEFAULT_BLUR_RADIUS)
        var sliderVal by remember(blurVal) {
            mutableStateOf(blurVal.toFloat())
        }
        Card("Fill Blur Radius") {
            Body("Adjusts Gaussian blur intensity for the ambient background when portrait or non-matching aspect ratio photos are displayed.")
            Spacer(Modifier.height(16.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(140.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF1C1C1E))
                    .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.radialGradient(
                                colors = listOf(
                                    Color(0xFF5856D6).copy(alpha = (sliderVal / 10f).coerceIn(0.2f, 0.8f)),
                                    Color(0xFF007AFF).copy(alpha = 0.15f),
                                    Color.Transparent
                                )
                            )
                        )
                )
                Box(
                    modifier = Modifier
                        .width(90.dp)
                        .height(120.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF2C2C2E))
                        .border(1.5.dp, Color.White.copy(alpha = 0.6f), RoundedCornerShape(8.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Text("Photo", color = Color.White.copy(alpha = 0.8f), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Blur Radius Level:", color = PortalColors.Text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    "Radius ${sliderVal.toInt()}" + when (sliderVal.toInt()) {
                        1 -> " (Subtle)"
                        3 -> " (Default)"
                        8 -> " (Dreamy Soft)"
                        else -> ""
                    },
                    color = PortalColors.Blue,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(Modifier.height(8.dp))
            Slider(
                value = sliderVal,
                onValueChange = { sliderVal = it },
                valueRange = 1f..8f,
                steps = 6,
                onValueChangeFinished = {
                    val finalVal = sliderVal.toInt().coerceIn(1, 8)
                    blurVal = finalVal
                    prefs.edit().putInt(ConfigReceiver.KEY_BLUR_RADIUS, finalVal).apply()
                },
                colors = SliderDefaults.colors(
                    thumbColor = PortalColors.Blue,
                    activeTrackColor = PortalColors.Blue,
                    inactiveTrackColor = PortalColors.Text.copy(alpha = 0.18f),
                ),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("1 (Subtle)", color = PortalColors.TextMuted, fontSize = 12.sp)
                Text("3 (Default)", color = PortalColors.Blue, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Text("8 (Dreamy Soft)", color = PortalColors.TextMuted, fontSize = 12.sp)
            }
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                SecondaryBtn("Reset to Default (3)") {
                    sliderVal = 3f
                    blurVal = 3
                    prefs.edit().putInt(ConfigReceiver.KEY_BLUR_RADIUS, 3).apply()
                }
            }
        }
    }

    @Composable
    private fun PhotoShowcaseSubView() {
        val currentMode = prefs.getString(ConfigReceiver.KEY_SHOWCASE_MODE, ConfigReceiver.DEFAULT_SHOWCASE_MODE) ?: ConfigReceiver.DEFAULT_SHOWCASE_MODE
        val currentDate = prefs.getString(ConfigReceiver.KEY_SHOWCASE_DATE, "") ?: ""
        val currentLoc = prefs.getString(ConfigReceiver.KEY_SHOWCASE_LOCATION, "") ?: ""

        var selectedMode by remember { mutableStateOf(currentMode) }
        var dateText by remember { mutableStateOf(currentDate) }
        var locText by remember { mutableStateOf(currentLoc) }

        Card("Focus Slideshow Content") {
            Body("Focus the slideshow on specific dates, trips, or locations:")
            Spacer(Modifier.height(14.dp))

            val modes = listOf(
                "all" to ("All Album Photos" to "Display all photos from selected albums in normal rotation"),
                "recent_trip" to ("Recent Trip / Event (Auto-Cluster)" to "Highlight auto-clustered recent trips and events"),
                "recently_added" to ("Recently Added to Album" to "Photos most recently uploaded to albums, regardless of date taken"),
                "last_7_days" to ("Photos from Last 7 Days" to "Showing photos taken within the last 7 days"),
                "last_30_days" to ("Photos from Last 30 Days" to "Showing photos taken within the last 30 days"),
                "date_range" to ("Specific Date or Anniversary" to "Showcase photos captured on an exact date across years"),
                "location" to ("Location / Tag Search" to "Filter photos matching a specific city or keyword"),
            )

            modes.forEachIndexed { i, (modeId, info) ->
                if (i > 0) Divider()
                val isSelected = selectedMode == modeId
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable {
                            selectedMode = modeId
                            prefs.edit()
                                .putString(ConfigReceiver.KEY_SHOWCASE_MODE, modeId)
                                .putString(ConfigReceiver.KEY_SHOWCASE_DATE, dateText.trim())
                                .putString(ConfigReceiver.KEY_SHOWCASE_LOCATION, locText.trim())
                                .apply()
                        }
                        .padding(horizontal = 8.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            info.first,
                            color = if (isSelected) PortalColors.Blue else PortalColors.Text,
                            fontSize = 16.sp,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(info.second, color = PortalColors.TextMuted, fontSize = 12.sp)
                    }
                    if (isSelected) {
                        Text("✓", color = PortalColors.Blue, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            if (selectedMode == "date_range") {
                Spacer(Modifier.height(16.dp))
                Divider()
                Spacer(Modifier.height(16.dp))
                Text("Target Date (YYYY-MM-DD or MM-DD):", color = PortalColors.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                androidx.compose.material3.OutlinedTextField(
                    value = dateText,
                    onValueChange = {
                        dateText = it
                        prefs.edit().putString(ConfigReceiver.KEY_SHOWCASE_DATE, it.trim()).apply()
                    },
                    placeholder = { Text("e.g. 2024-06-14 or 07-04", color = Color.Gray, fontSize = 14.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val todayCal = java.util.Calendar.getInstance()
                    val todayStr = String.format(Locale.US, "%04d-%02d-%02d", todayCal.get(java.util.Calendar.YEAR), todayCal.get(java.util.Calendar.MONTH) + 1, todayCal.get(java.util.Calendar.DAY_OF_MONTH))
                    val oneYearAgoStr = String.format(Locale.US, "%04d-%02d-%02d", todayCal.get(java.util.Calendar.YEAR) - 1, todayCal.get(java.util.Calendar.MONTH) + 1, todayCal.get(java.util.Calendar.DAY_OF_MONTH))
                    val fiveYearsAgoStr = String.format(Locale.US, "%04d-%02d-%02d", todayCal.get(java.util.Calendar.YEAR) - 5, todayCal.get(java.util.Calendar.MONTH) + 1, todayCal.get(java.util.Calendar.DAY_OF_MONTH))

                    listOf("Today" to todayStr, "1 Year Ago" to oneYearAgoStr, "5 Years Ago" to fiveYearsAgoStr).forEach { (lbl, dateVal) ->
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0x220A84FF))
                                .clickable {
                                    dateText = dateVal
                                    prefs.edit().putString(ConfigReceiver.KEY_SHOWCASE_DATE, dateVal).apply()
                                }
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Text(lbl, color = PortalColors.Blue, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            if (selectedMode == "location") {
                Spacer(Modifier.height(16.dp))
                Divider()
                Spacer(Modifier.height(16.dp))
                Text("Location / Keyword Search:", color = PortalColors.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                androidx.compose.material3.OutlinedTextField(
                    value = locText,
                    onValueChange = {
                        locText = it
                        prefs.edit().putString(ConfigReceiver.KEY_SHOWCASE_LOCATION, it.trim()).apply()
                    },
                    placeholder = { Text("e.g. Hawaii, Paris, Beach", color = Color.Gray, fontSize = 14.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }

    @Composable
    private fun SettingsScreen(fontScaleState: MutableState<Float>) {
        val ctx = LocalContext.current
        var showNightClockDialog by remember { mutableStateOf(false) }
        var showAdbDialog by remember { mutableStateOf(false) }
        var showUninstallConfirmDialog by remember { mutableStateOf(false) }
        var showMqttConfigDialog by remember { mutableStateOf(false) }
        var showHaUrlDialog by remember { mutableStateOf(false) }
        var showShowcaseDialog by remember { mutableStateOf(false) }
        var refreshingAlbums by remember { mutableStateOf(false) }
        var albumRefreshStatus by remember { mutableStateOf("") }
        var checkingUpdate by remember { mutableStateOf(false) }
        var downloadingUpdate by remember { mutableStateOf(false) }
        var installingUpdate by remember { mutableStateOf(false) }
        var downloadProgressPct by remember { mutableStateOf(0) }
        var updateStatus by remember { mutableStateOf("") }
        var pendingUpdate by remember { mutableStateOf<UpdateChecker.UpdateManifest?>(null) }
        val installedVersion = remember(resumeTick.intValue) {
            UpdateChecker.currentVersionName(ctx) +
                " (${UpdateChecker.currentVersionCode(ctx)})"
        }
        
        // Observe fine-grained preference states
        val albumsState = rememberPrefAlbums()
        val albums = albumsState.value
        val hasAlbum = albums.isNotEmpty()
        
        val autoCheckUpdatesState = rememberPrefBoolean(
            ConfigReceiver.KEY_UPDATE_AUTO_CHECK,
            ConfigReceiver.DEFAULT_UPDATE_AUTO_CHECK,
        )
        val autoCheckUpdates = autoCheckUpdatesState.value

        var isScreensaverActive by remember { mutableStateOf(isOurScreensaver()) }
        LaunchedEffect(resumeTick.intValue) {
            isScreensaverActive = isOurScreensaver()
            // If user returned to Settings after an update attempt, check if new version took effect
            pendingUpdate?.let { manifest ->
                if (UpdateChecker.currentVersionCode(this@SettingsActivity) >= manifest.versionCode) {
                    pendingUpdate = null
                    updateStatus = "Successfully updated to ${manifest.versionName}!"
                }
            }
            installingUpdate = false
        }

        LaunchedEffect(resumeTick.intValue, autoCheckUpdates) {
            if (!autoCheckUpdates || checkingUpdate || downloadingUpdate || installingUpdate) {
                return@LaunchedEffect
            }
            val last = prefs.getLong(ConfigReceiver.KEY_LAST_UPDATE_CHECK_MS, 0L)
            if (System.currentTimeMillis() - last < UPDATE_CHECK_INTERVAL_MS) {
                return@LaunchedEffect
            }
            checkingUpdate = true
            checkForUpdates { manifest, status ->
                checkingUpdate = false
                prefs.edit()
                    .putLong(ConfigReceiver.KEY_LAST_UPDATE_CHECK_MS, System.currentTimeMillis())
                    .apply()
                if (manifest != null) {
                    pendingUpdate = manifest
                    updateStatus = status
                }
            }
        }

        var showFamilyChannelDialog by remember { mutableStateOf(false) }
        val customMessageState = rememberPrefString(ConfigReceiver.KEY_CUSTOM_MESSAGE, ConfigReceiver.DEFAULT_CUSTOM_MESSAGE)

        // Card groups balanced for Meta Portal wide landscape screen:
        // Left Column: Live Preview -> Screensaver Status & Protected Mode -> Albums -> Custom Announcement
        val navStack = remember {
            mutableStateListOf<SettingsSection>().apply {
                val secStr = (ctx as? ComponentActivity)?.intent?.getStringExtra("section")
                if (secStr != null) {
                    try {
                        add(SettingsSection.valueOf(secStr.uppercase()))
                    } catch (_: Exception) {}
                }
            }
        }
        val currentSection = navStack.lastOrNull() ?: SettingsSection.ROOT

        BackHandler(enabled = navStack.isNotEmpty()) {
            navStack.removeAt(navStack.size - 1)
        }

        val navigateTo: (SettingsSection) -> Unit = { section ->
            navStack.add(section)
        }

        val navigateBack: () -> Unit = {
            if (navStack.isNotEmpty()) {
                navStack.removeAt(navStack.size - 1)
            }
        }

        val cardScreensaverStatus: @Composable () -> Unit = {
            Card("Screensaver status & Protected Mode") {
                val active = isScreensaverActive
                val protectedMode = Screensaver.canWrite(ctx)
                Body(
                    when {
                        active && protectedMode ->
                            "✓ Frame is locked as your screensaver and protected against overrides."
                        active ->
                            "✓ Frame is set as your screensaver. Other apps can still override it."
                        else ->
                            "Tap below so your photos show when the Portal is idle."
                    },
                )
                Spacer(Modifier.height(12.dp))
                PrimaryBtn("▶ Start screensaver now") { startScreensaverNow() }
                Spacer(Modifier.height(10.dp))
                if (active) {
                    SecondaryBtn("Re-assert screensaver lock") {
                        enableScreensaver()
                        isScreensaverActive = isOurScreensaver()
                    }
                    Spacer(Modifier.height(10.dp))
                    SecondaryBtn("Change screensaver in system settings") { openScreensaver() }
                } else {
                    PrimaryBtn("Use as screensaver") {
                        enableScreensaver()
                        isScreensaverActive = isOurScreensaver()
                    }
                }

                if (!protectedMode) {
                    Spacer(Modifier.height(16.dp))
                    Divider()
                    Spacer(Modifier.height(16.dp))
                    Text(
                        "🔒 Protected Mode Inactive",
                        color = PortalColors.Text,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Other apps can override your screensaver choice. Grant Frame secure settings permission via ADB to enable Protected Mode.",
                        color = PortalColors.Text.copy(alpha = 0.6f),
                        fontSize = 13.sp
                    )
                    Spacer(Modifier.height(12.dp))
                    SecondaryBtn("How to enable Protected Mode") {
                        showAdbDialog = true
                    }
                } else {
                    Spacer(Modifier.height(16.dp))
                    Text(
                        "✓ Protected Mode Active (Immortal)",
                        color = PortalColors.Blue,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        val cardPhotoAlbums: @Composable () -> Unit = {
            Card(if (hasAlbum) "Photo albums" else "No albums yet") {
                if (hasAlbum) {
                    if (albumRefreshStatus.isNotEmpty()) {
                        Body(albumRefreshStatus)
                        Spacer(Modifier.height(12.dp))
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            SecondaryBtn(
                                if (refreshingAlbums) "Refreshing…" else "Refresh albums",
                                enabled = !refreshingAlbums,
                            ) {
                                refreshingAlbums = true
                                refreshAlbumsNow(
                                    urls = albums,
                                    onStatus = { albumRefreshStatus = it },
                                    onFinished = {
                                        refreshingAlbums = false
                                    },
                                )
                            }
                        }
                        Box(modifier = Modifier.weight(1f)) {
                            SecondaryBtn("🗑 Clear cache") {
                                loader.clearDiskAndMemoryCache()
                                AlbumCache.clearAll(prefs)
                                refreshAlbumsNow(
                                    urls = albums,
                                    onStatus = { albumRefreshStatus = it },
                                    onFinished = {
                                        refreshingAlbums = false
                                    },
                                )
                                Toast.makeText(ctx, "Photo cache cleared. Fetching latest album photos…", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    
                    val albumPlaybackState = rememberPrefString(ConfigReceiver.KEY_ALBUM_PLAYBACK, ConfigReceiver.DEFAULT_ALBUM_PLAYBACK)
                    CycleRow(
                        "Album playback order",
                        albumPlaybackLabel(
                            albumPlaybackState.value ?: ConfigReceiver.DEFAULT_ALBUM_PLAYBACK,
                        ),
                        iconRes = R.drawable.ic_transition,
                        iconBg = Color(0xFF34C759),
                    ) {
                        val next = if (
                            albumPlaybackState.value == "album_priority"
                        ) "shuffled_merge" else "album_priority"
                        prefs.edit().putString(ConfigReceiver.KEY_ALBUM_PLAYBACK, next).apply()
                    }
                    Divider()
                    // One removable row per album; the slideshow plays them all merged.
                    albums.forEachIndexed { i, url ->
                        if (i > 0) Divider()
                        AlbumRow(
                            url = url,
                            index = i,
                            count = albums.size,
                            onMoveUp = { Albums.move(prefs, url, -1) },
                            onMoveDown = { Albums.move(prefs, url, 1) },
                            onRemove = { Albums.remove(prefs, url) },
                        )
                    }
                    Spacer(Modifier.height(14.dp))
                } else {
                    Body("Add a Google Photos or iCloud shared album to show your own photos.")
                    Spacer(Modifier.height(12.dp))
                }
                // One add-album screen — scan a QR or paste a link there.
                PrimaryBtn("＋ Add album with Phone (QR Code)") { gotoPhotos("scan") }
            }
        }

        val cardAnnouncement: @Composable () -> Unit = {
            Card("Custom Announcement Banner") {
                val curMsg = customMessageState.value?.trim() ?: ""
                if (curMsg.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0x22007AFF), RoundedCornerShape(10.dp))
                            .border(1.dp, Color(0x44007AFF), RoundedCornerShape(10.dp))
                            .padding(12.dp)
                    ) {
                        Column {
                            Text("Active Banner:", color = Color(0xFF64D2FF), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(4.dp))
                            Text(curMsg, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                } else {
                    Body("Display a custom floating banner for birthdays, celebrations, or welcome notes.")
                    Spacer(Modifier.height(12.dp))
                }

                PrimaryBtn("📱 Set Announcement with Phone (QR Code)") {
                    gotoPhotos("announcement")
                }
                Spacer(Modifier.height(8.dp))
                val currentChannel = prefs.getString(ConfigReceiver.KEY_ANNOUNCEMENT_CHANNEL, ConfigReceiver.DEFAULT_ANNOUNCEMENT_CHANNEL) ?: ConfigReceiver.DEFAULT_ANNOUNCEMENT_CHANNEL
                SecondaryBtn("👨‍👩‍👧‍👦 Family Network: $currentChannel") {
                    showFamilyChannelDialog = true
                }
                if (curMsg.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    SecondaryBtn("✕ Clear Active Banner") {
                        prefs.edit().remove(ConfigReceiver.KEY_CUSTOM_MESSAGE).apply()
                        customMessageState.value = ""
                        sendBroadcast(Intent(ConfigReceiver.ACTION_CLEAR_MESSAGE))
                        MqttManager.getInstance(ctx).publishAllStates()
                    }
                }
            }
        }

        val cardPortalIdentity: @Composable () -> Unit = {
            Card("Phone Remote & Local Web Dashboard (remote.html)") {
                val displayName = ConfigReceiver.getDeviceDisplayName(ctx)
                val shortId = ConfigReceiver.getDeviceShortId(ctx)
                val localIp = remember { getLocalIpAddress() }
                var showPairQr by remember { mutableStateOf(false) }

                Body("Control this frame wirelessly from any smartphone, tablet, or PC on your home Wi-Fi. Scan the QR code or navigate to the local endpoints below to control slideshow playback, push announcements, and install companion APKs.")
                Spacer(Modifier.height(12.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0x18FFFFFF))
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Portal Name",
                            color = PortalColors.TextMuted,
                            fontSize = 12.sp,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            text = displayName,
                            color = PortalColors.Text,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0x220A84FF))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = "ID: $shortId",
                            color = Color(0xFF0A84FF),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0x18FFFFFF))
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Wi-Fi LAN IP & Port",
                            color = PortalColors.TextMuted,
                            fontSize = 12.sp,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            text = if (localIp != null) "$localIp:8080" else "Wi-Fi not connected",
                            color = if (localIp != null) Color(0xFF30D158) else Color(0xFFFF453A),
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Button(
                        onClick = {
                            if (localIp != null) {
                                try { AlbumServer.startServer(ctx, 8080) } catch (_: Exception) {}
                            }
                            showPairQr = !showPairQr
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (showPairQr) Color(0x33FF9500) else Color(0x220A84FF)
                        ),
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = if (showPairQr) "✕ Close QR" else "📱 Pair Phone",
                            color = if (showPairQr) Color(0xFFFF9500) else Color(0xFF0A84FF),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                if (showPairQr) {
                    Spacer(Modifier.height(12.dp))
                    val currentChannel = prefs.getString(ConfigReceiver.KEY_ANNOUNCEMENT_CHANNEL, ConfigReceiver.DEFAULT_ANNOUNCEMENT_CHANNEL) ?: ConfigReceiver.DEFAULT_ANNOUNCEMENT_CHANNEL
                    val aesKey = CryptoUtils.deriveAesKey(currentChannel)
                    val encodedName = java.net.URLEncoder.encode(displayName, "UTF-8")
                    val hostParam = if (localIp != null) "&host=${localIp}:8080" else ""
                    val pairUrl = "https://raw.githack.com/Tech33/Portal-Frame/main/remote.html?channel=$currentChannel&key=$aesKey&id=$shortId&name=$encodedName$hostParam&v=1.6.28"
                    val qrBmp = remember(pairUrl) { generateQrBitmap(pairUrl, 360) }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.White)
                            .padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        if (qrBmp != null) {
                            Image(
                                bitmap = qrBmp.asImageBitmap(),
                                contentDescription = "Pairing QR Code",
                                modifier = Modifier.size(200.dp)
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "Scan with phone camera to pair instantly!",
                            color = Color.Black,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "Auto-configures wireless APK upload, Spotify, and Snapcast install.",
                            color = Color(0xFF636366),
                            fontSize = 11.sp
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0x10FFFFFF))
                        .padding(12.dp)
                ) {
                    Text(
                        text = "🌐 Direct Browser Endpoints (Same Wi-Fi)",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "• Web Remote & Fleet: http://${localIp ?: "<Portal-IP>"}:8080/remote (or remote.html)\n• 1-Click APK Installer: http://${localIp ?: "<Portal-IP>"}:8080/upload\n• Live Slideshow Stream: http://${localIp ?: "<Portal-IP>"}:8080/",
                        color = PortalColors.TextMuted,
                        fontSize = 12.sp,
                        lineHeight = 18.sp
                    )
                }

                Spacer(Modifier.height(8.dp))
                Body("Portal name is non-editable here. To change the name, send a rename broadcast (#rename:<id>:<name>) or use the Fleet tab on the Web interface.")
            }
        }

        val cardSoftwareUpdate: @Composable () -> Unit = {
            Card("Software update & system") {
                Body("Installed: $installedVersion")
                Spacer(Modifier.height(8.dp))
                Body(
                    "Frame checks GitHub for signed updates. You can download and install directly with one tap.",
                )
                if (updateStatus.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Body(updateStatus)
                }
                pendingUpdate?.releaseNotes?.let { notes ->
                    Spacer(Modifier.height(8.dp))
                    Body(notes)
                }
                Spacer(Modifier.height(12.dp))
                SecondaryBtn(
                    if (checkingUpdate) "Checking…" else "Check for updates",
                    enabled = !checkingUpdate && !downloadingUpdate && !installingUpdate,
                ) {
                    checkingUpdate = true
                    updateStatus = ""
                    checkForUpdates { manifest, status ->
                        checkingUpdate = false
                        pendingUpdate = manifest
                        updateStatus = status
                        prefs.edit()
                            .putLong(ConfigReceiver.KEY_LAST_UPDATE_CHECK_MS, System.currentTimeMillis())
                            .apply()
                    }
                }
                pendingUpdate?.let { manifest ->
                    val isApkReady = remember(downloadingUpdate, pendingUpdate, updateStatus) {
                        UpdateInstaller.isCachedAndValid(this@SettingsActivity, manifest) != null
                    }
                    Spacer(Modifier.height(10.dp))
                    PrimaryBtn(
                        when {
                            installingUpdate -> "Installing update… Please wait"
                            downloadingUpdate -> if (downloadProgressPct > 0) "Downloading… $downloadProgressPct%" else "Downloading…"
                            isApkReady -> "Install ${manifest.versionName} Now"
                            else -> "Download & Install ${manifest.versionName}"
                        },
                        enabled = !downloadingUpdate && !installingUpdate,
                    ) {
                        if (isApkReady) {
                            installingUpdate = true
                        } else {
                            downloadingUpdate = true
                        }
                        downloadAndInstallUpdate(
                            manifest = manifest,
                            onProgress = { pct, _, _ -> downloadProgressPct = pct },
                            onStatus = { updateStatus = it },
                            onFinished = { success ->
                                downloadingUpdate = false
                                if (!success) {
                                    installingUpdate = false
                                }
                            },
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                ToggleRow(
                    "Check automatically",
                    ConfigReceiver.KEY_UPDATE_AUTO_CHECK,
                    ConfigReceiver.DEFAULT_UPDATE_AUTO_CHECK,
                    subtitle = "When you open Settings (at most once every 6 hours).",
                    iconRes = R.drawable.ic_reset,
                    iconBg = Color(0xFF007AFF),
                )
            }
        }

        val cardPlayback: @Composable () -> Unit = {
            Card("Slideshow playback") {
                DurationSliderRow(iconRes = R.drawable.ic_duration, iconBg = Color(0xFF5856D6))
                Divider()
                TransitionSelectorRow(iconRes = R.drawable.ic_transition, iconBg = Color(0xFF34C759))
                Divider()
                ToggleRow("Shuffle photos", ConfigReceiver.KEY_SHUFFLE, false, iconRes = R.drawable.ic_shuffle, iconBg = Color(0xFF007AFF))
                Divider()
                ToggleRow(
                    "Smart photo pairing",
                    ConfigReceiver.KEY_PAIRS,
                    true,
                    subtitle = "Pairs two photos side-by-side to fill the display.",
                    iconRes = R.drawable.ic_pairs,
                    iconBg = Color(0xFFFF9500),
                )
                Divider()
                ToggleRow(
                    "Photo captions & location",
                    ConfigReceiver.KEY_CAPTIONS,
                    true,
                    subtitle = "Shows relative date and location metadata overlay.",
                    iconRes = R.drawable.ic_captions,
                    iconBg = Color(0xFF5AC8FA),
                )
                Divider()
                ToggleRow(
                    "On This Day memories",
                    ConfigReceiver.KEY_ON_THIS_DAY,
                    true,
                    subtitle = "Surfaces anniversary memories taken on today's date.",
                    iconRes = R.drawable.ic_memories,
                    iconBg = Color(0xFF34C759),
                )
            }

            IosGroupHeader("Advanced Framing & Filters")
            Card("") {
                val blurVal = prefs.getInt(ConfigReceiver.KEY_BLUR_RADIUS, ConfigReceiver.DEFAULT_BLUR_RADIUS)
                IosMenuRow(
                    title = "Background Fill Blur",
                    subtitle = "Soft frosted blurred background for letterboxed photos",
                    badge = "Radius $blurVal",
                    iconRes = R.drawable.ic_ambient,
                    iconBg = Color(0xFF5856D6),
                ) {
                    navigateTo(SettingsSection.SUB_BACKGROUND_BLUR)
                }
                Divider()
                val showcaseMode = rememberPrefString(ConfigReceiver.KEY_SHOWCASE_MODE, ConfigReceiver.DEFAULT_SHOWCASE_MODE)
                val showcaseDate = rememberPrefString(ConfigReceiver.KEY_SHOWCASE_DATE, "")
                val showcaseLoc = rememberPrefString(ConfigReceiver.KEY_SHOWCASE_LOCATION, "")
                val modeVal = showcaseMode.value ?: ConfigReceiver.DEFAULT_SHOWCASE_MODE
                val displayLabel = when (modeVal) {
                    "all" -> "All Photos"
                    "recent_trip" -> "Recent Trip"
                    "recently_added" -> "Recently Added"
                    "last_7_days" -> "Last 7 Days"
                    "last_30_days" -> "Last 30 Days"
                    "date_range" -> if (!showcaseDate.value.isNullOrEmpty()) "Date: ${showcaseDate.value}" else "Specific Date"
                    "location" -> if (!showcaseLoc.value.isNullOrEmpty()) "Location: ${showcaseLoc.value}" else "Location / Tag"
                    else -> "All Photos"
                }
                IosMenuRow(
                    title = "Photo Showcase & Filter",
                    subtitle = "Filter by Anniversary, Recent Trip, or Date",
                    badge = displayLabel,
                    iconRes = R.drawable.ic_captions,
                    iconBg = Color(0xFF007AFF),
                ) {
                    navigateTo(SettingsSection.SUB_SHOWCASE)
                }
            }
        }

        val cardDisplayAccessibility: @Composable () -> Unit = {
            Card("Display & accessibility") {
                TextSizeSelectorRow(fontScaleState)
                Divider()
                ToggleRow(
                    "Face-aware framing",
                    ConfigReceiver.KEY_FACE,
                    true,
                    subtitle = "Centers people and faces during slideshow playback.",
                    iconRes = R.drawable.ic_face,
                    iconBg = PortalColors.Orange,
                )
                Divider()
                ToggleRow(
                    "Ambient color glow",
                    ConfigReceiver.KEY_AMBIENT,
                    true,
                    subtitle = "Tints screen edge glow to each photo's mood colors.",
                    iconRes = R.drawable.ic_ambient,
                    iconBg = PortalColors.Red,
                )
            }
        }

        val cardNightMode: @Composable () -> Unit = {
            Card("Night mode (Clock only)") {
                ToggleRow(
                    label = "Only clock in low light",
                    key = ConfigReceiver.KEY_CLOCK_LOW_LIGHT,
                    def = ConfigReceiver.DEFAULT_CLOCK_LOW_LIGHT,
                    iconRes = R.drawable.ic_low_light,
                    iconBg = Color(0xFF1D2E44),
                )
                Divider()
                ToggleRow(
                    label = "Clock on room empty (Presence)",
                    key = ConfigReceiver.KEY_PRESENCE_ENABLED,
                    def = ConfigReceiver.DEFAULT_PRESENCE_ENABLED,
                    subtitle = "Automatically drops to clock when no motion or person is detected in the room, resuming photos when someone enters.",
                    iconRes = R.drawable.ic_motion,
                    iconBg = Color(0xFF34C759),
                )
                Divider()
                ToggleRow(
                    label = "Scheduled full-screen night clock",
                    key = ConfigReceiver.KEY_NIGHT_CLOCK,
                    def = ConfigReceiver.DEFAULT_NIGHT_CLOCK,
                    subtitle = "Show a full-screen clock with AM/PM, an Exit button, and status line instead of photos.",
                    iconRes = R.drawable.ic_night_clock,
                    iconBg = Color(0xFF5856D6),
                    onClickOverride = { checked ->
                        if (checked) {
                            showNightClockDialog = true
                        } else {
                            prefs.edit().putBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, false).apply()
                        }
                    }
                )
                
                val showNightOptions = rememberPrefBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, ConfigReceiver.DEFAULT_NIGHT_CLOCK)
                if (showNightOptions.value) {
                    Spacer(Modifier.height(8.dp))
                    Column(Modifier.padding(start = 32.dp)) {
                        NightClockStyleSelectorRow()
                        Divider()
                        TimeSliderRow(
                            "Starts at",
                            ConfigReceiver.KEY_NIGHT_CLOCK_START_MIN,
                            ConfigReceiver.DEFAULT_NIGHT_CLOCK_START_MIN,
                            iconRes = R.drawable.ic_duration,
                            iconBg = Color(0xFF8E8E93),
                        )
                        Divider()
                        TimeSliderRow(
                            "Ends at",
                            ConfigReceiver.KEY_NIGHT_CLOCK_END_MIN,
                            ConfigReceiver.DEFAULT_NIGHT_CLOCK_END_MIN,
                            iconRes = R.drawable.ic_duration,
                            iconBg = Color(0xFF8E8E93),
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                }
                Divider()
                ToggleRow("Night warmth", ConfigReceiver.KEY_NIGHT, true, iconRes = R.drawable.ic_night_warmth, iconBg = Color(0xFFFF9500))
            }
        }

        val cardClockOverlay: @Composable () -> Unit = {
            Card("Clock & overlay options") {
                ToggleRow(
                    "Clock & weather", ConfigReceiver.KEY_CLOCK, true,
                    subtitle = "Long-press the clock on the screensaver to move or resize it.",
                    iconRes = R.drawable.ic_clock,
                    iconBg = Color(0xFF007AFF),
                )
                Divider()
                
                val clock24hState = rememberPrefBoolean(ConfigReceiver.KEY_CLOCK_24H, ConfigReceiver.DEFAULT_CLOCK_24H)
                CycleRow("Clock format", if (clock24hState.value) "24-hour" else "12-hour", iconRes = R.drawable.ic_clock_format, iconBg = Color(0xFF8E8E93)) {
                    prefs.edit().putBoolean(ConfigReceiver.KEY_CLOCK_24H, !clock24hState.value).apply()
                }
                Divider()
                
                CycleRow(
                    label = "Clock & date positions",
                    value = "Reset",
                    iconRes = R.drawable.ic_reset,
                    iconBg = Color(0xFFFF3B30),
                    subtitle = "💡 Tip: While playing the slideshow, you can long-press the clock or date to drag and pinch-to-zoom. Tap here to reset all overlays.",
                ) {
                    prefs.edit()
                        .putFloat(ConfigReceiver.KEY_CLOCK_DX, ConfigReceiver.DEFAULT_CLOCK_DX)
                        .putFloat(ConfigReceiver.KEY_CLOCK_DY, ConfigReceiver.DEFAULT_CLOCK_DY)
                        .putFloat(ConfigReceiver.KEY_CLOCK_SCALE, ConfigReceiver.DEFAULT_CLOCK_SCALE)
                        .putFloat(ConfigReceiver.KEY_DATE_DX, ConfigReceiver.DEFAULT_DATE_DX)
                        .putFloat(ConfigReceiver.KEY_DATE_DY, ConfigReceiver.DEFAULT_DATE_DY)
                        .putFloat(ConfigReceiver.KEY_DATE_SCALE, ConfigReceiver.DEFAULT_DATE_SCALE)
                        .putFloat(ConfigReceiver.KEY_CLOCK_ONLY_DX, ConfigReceiver.DEFAULT_CLOCK_ONLY_DX)
                        .putFloat(ConfigReceiver.KEY_CLOCK_ONLY_DY, ConfigReceiver.DEFAULT_CLOCK_ONLY_DY)
                        .putFloat(ConfigReceiver.KEY_CLOCK_ONLY_SCALE, ConfigReceiver.DEFAULT_CLOCK_ONLY_SCALE)
                        .apply()
                }
                Divider()
                
                ToggleRow(
                    "Show battery status & level", ConfigReceiver.KEY_BATTERY, ConfigReceiver.DEFAULT_BATTERY,
                    subtitle = "Shows dynamic battery pill icon, level %, and charging indicator on Portal Go status line.",
                    iconRes = R.drawable.ic_battery,
                    iconBg = Color(0xFF34C759),
                )
                Divider()
                
                val tempFahrenheitState = rememberPrefBoolean(ConfigReceiver.KEY_WEATHER_FAHRENHEIT, ConfigReceiver.DEFAULT_WEATHER_FAHRENHEIT)
                CycleRow(
                    "Temperature unit",
                    if (tempFahrenheitState.value) "Fahrenheit" else "Celsius",
                    iconRes = R.drawable.ic_temperature,
                    iconBg = Color(0xFF5856D6)
                ) {
                    prefs.edit().putBoolean(ConfigReceiver.KEY_WEATHER_FAHRENHEIT, !tempFahrenheitState.value).apply()
                }
            }
        }

        val cardHourlyChime: @Composable () -> Unit = {
            Card("Hourly chime") {
                ToggleRow(
                    label = "Hourly chime",
                    key = ConfigReceiver.KEY_CHIME,
                    def = ConfigReceiver.DEFAULT_CHIME,
                    subtitle = "Plays a soothing tone on the hour.",
                    iconRes = R.drawable.ic_clock_format,
                    iconBg = Color(0xFFFF9500),
                )

                val showChimeOptions = rememberPrefBoolean(ConfigReceiver.KEY_CHIME, ConfigReceiver.DEFAULT_CHIME)
                if (showChimeOptions.value) {
                    Divider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RowIcon(R.drawable.ic_ambient, Color(0xFF5856D6))
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(
                                "Chime sound",
                                color = PortalColors.Text,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "Classic Soothing Bell (880Hz)",
                                color = PortalColors.TextMuted,
                                fontSize = 13.sp,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0x22007AFF))
                                .border(1.dp, Color(0x44007AFF), RoundedCornerShape(10.dp))
                                .clickable { SlideshowController.synthesizeAndPlayChime() }
                                .padding(horizontal = 14.dp, vertical = 9.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                "▶️ Test",
                                color = PortalColors.Blue,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                    Divider()
                    TimeSliderRow(
                        "Starts at",
                        ConfigReceiver.KEY_CHIME_START_MIN,
                        ConfigReceiver.DEFAULT_CHIME_START_MIN,
                        iconRes = R.drawable.ic_duration,
                        iconBg = Color(0xFF8E8E93),
                    )
                    Divider()
                    TimeSliderRow(
                        "Ends at",
                        ConfigReceiver.KEY_CHIME_END_MIN,
                        ConfigReceiver.DEFAULT_CHIME_END_MIN,
                        iconRes = R.drawable.ic_duration,
                        iconBg = Color(0xFF8E8E93),
                    )
                }
            }
        }

        val cardMediaAudio: @Composable () -> Unit = {
            Card("Media & Audio Streaming") {
                Body(
                    "Stream music from Music Assistant (Snapcast), Spotify Connect, AirPlay, or Sonos. Frame automatically displays the floating Now Playing mini-player over your photo slideshow.",
                )
                Spacer(Modifier.height(10.dp))
                Divider()
                Spacer(Modifier.height(10.dp))

                var isListenerGranted by remember {
                    mutableStateOf(ScreenControl.isNotificationListenerEnabled(ctx) || MediaMonitor.isListenerConnected)
                }
                ToggleRow(
                    label = "Now Playing Screen Widget",
                    key = ConfigReceiver.KEY_NOW_PLAYING_ENABLED,
                    def = ConfigReceiver.DEFAULT_NOW_PLAYING_ENABLED,
                    subtitle = "Floating album art, title, and playback controls (⏮ ⏯ ⏭) when music is playing (Snapcast/Music Assistant, Spotify, Sonos, AirPlay).",
                    iconRes = R.drawable.ic_music,
                    iconBg = Color(0xFF34C759),
                )
                val nowPlayingEnabled = rememberPrefBoolean(ConfigReceiver.KEY_NOW_PLAYING_ENABLED, ConfigReceiver.DEFAULT_NOW_PLAYING_ENABLED)
                if (nowPlayingEnabled.value) {
                    Divider()
                    val widgetScaleState = rememberPrefFloat(ConfigReceiver.KEY_MEDIA_WIDGET_SCALE, ConfigReceiver.DEFAULT_MEDIA_WIDGET_SCALE)
                    val sizeLabel = when {
                        widgetScaleState.value >= 1.45f -> "Extra Large (1.5x)"
                        widgetScaleState.value >= 1.20f -> "Large (1.25x)"
                        else -> "Default (1.0x)"
                    }
                    CycleRow(
                        label = "Widget Size",
                        value = sizeLabel,
                        subtitle = "Choose a preset size or pinch with 2 fingers directly on the widget to custom resize.",
                        iconRes = R.drawable.ic_ambient,
                        iconBg = Color(0xFF007AFF),
                    ) {
                        val next = when {
                            widgetScaleState.value < 1.20f -> 1.25f
                            widgetScaleState.value < 1.45f -> 1.50f
                            else -> 1.0f
                        }
                        prefs.edit().putFloat(ConfigReceiver.KEY_MEDIA_WIDGET_SCALE, next).apply()
                    }
                    Divider()
                    OpacitySliderRow(
                        iconRes = R.drawable.ic_ambient,
                        iconBg = Color(0xFF007AFF),
                    )
                    Divider()
                    BlurSliderRow(
                        iconRes = R.drawable.ic_ambient,
                        iconBg = Color(0xFF5856D6),
                    )
                    Divider()
                    val idleTimeoutState = rememberPrefLong(ConfigReceiver.KEY_MEDIA_WIDGET_IDLE_TIMEOUT, ConfigReceiver.DEFAULT_MEDIA_WIDGET_IDLE_TIMEOUT)
                    val timeoutLabel = when (idleTimeoutState.value) {
                        15_000L -> "15 Seconds (Default)"
                        30_000L -> "30 Seconds"
                        60_000L -> "1 Minute"
                        300_000L -> "5 Minutes"
                        -1L -> "Never (Always On)"
                        else -> "15 Seconds"
                    }
                    CycleRow(
                        label = "Idle Inactivity Timeout",
                        value = timeoutLabel,
                        subtitle = "Auto-fades idle widget after inactivity and stops background Spotify playback to save battery on Portal Go.",
                        iconRes = R.drawable.ic_clock,
                        iconBg = Color(0xFFFF9500),
                    ) {
                        val next = when (idleTimeoutState.value) {
                            15_000L -> 30_000L
                            30_000L -> 60_000L
                            60_000L -> 300_000L
                            300_000L -> -1L
                            else -> 15_000L
                        }
                        prefs.edit().putLong(ConfigReceiver.KEY_MEDIA_WIDGET_IDLE_TIMEOUT, next).apply()
                    }
                    Divider()
                    ToggleRow(
                        label = "Show Audio Visualizer",
                        key = ConfigReceiver.KEY_MEDIA_WIDGET_SHOW_VISUALIZER,
                        def = ConfigReceiver.DEFAULT_MEDIA_WIDGET_SHOW_VISUALIZER,
                        subtitle = "Display animated smooth equalizer bars when music is playing.",
                        iconRes = R.drawable.ic_ambient,
                        iconBg = Color(0xFF34C759)
                    )
                }
                val isSpotifyInstalled = CompanionAppInstaller.isSpotifyInstalled(ctx)
                var isSnapcastInstalled by remember { mutableStateOf(CompanionAppInstaller.isSnapcastInstalled(ctx)) }
                if (isSpotifyInstalled) {
                    Spacer(Modifier.height(10.dp))
                    ToggleRow(
                        label = "Spotify Shortcut Button",
                        key = ConfigReceiver.KEY_SPOTIFY_SHORTCUT,
                        def = ConfigReceiver.DEFAULT_SPOTIFY_SHORTCUT,
                        subtitle = "Bottom-right floating shortcut to quickly open Spotify from the photo slideshow.",
                        iconRes = R.drawable.ic_spotify,
                        iconBg = Color(0xFF1DB954),
                    )
                }
                if (isSnapcastInstalled) {
                    Spacer(Modifier.height(10.dp))
                    ToggleRow(
                        label = "Snapcast Shortcut Button",
                        key = ConfigReceiver.KEY_SNAPCAST_SHORTCUT,
                        def = ConfigReceiver.DEFAULT_SNAPCAST_SHORTCUT,
                        subtitle = "Bottom-right floating shortcut to quickly open Snapcast from the photo slideshow.",
                        iconRes = R.drawable.ic_snapcast,
                        iconBg = Color(0xFFFF6B35),
                    )
                    ToggleRow(
                        label = "Auto-Start Snapcast Receiver",
                        key = ConfigReceiver.KEY_SNAPCAST_AUTO_START,
                        def = ConfigReceiver.DEFAULT_SNAPCAST_AUTO_START,
                        subtitle = "Automatically launch Snapclient in the background on boot for Music Assistant playback.",
                        iconRes = R.drawable.ic_music,
                        iconBg = Color(0xFF007AFF),
                    )
                }
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    if (isListenerGranted) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0x3334C759))
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Text(
                                "✓ Media Listener Active",
                                color = Color(0xFF34C759),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0x33FF9500))
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Text(
                                "Media Listener Inactive",
                                color = Color(0xFFFF9500),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        SmallAction("Enable Listener", true) {
                            val success = ScreenControl.enableNotificationListener(ctx)
                            if (success) {
                                isListenerGranted = true
                                Toast.makeText(ctx, "Media listener auto-enabled via Protected Mode!", Toast.LENGTH_SHORT).show()
                            } else {
                                try {
                                    val intent = Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                                    ctx.startActivity(intent)
                                } catch (e: Exception) {
                                    Toast.makeText(ctx, "Grant Protected Mode via ADB to auto-enable media listener", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Divider()
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0x12FFFFFF))
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Spotify Connect",
                                color = PortalColors.Text,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            Spacer(Modifier.width(8.dp))
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (isSpotifyInstalled) Color(0x3334C759) else Color(0x228E8E93))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    if (isSpotifyInstalled) "Installed ✓" else "Official Meta App",
                                    color = if (isSpotifyInstalled) Color(0xFF34C759) else Color(0xFF8E8E93),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Official Meta Portal standalone app. Stream music wirelessly from your phone in the background behind photos.",
                            color = PortalColors.Text.copy(alpha = 0.65f),
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    if (isSpotifyInstalled) {
                        SmallAction("Launch", true) {
                            if (!CompanionAppInstaller.launchSpotify(ctx)) {
                                Toast.makeText(ctx, "Could not launch Spotify", Toast.LENGTH_SHORT).show()
                            }
                        }
                    } else {
                        var installStatus by remember { mutableStateOf("") }
                        Column(horizontalAlignment = Alignment.End) {
                            SmallAction(if (installStatus.isEmpty()) "Install OTA" else "Installing…", installStatus.isEmpty()) {
                                CompanionAppInstaller.installSpotify(ctx) { st ->
                                    installStatus = st
                                    Toast.makeText(ctx, st, Toast.LENGTH_SHORT).show()
                                }
                            }
                            if (installStatus.isNotEmpty()) {
                                Spacer(Modifier.height(4.dp))
                                Text(installStatus, color = Color(0xFF007AFF), fontSize = 10.sp)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                var showSnapcastHostDialog by remember { mutableStateOf(false) }
                var snapcastHostSaved by remember {
                    mutableStateOf(prefs.getString(ConfigReceiver.KEY_SNAPCAST_HOST, ConfigReceiver.DEFAULT_SNAPCAST_HOST) ?: "")
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0x12FFFFFF))
                        .padding(14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "Snapcast (Music Assistant)",
                                    color = PortalColors.Text,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                                Spacer(Modifier.width(8.dp))
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(if (isSnapcastInstalled) Color(0x3334C759) else Color(0x228E8E93))
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                ) {
                                    Text(
                                        if (isSnapcastInstalled) "Installed ✓" else "Default Receiver",
                                        color = if (isSnapcastInstalled) Color(0xFF34C759) else Color(0xFF8E8E93),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "Synced Snapcast audio receiver (Snapdroid) for Home Assistant / Music Assistant playback behind photos. ${if (snapcastHostSaved.isBlank()) "Server: Auto-discover (mDNS)" else "Server: $snapcastHostSaved"}",
                                color = PortalColors.Text.copy(alpha = 0.65f),
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        if (isSnapcastInstalled) {
                            Column(horizontalAlignment = Alignment.End) {
                                SmallAction("Launch", true) {
                                    CompanionAppInstaller.startSnapcastIfEnabled(ctx, force = true)
                                    if (!CompanionAppInstaller.launchSnapcast(ctx)) {
                                        Toast.makeText(ctx, "Could not launch Snapcast", Toast.LENGTH_SHORT).show()
                                    }
                                }
                                Spacer(Modifier.height(6.dp))
                                SmallAction("Server IP", false) {
                                    showSnapcastHostDialog = true
                                }
                            }
                        } else {
                            var installStatus by remember { mutableStateOf("") }
                            Column(horizontalAlignment = Alignment.End) {
                                SmallAction(if (installStatus.isEmpty()) "Install OTA" else "Installing…", installStatus.isEmpty()) {
                                    CompanionAppInstaller.installSnapcast(
                                        context = ctx,
                                        onInstalled = { isSnapcastInstalled = true },
                                    ) { st ->
                                        installStatus = st
                                        Toast.makeText(ctx, st, Toast.LENGTH_SHORT).show()
                                    }
                                }
                                if (installStatus.isNotEmpty()) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(installStatus, color = Color(0xFF007AFF), fontSize = 10.sp)
                                }
                            }
                        }
                    }
                    if (showSnapcastHostDialog) {
                        var draftHost by remember(snapcastHostSaved) { mutableStateOf(snapcastHostSaved) }
                        AlertDialog(
                            onDismissRequest = { showSnapcastHostDialog = false },
                            title = {
                                Text("Music Assistant / Snapserver", color = PortalColors.Text, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                            },
                            text = {
                                Column(Modifier.fillMaxWidth()) {
                                    Text(
                                        "Optional host or IP:port (leave blank for automatic mDNS _snapcast._tcp discovery):",
                                        color = PortalColors.TextMuted,
                                        fontSize = 13.sp,
                                    )
                                    Spacer(Modifier.height(10.dp))
                                    androidx.compose.material3.OutlinedTextField(
                                        value = draftHost,
                                        onValueChange = { draftHost = it },
                                        placeholder = { Text("192.168.1.50:1704", color = Color.Gray, fontSize = 14.sp) },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            },
                            confirmButton = {
                                TextButton(onClick = {
                                    val clean = draftHost.trim()
                                    prefs.edit().putString(ConfigReceiver.KEY_SNAPCAST_HOST, clean).apply()
                                    snapcastHostSaved = clean
                                    showSnapcastHostDialog = false
                                    if (isSnapcastInstalled) {
                                        CompanionAppInstaller.startSnapcastIfEnabled(ctx, force = true)
                                    }
                                }) {
                                    Text("Save & Connect", color = PortalColors.Blue, fontWeight = FontWeight.Bold)
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = { showSnapcastHostDialog = false }) {
                                    Text("Cancel", color = PortalColors.Text.copy(alpha = 0.6f))
                                }
                            },
                            containerColor = PortalColors.Surface,
                            shape = RoundedCornerShape(20.dp),
                        )
                    }
                }
            }
        }

        val cardMediaGestures: @Composable () -> Unit = {
            Card("Floating Capsule Gestures") {
                Body("Supported touch gestures for the floating music capsule on the photo slideshow:")
                Spacer(Modifier.height(10.dp))

                val gestures = listOf(
                    "🤏 Pinch with 2 Fingers" to "Zoom directly on the widget to custom resize smaller or larger.",
                    "👆 Touch & Drag" to "Move the floating capsule anywhere on the screen.",
                    "⏯️ Double-Tap Capsule" to "Instantly pause or mute playback with tactile spring feedback.",
                    "⏭️ Swipe Left / Right" to "Swipe across the capsule to skip to the next or previous track.",
                    "🎵 Tap Album Art / Title" to "Directly opens the active player (Spotify Connect / Snapcast / Sonos / SmartTube).",
                    "⏸️ Tap Play / Pause" to "Direct one-tap toggle for music playback."
                )
                gestures.forEachIndexed { i, (title, desc) ->
                    if (i > 0) Divider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(title, color = PortalColors.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(2.dp))
                            Text(desc, color = PortalColors.Text.copy(alpha = 0.65f), fontSize = 12.sp, lineHeight = 16.sp)
                        }
                    }
                }
            }
        }

        val cardHomeAssistant: @Composable () -> Unit = {
            Card("Home Assistant & MQTT Integration") {
                ToggleRow(
                    label = "Native Home Assistant MQTT",
                    key = ConfigReceiver.KEY_MQTT_ENABLED,
                    def = ConfigReceiver.DEFAULT_MQTT_ENABLED,
                    subtitle = "Auto-discovers Screen Power, Brightness, Volume, Battery, Announcements, and Photo Controls directly into Home Assistant without extra apps.",
                    iconRes = R.drawable.ic_ambient,
                    iconBg = Color(0xFF007AFF),
                    onClickOverride = { enabled ->
                        prefs.edit().putBoolean(ConfigReceiver.KEY_MQTT_ENABLED, enabled).apply()
                        if (enabled) {
                            MqttManager.getInstance(ctx).start()
                        } else {
                            MqttManager.getInstance(ctx).stop()
                        }
                    }
                )

                val mqttEnabledState = rememberPrefBoolean(ConfigReceiver.KEY_MQTT_ENABLED, ConfigReceiver.DEFAULT_MQTT_ENABLED)
                if (mqttEnabledState.value) {
                    Spacer(Modifier.height(12.dp))
                    Column(Modifier.padding(start = 16.dp)) {
                        val host = prefs.getString(ConfigReceiver.KEY_MQTT_HOST, "") ?: ""
                        val port = prefs.getInt(ConfigReceiver.KEY_MQTT_PORT, 1883)
                        val user = prefs.getString(ConfigReceiver.KEY_MQTT_USER, "") ?: ""
                        
                        Body("Broker: ${if (host.isEmpty()) "Not configured" else "$host:$port"}")
                        if (user.isNotEmpty()) Body("User: $user")
                        Body("Topic Prefix: ${MqttManager.getEffectiveTopicPrefix(ctx)}")
                        Spacer(Modifier.height(8.dp))
                        SecondaryBtn("Configure MQTT Connection") {
                            showMqttConfigDialog = true
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Divider()
                }

                Spacer(Modifier.height(12.dp))
                ToggleRow(
                    label = "Embedded Home Assistant Dashboard",
                    key = ConfigReceiver.KEY_HA_EMBEDDED,
                    def = ConfigReceiver.DEFAULT_HA_EMBEDDED,
                    subtitle = "Access your full Home Assistant Lovelace dashboard on demand with an auto-return timer.",
                    iconRes = R.drawable.ic_motion,
                    iconBg = Color(0xFF34C759),
                )

                val haEmbeddedState = rememberPrefBoolean(ConfigReceiver.KEY_HA_EMBEDDED, ConfigReceiver.DEFAULT_HA_EMBEDDED)
                if (haEmbeddedState.value) {
                    Spacer(Modifier.height(12.dp))
                    Column(Modifier.padding(start = 16.dp)) {
                        val haUrl = prefs.getString(ConfigReceiver.KEY_HA_URL, "") ?: ""
                        val timeout = prefs.getInt(ConfigReceiver.KEY_HA_IDLE_TIMEOUT_SEC, ConfigReceiver.DEFAULT_HA_IDLE_TIMEOUT_SEC)

                        Body("Dashboard URL: ${if (haUrl.isEmpty()) "Tap below to set URL" else haUrl}")
                        Spacer(Modifier.height(8.dp))
                        SecondaryBtn("Set Home Assistant URL") {
                            showHaUrlDialog = true
                        }
                        Spacer(Modifier.height(10.dp))
                        val timeoutLabel = when (timeout) {
                            30 -> "30 seconds"
                            60 -> "1 minute"
                            120 -> "2 minutes"
                            300 -> "5 minutes"
                            else -> "$timeout seconds"
                        }
                        CycleRow("Return to photos on idle", timeoutLabel, iconRes = R.drawable.ic_duration, iconBg = Color(0xFF8E8E93)) {
                            val next = when (timeout) {
                                30 -> 60
                                60 -> 120
                                120 -> 300
                                else -> 30
                            }
                            prefs.edit().putInt(ConfigReceiver.KEY_HA_IDLE_TIMEOUT_SEC, next).apply()
                        }
                        Divider()
                        ToggleRow(
                            "Floating Dashboard button",
                            ConfigReceiver.KEY_HA_BUTTON,
                            ConfigReceiver.DEFAULT_HA_BUTTON,
                            subtitle = "Minimal shortcut button on the pause screen to quickly open Home Assistant.",
                            iconRes = R.drawable.ic_ambient,
                            iconBg = Color(0xFF007AFF),
                        )
                    }
                }
            }
        }

        val cardRevertUninstall: @Composable () -> Unit = {
            Card("Revert & Uninstall") {
                Body(
                    "Removes the Frame app and lets you return your Portal to its stock state.",
                )
                Spacer(Modifier.height(12.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0x22FF3B30))
                        .border(1.dp, Color(0x30FF3B30), RoundedCornerShape(14.dp))
                        .clickable { showUninstallConfirmDialog = true },
                    contentAlignment = Alignment.Center
                ) {
                    Text("Uninstall Frame", color = Color(0xFFFF453A), fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
            }
        }

        val rootCards: @Composable () -> Unit = {
            LivePreviewCard()

            IosGroupHeader("Photos & Slideshow")
            Card("") {
                IosMenuRow(
                    title = "Slideshow Playback",
                    subtitle = "Timing, transitions, shuffle & fill blur",
                    iconRes = R.drawable.ic_transition,
                    iconBg = Color(0xFF5856D6),
                ) {
                    navigateTo(SettingsSection.PLAYBACK)
                }
                Divider()
                IosMenuRow(
                    title = "Photo Albums & Sources",
                    subtitle = if (hasAlbum) "${albums.size} active album" + (if (albums.size == 1) "" else "s") + " • Cloud sync" else "Add Google Photos or iCloud",
                    iconRes = R.drawable.ic_pairs,
                    iconBg = Color(0xFF007AFF),
                ) {
                    navigateTo(SettingsSection.PHOTO_ALBUMS)
                }
            }

            IosGroupHeader("Display & Clock")
            Card("") {
                IosMenuRow(
                    title = "Display & Night Mode",
                    subtitle = "Universal text scale, face framing & night clock",
                    iconRes = R.drawable.ic_face,
                    iconBg = Color(0xFFFF9500),
                ) {
                    navigateTo(SettingsSection.DISPLAY_NIGHT)
                }
                Divider()
                IosMenuRow(
                    title = "Clock, Weather & Chime",
                    subtitle = "12h/24h format, chime & battery status",
                    iconRes = R.drawable.ic_clock,
                    iconBg = Color(0xFFFF2D55),
                ) {
                    navigateTo(SettingsSection.CLOCK_CHIME)
                }
            }

            IosGroupHeader("Media & Smart Home")
            Card("") {
                IosMenuRow(
                    title = "Media & Audio Streaming",
                    subtitle = "Now Playing mini-player, Spotify & Sonos",
                    iconRes = R.drawable.ic_music,
                    iconBg = Color(0xFF34C759),
                ) {
                    navigateTo(SettingsSection.MEDIA_STREAMING)
                }
                Divider()
                IosMenuRow(
                    title = "Home Assistant & Web Remote",
                    subtitle = "Lovelace dashboard, MQTT & phone pairing",
                    iconRes = R.drawable.ic_motion,
                    iconBg = Color(0xFF0A84FF),
                ) {
                    navigateTo(SettingsSection.HOME_ASSISTANT)
                }
            }

            IosGroupHeader("System")
            Card("") {
                IosMenuRow(
                    title = "Software Update & System",
                    subtitle = "$installedVersion • Protected Mode",
                    iconRes = R.drawable.ic_reset,
                    iconBg = Color(0xFF8E8E93),
                ) {
                    navigateTo(SettingsSection.SYSTEM_UPDATE)
                }
                Divider()
                IosMenuRow(
                    title = "Revert & Uninstall Frame",
                    subtitle = "Remove Frame and restore stock launcher",
                    iconRes = R.drawable.ic_close,
                    iconBg = Color(0xFFFF3B30),
                ) {
                    navigateTo(SettingsSection.UNINSTALL)
                }
            }
        }

        BoxWithConstraints(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    colors = listOf(
                        Color(0xFF0A0A0C),
                        Color(0xFF121216)
                    )
                )
            ),
            contentAlignment = Alignment.TopCenter,
        ) {
            val scrollState = rememberScrollState()
            LaunchedEffect(currentSection) {
                scrollState.scrollTo(0)
            }

            Column(
                Modifier
                    .widthIn(max = 760.dp)
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(horizontal = 24.dp, vertical = 28.dp),
            ) {
                when (currentSection) {
                    SettingsSection.ROOT -> {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column {
                                Text(
                                    "Settings",
                                    color = PortalColors.Text,
                                    fontSize = 32.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    "Meta Portal Go • Frame Configuration",
                                    color = PortalColors.TextMuted,
                                    fontSize = 13.sp,
                                )
                            }
                            Button(
                                onClick = { startScreensaverNow() },
                                colors = ButtonDefaults.buttonColors(containerColor = PortalColors.Blue),
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
                            ) {
                                Text("▶ Play", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        rootCards()
                    }
                    SettingsSection.PLAYBACK -> {
                        IosTopBar("Slideshow Playback", backText = "Settings", onBack = navigateBack, onDone = { finish() })
                        cardPlayback()
                    }
                    SettingsSection.SUB_BACKGROUND_BLUR -> {
                        IosTopBar("Background Fill Blur", backText = "Playback", onBack = navigateBack, onDone = { finish() })
                        PhotoFillBlurSubView()
                    }
                    SettingsSection.SUB_SHOWCASE -> {
                        IosTopBar("Photo Showcase & Filter", backText = "Playback", onBack = navigateBack, onDone = { finish() })
                        PhotoShowcaseSubView()
                    }
                    SettingsSection.PHOTO_ALBUMS -> {
                        IosTopBar("Photo Albums & Sources", backText = "Settings", onBack = navigateBack, onDone = { finish() })
                        cardPhotoAlbums()
                        cardAnnouncement()
                    }
                    SettingsSection.DISPLAY_NIGHT -> {
                        IosTopBar("Display & Night Mode", backText = "Settings", onBack = navigateBack, onDone = { finish() })
                        cardDisplayAccessibility()
                        cardNightMode()
                    }
                    SettingsSection.CLOCK_CHIME -> {
                        IosTopBar("Clock, Weather & Chime", backText = "Settings", onBack = navigateBack, onDone = { finish() })
                        cardClockOverlay()
                        cardHourlyChime()
                    }
                    SettingsSection.MEDIA_STREAMING -> {
                        IosTopBar("Media & Audio Streaming", backText = "Settings", onBack = navigateBack, onDone = { finish() })
                        cardMediaAudio()
                        cardMediaGestures()
                    }
                    SettingsSection.HOME_ASSISTANT -> {
                        IosTopBar("Home Assistant & Web Remote", backText = "Settings", onBack = navigateBack, onDone = { finish() })
                        cardPortalIdentity()
                        cardHomeAssistant()
                    }
                    SettingsSection.SYSTEM_UPDATE -> {
                        IosTopBar("Software Update & System", backText = "Settings", onBack = navigateBack, onDone = { finish() })
                        cardScreensaverStatus()
                        cardSoftwareUpdate()
                    }
                    SettingsSection.UNINSTALL -> {
                        IosTopBar("Revert & Uninstall Frame", backText = "Settings", onBack = navigateBack, onDone = { finish() })
                        cardRevertUninstall()
                    }
                }
                Spacer(Modifier.height(40.dp))
            }
        }

        if (showNightClockDialog) {
            NightClockConfirmDialog(
                onConfirm = { start, end ->
                    prefs.edit()
                        .putBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, true)
                        .putInt(ConfigReceiver.KEY_NIGHT_CLOCK_START_MIN, start)
                        .putInt(ConfigReceiver.KEY_NIGHT_CLOCK_END_MIN, end)
                        .apply()
                    showNightClockDialog = false
                },
                onDismiss = {
                    showNightClockDialog = false
                }
            )
        }

        if (showAdbDialog) {
            AdbConfirmDialog(
                onDismiss = {
                    showAdbDialog = false
                }
            )
        }

        if (showUninstallConfirmDialog) {
            UninstallConfirmDialog(
                onDismiss = {
                    showUninstallConfirmDialog = false
                }
            )
        }


        if (showFamilyChannelDialog) {
            FamilyChannelDialog(
                onDismiss = {
                    showFamilyChannelDialog = false
                }
            )
        }

        if (showMqttConfigDialog) {
            MqttConfigDialog(
                onDismiss = {
                    showMqttConfigDialog = false
                }
            )
        }

        if (showHaUrlDialog) {
            HaUrlDialog(
                onDismiss = {
                    showHaUrlDialog = false
                }
            )
        }

        if (showShowcaseDialog) {
            ShowcaseDialog(
                onDismiss = { showShowcaseDialog = false }
            )
        }
    }

    @Composable
    private fun ShowcaseDialog(onDismiss: () -> Unit) {
        val currentMode = prefs.getString(ConfigReceiver.KEY_SHOWCASE_MODE, ConfigReceiver.DEFAULT_SHOWCASE_MODE) ?: ConfigReceiver.DEFAULT_SHOWCASE_MODE
        val currentDate = prefs.getString(ConfigReceiver.KEY_SHOWCASE_DATE, "") ?: ""
        val currentLoc = prefs.getString(ConfigReceiver.KEY_SHOWCASE_LOCATION, "") ?: ""

        var selectedMode by remember { mutableStateOf(currentMode) }
        var dateText by remember { mutableStateOf(currentDate) }
        var locText by remember { mutableStateOf(currentLoc) }

        AlertDialog(
            onDismissRequest = onDismiss,
            title = {
                Text("Photo Showcase & Filter", color = PortalColors.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            },
            text = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    Text(
                        "Focus the slideshow on specific dates, trips, or locations:",
                        color = PortalColors.TextMuted,
                        fontSize = 14.sp
                    )
                    Spacer(Modifier.height(14.dp))

                    val modes = listOf(
                        "all" to "All Album Photos",
                        "recent_trip" to "Recent Trip / Event (Auto-Cluster)",
                        "recently_added" to "Recently Added to Album",
                        "last_7_days" to "Photos from Last 7 Days",
                        "last_30_days" to "Photos from Last 30 Days",
                        "date_range" to "Specific Date or Anniversary",
                        "location" to "Location / City Search",
                    )

                    for ((modeId, label) in modes) {
                        val isSelected = selectedMode == modeId
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (isSelected) Color(0x22007AFF) else Color.Transparent)
                                .clickable { selectedMode = modeId }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                if (isSelected) "🔘" else "⚪",
                                fontSize = 16.sp
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                label,
                                color = if (isSelected) PortalColors.Blue else PortalColors.Text,
                                fontSize = 14.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                    }

                    if (selectedMode == "date_range") {
                        Spacer(Modifier.height(10.dp))
                        Text("Target Date (YYYY-MM-DD or MM-DD):", color = PortalColors.TextMuted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(4.dp))
                        androidx.compose.material3.OutlinedTextField(
                            value = dateText,
                            onValueChange = { dateText = it },
                            placeholder = { Text("e.g. 2024-06-14 or 07-04", color = Color.Gray, fontSize = 14.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            val todayCal = java.util.Calendar.getInstance()
                            val todayStr = String.format("%04d-%02d-%02d", todayCal.get(java.util.Calendar.YEAR), todayCal.get(java.util.Calendar.MONTH) + 1, todayCal.get(java.util.Calendar.DAY_OF_MONTH))
                            val oneYearAgoStr = String.format("%04d-%02d-%02d", todayCal.get(java.util.Calendar.YEAR) - 1, todayCal.get(java.util.Calendar.MONTH) + 1, todayCal.get(java.util.Calendar.DAY_OF_MONTH))
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(PortalColors.Field)
                                    .clickable { dateText = todayStr }
                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                            ) {
                                Text("Today", color = PortalColors.Blue, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(PortalColors.Field)
                                    .clickable { dateText = oneYearAgoStr }
                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                            ) {
                                Text("1 Year Ago", color = PortalColors.Blue, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }

                    if (selectedMode == "location") {
                        Spacer(Modifier.height(10.dp))
                        Text("Location / Tag Name:", color = PortalColors.TextMuted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(4.dp))
                        androidx.compose.material3.OutlinedTextField(
                            value = locText,
                            onValueChange = { locText = it },
                            placeholder = { Text("e.g. Hawaii, Paris, Beach", color = Color.Gray, fontSize = 14.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            },
            confirmButton = {
                SmallAction("Apply Filter", true) {
                    prefs.edit()
                        .putString(ConfigReceiver.KEY_SHOWCASE_MODE, selectedMode)
                        .putString(ConfigReceiver.KEY_SHOWCASE_DATE, dateText.trim())
                        .putString(ConfigReceiver.KEY_SHOWCASE_LOCATION, locText.trim())
                        .apply()
                    Toast.makeText(this@SettingsActivity, "Slideshow showcase updated!", Toast.LENGTH_SHORT).show()
                    onDismiss()
                }
            },
            dismissButton = {
                SmallAction("Cancel", true) {
                    onDismiss()
                }
            },
            containerColor = PortalColors.Surface,
            shape = RoundedCornerShape(16.dp),
        )
    }

    @Composable
    private fun UninstallConfirmDialog(
        onDismiss: () -> Unit
    ) {
        val context = LocalContext.current
        AlertDialog(
            onDismissRequest = onDismiss,
            title = {
                Text("Uninstall Frame?", color = PortalColors.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            },
            text = {
                Column {
                    Text(
                        "This will prompt the Android system to uninstall the Frame application.",
                        color = PortalColors.Text.copy(alpha = 0.8f),
                        fontSize = 15.sp,
                        lineHeight = 22.sp
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "⚠️ IMPORTANT WARNING:\nIf you disabled the default Facebook Aloha launcher to replace your home screen, you must run the 'restore' script on your computer first, or re-enable it via ADB to prevent the device from booting to a blank screen.",
                        color = Color(0xFFFF453A),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        lineHeight = 18.sp
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDismiss()
                        Log.i(TAG, "Uninstall triggered by user")
                        // 1. Release screensaver locks
                        try {
                            Settings.Secure.putString(context.contentResolver, "screensaver_components", null)
                            Settings.Secure.putInt(context.contentResolver, "screensaver_enabled", 0)
                            Log.i(TAG, "Screensaver unhooked")
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed unhooking screensaver: ${e.message}")
                        }

                        // 2. Try to restore the Aloha launcher via root and shell
                        try {
                            Runtime.getRuntime().exec(arrayOf("su", "-c", "pm enable com.facebook.aloha.launcher"))
                        } catch (_: Exception) {}
                        try {
                            Runtime.getRuntime().exec(arrayOf("pm", "enable", "com.facebook.aloha.launcher"))
                        } catch (_: Exception) {}

                        // 3. Try root silent uninstall if available
                        try {
                            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "pm uninstall com.portalhacks.frame"))
                            if (p.waitFor() == 0) {
                                Log.i(TAG, "Root silent uninstall succeeded")
                                this@SettingsActivity.finishAffinity()
                                return@TextButton
                            }
                        } catch (_: Exception) {}

                        // 4. Arm accessibility service for zero-touch auto-uninstall click
                        try {
                            PortalAccessibilityService.armAutoUninstall()
                            Log.i(TAG, "Armed auto-uninstall accessibility")
                        } catch (e: Exception) {
                            Log.w(TAG, "Could not arm auto-uninstall: ${e.message}")
                        }

                        // 5. Launch uninstallation intent with multiple fallbacks
                        val appContext = context.applicationContext
                        var launched = false

                        // Primary: Explicit PackageInstaller UninstallerActivity with ACTION_UNINSTALL_PACKAGE
                        try {
                            val intent = Intent(Intent.ACTION_UNINSTALL_PACKAGE).apply {
                                component = ComponentName("com.android.packageinstaller", "com.android.packageinstaller.UninstallerActivity")
                                data = Uri.parse("package:" + appContext.packageName)
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            appContext.startActivity(intent)
                            launched = true
                            Log.i(TAG, "Launched explicit PackageInstaller UninstallerActivity")
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed explicit UninstallerActivity: ${e.message}")
                        }

                        // Fallback 1: Explicit PackageInstaller with ACTION_DELETE
                        if (!launched) {
                            try {
                                val intent = Intent(Intent.ACTION_DELETE, Uri.parse("package:" + appContext.packageName)).apply {
                                    component = ComponentName("com.android.packageinstaller", "com.android.packageinstaller.UninstallerActivity")
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                appContext.startActivity(intent)
                                launched = true
                                Log.i(TAG, "Launched explicit UninstallerActivity with ACTION_DELETE")
                            } catch (e: Exception) {
                                Log.w(TAG, "Failed explicit UninstallerActivity ACTION_DELETE: ${e.message}")
                            }
                        }

                        // Fallback 2: Canonical ACTION_DELETE
                        if (!launched) {
                            try {
                                val intent = Intent(Intent.ACTION_DELETE, Uri.parse("package:" + appContext.packageName)).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                appContext.startActivity(intent)
                                launched = true
                                Log.i(TAG, "Launched ACTION_DELETE uninstaller")
                            } catch (e: Exception) {
                                Log.w(TAG, "Failed ACTION_DELETE: ${e.message}")
                            }
                        }

                        // Fallback 3: Application Details Settings
                        if (!launched) {
                            try {
                                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                    data = Uri.parse("package:" + appContext.packageName)
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                appContext.startActivity(intent)
                                Log.i(TAG, "Launched ACTION_APPLICATION_DETAILS_SETTINGS")
                            } catch (e: Exception) {
                                Log.e(TAG, "Failed ACTION_APPLICATION_DETAILS_SETTINGS: ${e.message}", e)
                                Toast.makeText(context, "Please uninstall Frame via Portal Settings -> Apps", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                ) {
                    Text("Uninstall", color = Color(0xFFFF453A), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = PortalColors.Text.copy(alpha = 0.6f))
                }
            },
            containerColor = PortalColors.Surface,
            shape = RoundedCornerShape(16.dp)
        )
    }

    private fun decryptAesData(hexStr: String, keyStr: String): String {
        return try {
            val data = ByteArray(hexStr.length / 2)
            for (i in data.indices) {
                data[i] = hexStr.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            val iv = data.copyOfRange(0, 16)
            val ciphertext = data.copyOfRange(16, data.size)
            val keySpec = SecretKeySpec(keyStr.toByteArray(Charsets.UTF_8), "AES")
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(iv))
            val decryptedBytes = cipher.doFinal(ciphertext)
            String(decryptedBytes, Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }



    @Composable
    private fun FamilyChannelDialog(onDismiss: () -> Unit) {
        val current = prefs.getString(ConfigReceiver.KEY_ANNOUNCEMENT_CHANNEL, ConfigReceiver.DEFAULT_ANNOUNCEMENT_CHANNEL)?.trim()
            ?.ifEmpty { ConfigReceiver.DEFAULT_ANNOUNCEMENT_CHANNEL } ?: ConfigReceiver.DEFAULT_ANNOUNCEMENT_CHANNEL
        var channelInput by remember { mutableStateOf(current) }

        AlertDialog(
            onDismissRequest = onDismiss,
            title = {
                Text("Family Broadcast Network", color = PortalColors.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            },
            text = {
                Column(Modifier.fillMaxWidth()) {
                    Text(
                        "Set your private family network name (e.g. 'kakkar').",
                        color = PortalColors.TextMuted,
                        fontSize = 14.sp
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "All Portals in your household and family with this name will receive broadcasts and sync albums securely.",
                        color = PortalColors.TextMuted,
                        fontSize = 13.sp
                    )
                    Spacer(Modifier.height(14.dp))
                    androidx.compose.material3.OutlinedTextField(
                        value = channelInput,
                        onValueChange = { channelInput = it },
                        placeholder = { Text("e.g. kakkar", color = Color.Gray) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val clean = channelInput.trim().lowercase(Locale.US).replace(" ", "_")
                    val finalChannel = if (clean.isEmpty()) ConfigReceiver.DEFAULT_ANNOUNCEMENT_CHANNEL else clean
                    prefs.edit().putString(ConfigReceiver.KEY_ANNOUNCEMENT_CHANNEL, finalChannel).apply()
                    Toast.makeText(this, "Family Network updated: $finalChannel", Toast.LENGTH_SHORT).show()
                    onDismiss()
                }) {
                    Text("Save", color = PortalColors.Blue, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = PortalColors.TextMuted)
                }
            }
        )
    }

    @Composable
    private fun MqttConfigDialog(onDismiss: () -> Unit) {
        val ctx = LocalContext.current
        var host by remember { mutableStateOf(prefs.getString(ConfigReceiver.KEY_MQTT_HOST, "") ?: "") }
        var portStr by remember { mutableStateOf(prefs.getInt(ConfigReceiver.KEY_MQTT_PORT, 1883).toString()) }
        var user by remember { mutableStateOf(prefs.getString(ConfigReceiver.KEY_MQTT_USER, "") ?: "") }
        var pass by remember { mutableStateOf(prefs.getString(ConfigReceiver.KEY_MQTT_PASS, "") ?: "") }
        var prefix by remember { mutableStateOf(prefs.getString(ConfigReceiver.KEY_MQTT_TOPIC_PREFIX, "") ?: "") }

        AlertDialog(
            onDismissRequest = onDismiss,
            title = {
                Text("Configure MQTT Broker", color = PortalColors.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            },
            text = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    Text("Broker Host / IP:", color = PortalColors.TextMuted, fontSize = 13.sp)
                    Spacer(Modifier.height(4.dp))
                    androidx.compose.material3.OutlinedTextField(
                        value = host,
                        onValueChange = { host = it },
                        placeholder = { Text("192.168.1.50 or homeassistant.local", color = Color.Gray, fontSize = 14.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    Text("Broker Port:", color = PortalColors.TextMuted, fontSize = 13.sp)
                    Spacer(Modifier.height(4.dp))
                    androidx.compose.material3.OutlinedTextField(
                        value = portStr,
                        onValueChange = { portStr = it },
                        placeholder = { Text("1883 (or 8883 for SSL)", color = Color.Gray, fontSize = 14.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    Text("Username (Optional):", color = PortalColors.TextMuted, fontSize = 13.sp)
                    Spacer(Modifier.height(4.dp))
                    androidx.compose.material3.OutlinedTextField(
                        value = user,
                        onValueChange = { user = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    Text("Password (Optional):", color = PortalColors.TextMuted, fontSize = 13.sp)
                    Spacer(Modifier.height(4.dp))
                    androidx.compose.material3.OutlinedTextField(
                        value = pass,
                        onValueChange = { pass = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    Text("Topic Prefix (blank = auto per Portal):", color = PortalColors.TextMuted, fontSize = 13.sp)
                    Spacer(Modifier.height(4.dp))
                    androidx.compose.material3.OutlinedTextField(
                        value = prefix,
                        onValueChange = { prefix = it },
                        placeholder = { Text("Auto: ${MqttManager.getEffectiveTopicPrefix(ctx)}", color = Color.Gray, fontSize = 14.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val p = portStr.toIntOrNull() ?: 1883
                        prefs.edit()
                            .putString(ConfigReceiver.KEY_MQTT_HOST, host.trim())
                            .putInt(ConfigReceiver.KEY_MQTT_PORT, p)
                            .putString(ConfigReceiver.KEY_MQTT_USER, user.trim())
                            .putString(ConfigReceiver.KEY_MQTT_PASS, pass.trim())
                            .putString(ConfigReceiver.KEY_MQTT_TOPIC_PREFIX, prefix.trim())
                            .apply()
                        MqttManager.getInstance(ctx).apply {
                            stop()
                            start()
                        }
                        onDismiss()
                    }
                ) {
                    Text("Save & Connect", color = PortalColors.Blue, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = PortalColors.Text.copy(alpha = 0.6f))
                }
            },
            containerColor = PortalColors.Surface,
            shape = RoundedCornerShape(20.dp)
        )
    }

    @Composable
    private fun HaUrlDialog(onDismiss: () -> Unit) {
        val saved = prefs.getString(ConfigReceiver.KEY_HA_URL, "") ?: ""
        var haUrl by remember { mutableStateOf(if (saved.isEmpty()) "http://192.168.50." else saved) }
        val clipboard = LocalClipboardManager.current

        AlertDialog(
            onDismissRequest = onDismiss,
            title = {
                Text("Home Assistant Dashboard URL", color = PortalColors.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            },
            text = {
                Column(Modifier.fillMaxWidth()) {
                    Text(
                        "Enter the full URL of your Lovelace dashboard:",
                        color = PortalColors.TextMuted,
                        fontSize = 14.sp
                    )
                    Spacer(Modifier.height(10.dp))
                    androidx.compose.material3.OutlinedTextField(
                        value = haUrl,
                        onValueChange = { haUrl = it },
                        placeholder = { Text("http://192.168.50.XX:8123/lovelace/portal", color = Color.Gray, fontSize = 14.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    Text("Quick-insert helpers:", color = PortalColors.TextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(PortalColors.Field)
                                .clickable {
                                    if (!haUrl.startsWith("http://192.168.50.")) {
                                        haUrl = "http://192.168.50."
                                    }
                                }
                                .padding(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            Text("192.168.50.", color = PortalColors.Blue, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(PortalColors.Field)
                                .clickable {
                                    if (!haUrl.contains(":8123")) haUrl += ":8123"
                                }
                                .padding(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            Text(":8123", color = PortalColors.Blue, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(PortalColors.Field)
                                .clickable {
                                    if (!haUrl.endsWith("/lovelace/portal")) haUrl += "/lovelace/portal"
                                }
                                .padding(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            Text("/lovelace/portal", color = PortalColors.Blue, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(PortalColors.Field)
                                .clickable {
                                    haUrl = "http://homeassistant.local:8123"
                                }
                                .padding(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            Text("mDNS", color = PortalColors.Blue, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(PortalColors.Field)
                                .clickable {
                                    val clipText = clipboard.getText()?.text
                                    if (!clipText.isNullOrEmpty()) {
                                        haUrl = clipText.trim()
                                    }
                                }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("📋 Paste", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(PortalColors.Field)
                                .clickable { haUrl = "" }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("✕ Clear", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        prefs.edit().putString(ConfigReceiver.KEY_HA_URL, haUrl.trim()).apply()
                        onDismiss()
                    }
                ) {
                    Text("Save", color = PortalColors.Blue, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = PortalColors.Text.copy(alpha = 0.6f))
                }
            },
            containerColor = PortalColors.Surface,
            shape = RoundedCornerShape(20.dp)
        )
    }

    private fun generateQrBitmap(text: String, sizePx: Int): Bitmap? {
        return try {
            val bitMatrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx)
            val w = bitMatrix.width
            val h = bitMatrix.height
            val pixels = IntArray(w * h)
            for (y in 0 until h) {
                val offset = y * w
                for (x in 0 until w) {
                    pixels[offset + x] = if (bitMatrix.get(x, y)) android.graphics.Color.BLACK else android.graphics.Color.WHITE
                }
            }
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.setPixels(pixels, 0, w, 0, 0, w, h)
            bmp
        } catch (_: Exception) {
            null
        }
    }

    private fun getLocalIpAddress(): String? {
        try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            for (intf in interfaces) {
                val addrs = Collections.list(intf.inetAddresses)
                for (addr in addrs) {
                    if (!addr.isLoopbackAddress) {
                        val sAddr = addr.hostAddress
                        if (sAddr != null && sAddr.indexOf(':') < 0) {
                            return sAddr
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return null
    }

    @Composable
    private fun Card(title: String, content: @Composable () -> Unit) {
        Column(
            Modifier.fillMaxWidth().padding(top = 16.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(PortalColors.Surface)
                .border(1.dp, PortalColors.Hairline, RoundedCornerShape(22.dp))
                .padding(horizontal = 24.dp, vertical = 20.dp),
        ) {
            if (title.isNotEmpty()) {
                Text(
                    title.uppercase(), color = PortalColors.TextMuted, fontSize = 12.sp,
                    fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp,
                    maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(12.dp))
            }
            content()
        }
    }

    /**
     * One album in the list: a thumbnail of its first photo, the album title +
     * provider/link, and a (two-tap) Remove button. The preview starts from the cache
     * the slideshow writes; if the album was just added and isn't cached yet, it's
     * fetched once in the background, persisted, then shown.
     */
    @Composable
    private fun AlbumRow(
        url: String,
        index: Int,
        count: Int,
        onMoveUp: () -> Unit,
        onMoveDown: () -> Unit,
        onRemove: () -> Unit,
    ) {
        var bmp by remember(url) { mutableStateOf<android.graphics.Bitmap?>(null) }
        var title by remember(url) { mutableStateOf("") }
        var failed by remember(url) { mutableStateOf(false) }
        var armed by remember(url) { mutableStateOf(false) }
        var cachedCount by remember(url) { mutableIntStateOf(AlbumCache.read(prefs, url)?.size ?: 0) }

        // Show the photo, or fall back to the error state (don't hang on "Loading…").
        val onBitmap = ImageLoader.Callback { b -> if (b != null) bmp = b else failed = true }

        LaunchedEffect(url) {
            AlbumCache.title(prefs, url)?.let { title = it }
            cachedCount = AlbumCache.read(prefs, url)?.size ?: 0
            val firstId = AlbumCache.firstId(prefs, url)
            val zoomFill = prefs.getBoolean(ConfigReceiver.KEY_ZOOM_FILL, ConfigReceiver.DEFAULT_ZOOM_FILL)
            if (firstId != null) {
                loader.load(firstId, PREVIEW_W, PREVIEW_H, zoomFill, onBitmap)
            } else {
                // Not fetched yet (just added) — fetch once, persist, then show.
                loader.executor().execute {
                    try {
                        val a = PhotoSources.fetch(url)
                        if (a.slides.isEmpty()) {
                            runOnUiThread { failed = true }
                            return@execute
                        }
                        AlbumCache.write(prefs, url, a.slides, a.title)
                        val id = a.slides[0].id
                        runOnUiThread {
                            if (Albums.list(prefs).contains(url)) {
                                title = a.title
                                cachedCount = a.slides.size
                                loader.load(id, PREVIEW_W, PREVIEW_H, zoomFill, onBitmap)
                            }
                        }
                    } catch (e: Exception) {
                        android.util.Log.w("PortalFrame", "album preview fetch failed: $url", e)
                        runOnUiThread { failed = true }
                    }
                }
            }
        }

        var on by remember(url) { mutableStateOf(Albums.isEnabled(prefs, url)) }
        Row(
            Modifier.fillMaxWidth().padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val shape = RoundedCornerShape(10.dp)
            val image = bmp
            Box(
                Modifier.width(120.dp).aspectRatio(16f / 9f).clip(shape).background(PortalColors.Field),
                contentAlignment = Alignment.Center,
            ) {
                if (image != null) {
                    Image(
                        bitmap = image.asImageBitmap(),
                        contentDescription = "First photo from the album",
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                    )
                } else {
                    Text(
                        if (failed) "—" else "…",
                        color = PortalColors.TextMuted, fontSize = 16.sp,
                    )
                }
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    title.ifEmpty { if (failed) "Couldn't load" else "Loading…" },
                    color = if (on) PortalColors.Text else PortalColors.TextMuted,
                    fontSize = 17.sp, fontWeight = FontWeight.Bold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    providerLabel(url) + " · " + url,
                    color = PortalColors.TextMuted, fontSize = 13.sp,
                    maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    if (cachedCount > 0) "Cached $cachedCount photo" + if (cachedCount == 1) "" else "s"
                    else if (failed) "Cache unavailable"
                    else "Not cached yet",
                    color = PortalColors.Text.copy(alpha = 0.68f), fontSize = 13.sp,
                )
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SmallAction("Up", enabled = index > 0, onClick = onMoveUp)
                    Spacer(Modifier.width(8.dp))
                    SmallAction("Down", enabled = index < count - 1, onClick = onMoveDown)
                    Spacer(Modifier.width(10.dp))
                    Text("${index + 1} of $count", color = PortalColors.TextMuted, fontSize = 13.sp)
                }
                Spacer(Modifier.height(8.dp))
                // Stop/resume (keeps the album, just pauses it) + Remove (two-tap).
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = on,
                        onCheckedChange = { on = it; Albums.setEnabled(prefs, url, it) },
                        colors = SwitchDefaults.colors(checkedTrackColor = PortalColors.Blue),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        if (on) "Playing" else "Stopped",
                        color = PortalColors.TextMuted, fontSize = 14.sp,
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        if (armed) "Confirm" else "Remove",
                        color = PortalColors.Red, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { if (!armed) armed = true else onRemove() }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
        }
    }

    /** "Google Photos" / "iCloud" / "Link" for the album's URL. */
    private fun providerLabel(url: String): String =
        PhotoSources.providerFor(url)?.displayName ?: "Link"

    @Composable
    private fun Body(text: String) =
        Text(text, color = PortalColors.TextBody, fontSize = 17.sp)

    @Composable
    private fun Divider() = Box(
        Modifier.fillMaxWidth().height(1.dp).padding(vertical = 0.dp).background(PortalColors.Hairline),
    )

    @Composable
    private fun PrimaryBtn(label: String, enabled: Boolean = true, onClick: () -> Unit) {
        val alpha = if (enabled) 1f else 0.5f
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(
                    brush = Brush.horizontalGradient(
                        colors = listOf(Color(0xFF007AFF), Color(0xFF5856D6))
                    )
                )
                .clickable(enabled = enabled, onClick = onClick)
                .alpha(alpha),
            contentAlignment = Alignment.Center
        ) {
            Text(label, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        }
    }

    @Composable
    private fun SecondaryBtn(label: String, enabled: Boolean = true, onClick: () -> Unit) {
        val alpha = if (enabled) 1f else 0.5f
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0x15FFFFFF))
                .border(1.dp, Color(0x10FFFFFF), RoundedCornerShape(16.dp))
                .clickable(enabled = enabled, onClick = onClick)
                .alpha(alpha),
            contentAlignment = Alignment.Center
        ) {
            Text(label, color = PortalColors.Text, fontSize = 17.sp, fontWeight = FontWeight.Medium)
        }
    }

    @Composable
    private fun SmallAction(label: String, enabled: Boolean, onClick: () -> Unit) {
        Text(
            label,
            color = if (enabled) PortalColors.Blue else PortalColors.TextMuted,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .alpha(if (enabled) 1f else 0.5f)
                .clickable(enabled = enabled) { onClick() }
                .padding(horizontal = 10.dp, vertical = 7.dp),
        )
    }

    @Composable
    private fun RowIcon(iconRes: Int, backgroundColor: Color) {
        if (iconRes == 0) return
        Box(
            modifier = Modifier
                .padding(end = 16.dp)
                .size(30.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(backgroundColor),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(18.dp)
            )
        }
    }

    @Composable
    private fun ToggleRow(
        label: String,
        key: String,
        def: Boolean,
        subtitle: String? = null,
        iconRes: Int = 0,
        iconBg: Color = Color.Gray,
        onClickOverride: ((Boolean) -> Unit)? = null,
        onChanged: (() -> Unit)? = null,
    ) {
        val onState = rememberPrefBoolean(key, def)
        val on = onState.value
        val toggleAction = { checked: Boolean ->
            if (onClickOverride != null) {
                onClickOverride(checked)
            } else {
                prefs.edit().putBoolean(key, checked).apply()
                onChanged?.invoke()
            }
        }
        Row(
            Modifier
                .fillMaxWidth()
                .clickable { toggleAction(!on) }
                .padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RowIcon(iconRes, iconBg)
            Column(Modifier.weight(1f)) {
                Text(
                    text = label,
                    color = PortalColors.Text,
                    fontSize = 18.sp,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
                if (subtitle != null) {
                    Text(subtitle, color = PortalColors.Text.copy(alpha = 0.8f), fontSize = 14.sp)
                }
            }
            Switch(
                checked = on,
                onCheckedChange = { checked -> toggleAction(checked) },
                colors = SwitchDefaults.colors(checkedTrackColor = PortalColors.Blue),
            )
        }
    }

    @Composable
    private fun AdbConfirmDialog(
        onDismiss: () -> Unit
    ) {
        val context = LocalContext.current
        val clipboardManager = androidx.compose.ui.platform.LocalClipboardManager.current
        val command = "adb shell pm grant com.portalhacks.frame android.permission.WRITE_SECURE_SETTINGS"

        AlertDialog(
            onDismissRequest = onDismiss,
            title = {
                Text("Enable Protected Mode", color = PortalColors.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            },
            text = {
                Column {
                    Text(
                        "To prevent other apps (like Aloha launcher or custom reapers) from changing your screensaver, connect your Portal to a computer with ADB and run this command:",
                        color = PortalColors.Text.copy(alpha = 0.8f),
                        fontSize = 15.sp,
                        lineHeight = 22.sp
                    )
                    Spacer(Modifier.height(16.dp))
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(PortalColors.Field, RoundedCornerShape(12.dp))
                            .border(1.dp, PortalColors.Hairline, RoundedCornerShape(12.dp))
                            .clickable {
                                clipboardManager.setText(androidx.compose.ui.text.AnnotatedString(command))
                                Toast.makeText(context, "Command copied to clipboard", Toast.LENGTH_SHORT).show()
                            }
                            .padding(16.dp)
                    ) {
                        Text(
                            command,
                            color = PortalColors.Blue,
                            fontSize = 14.sp,
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                            lineHeight = 20.sp,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(12.dp))
                        Box(
                            modifier = Modifier
                                .align(Alignment.End)
                                .clip(RoundedCornerShape(8.dp))
                                .background(PortalColors.Blue)
                                .clickable {
                                    clipboardManager.setText(androidx.compose.ui.text.AnnotatedString(command))
                                    Toast.makeText(context, "Command copied to clipboard", Toast.LENGTH_SHORT).show()
                                }
                                .padding(horizontal = 14.dp, vertical = 8.dp)
                        ) {
                            Text(
                                "Copy Command",
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    Text(
                        "This grants Frame the ability to write secure system settings and lock itself as the active screensaver.",
                        color = PortalColors.Text.copy(alpha = 0.6f),
                        fontSize = 13.sp,
                        lineHeight = 18.sp
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = onDismiss) {
                    Text("Got it", color = PortalColors.Blue, fontWeight = FontWeight.Bold)
                }
            },
            containerColor = PortalColors.Surface,
            shape = RoundedCornerShape(16.dp)
        )
    }

    @Composable
    private fun NightClockConfirmDialog(
        onConfirm: (startMin: Int, endMin: Int) -> Unit,
        onDismiss: () -> Unit
    ) {
        var startMin by remember {
            mutableIntStateOf(getInt(ConfigReceiver.KEY_NIGHT_CLOCK_START_MIN, ConfigReceiver.DEFAULT_NIGHT_CLOCK_START_MIN))
        }
        var endMin by remember {
            mutableIntStateOf(getInt(ConfigReceiver.KEY_NIGHT_CLOCK_END_MIN, ConfigReceiver.DEFAULT_NIGHT_CLOCK_END_MIN))
        }

        AlertDialog(
            onDismissRequest = onDismiss,
            title = {
                Text("Enable Scheduled Night Clock", color = PortalColors.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            },
            text = {
                Column {
                    Text(
                        "This will display a full-screen flip clock during the selected hours instead of your slideshow.",
                        color = PortalColors.Text.copy(alpha = 0.8f),
                        fontSize = 14.sp
                    )
                    Spacer(Modifier.height(16.dp))
                    
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Starts at", color = PortalColors.Text, fontSize = 16.sp, modifier = Modifier.weight(1f))
                        Text(fmtTimeOfDay(startMin), color = PortalColors.Blue, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                    }
                    Slider(
                        value = (startMin / TIME_STEP_MINUTES).toFloat(),
                        onValueChange = { startMin = it.roundToInt() * TIME_STEP_MINUTES },
                        valueRange = 0f..((24 * 60 / TIME_STEP_MINUTES) - 1).toFloat(),
                        steps = (24 * 60 / TIME_STEP_MINUTES) - 2,
                        colors = SliderDefaults.colors(
                            thumbColor = PortalColors.Blue,
                            activeTrackColor = PortalColors.Blue
                        )
                    )
                    
                    Spacer(Modifier.height(8.dp))
                    
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Ends at", color = PortalColors.Text, fontSize = 16.sp, modifier = Modifier.weight(1f))
                        Text(fmtTimeOfDay(endMin), color = PortalColors.Blue, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                    }
                    Slider(
                        value = (endMin / TIME_STEP_MINUTES).toFloat(),
                        onValueChange = { endMin = it.roundToInt() * TIME_STEP_MINUTES },
                        valueRange = 0f..((24 * 60 / TIME_STEP_MINUTES) - 1).toFloat(),
                        steps = (24 * 60 / TIME_STEP_MINUTES) - 2,
                        colors = SliderDefaults.colors(
                            thumbColor = PortalColors.Blue,
                            activeTrackColor = PortalColors.Blue
                        )
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { onConfirm(startMin, endMin) }) {
                    Text("Confirm", color = PortalColors.Blue, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = PortalColors.Text.copy(alpha = 0.6f))
                }
            },
            containerColor = PortalColors.Surface,
            shape = RoundedCornerShape(16.dp)
        )
    }

    @Composable
    private fun CycleRow(
        label: String,
        value: String,
        iconRes: Int = 0,
        iconBg: Color = Color.Gray,
        subtitle: String? = null,
        onClick: () -> Unit
    ) {
        Row(
            Modifier.fillMaxWidth().clickable { onClick() }.padding(vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RowIcon(iconRes, iconBg)
            Column(modifier = Modifier.weight(1f)) {
                Text(label, color = PortalColors.Text, fontSize = 18.sp)
                if (subtitle != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(subtitle, color = PortalColors.Text.copy(alpha = 0.5f), fontSize = 14.sp, lineHeight = 18.sp)
                }
            }
            Text("$value  ›", color = PortalColors.Blue, fontSize = 18.sp)
        }
    }

    @Composable
    private fun TransitionSelectorRow(
        iconRes: Int = 0,
        iconBg: Color = Color.Gray,
        onChanged: (() -> Unit)? = null
    ) {
        val selectedState = rememberPrefString(ConfigReceiver.KEY_TRANSITION, ConfigReceiver.DEFAULT_TRANSITION)
        val selectedVal = selectedState.value ?: ConfigReceiver.DEFAULT_TRANSITION
        var expanded by remember { mutableStateOf(false) }
        val label = TRANSITION_OPTIONS.firstOrNull { it.id == selectedVal }?.label ?: "Slide"
        
        Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
            Row(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { expanded = !expanded }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RowIcon(iconRes, iconBg)
                Column(Modifier.weight(1f)) {
                    Text("Transition", color = PortalColors.Text, fontSize = 20.sp)
                }
                Text(
                    text = "$label  ${if (expanded) "▲" else "▼"}",
                    color = PortalColors.Blue,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            if (expanded) {
                Spacer(Modifier.height(8.dp))
                Column(Modifier.padding(start = 32.dp)) {
                    TRANSITION_OPTIONS.forEachIndexed { i, option ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    prefs.edit().putString(ConfigReceiver.KEY_TRANSITION, option.id).apply()
                                    sendBroadcast(Intent(ConfigReceiver.ACTION_SET_TRANSITION).apply {
                                        setPackage(packageName)
                                        putExtra(ConfigReceiver.KEY_TRANSITION, option.id)
                                    })
                                    onChanged?.invoke()
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = selectedVal == option.id,
                                onClick = null,
                                colors = RadioButtonDefaults.colors(
                                    selectedColor = PortalColors.Blue,
                                    unselectedColor = PortalColors.TextMuted,
                                ),
                            )
                            Text(option.label, color = PortalColors.Text, fontSize = 18.sp)
                        }
                        if (i < TRANSITION_OPTIONS.lastIndex) {
                            Spacer(Modifier.height(2.dp))
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    TransitionPreviewCard(selectedVal) {
                        sendBroadcast(Intent(ConfigReceiver.ACTION_SET_TRANSITION).apply {
                            setPackage(packageName)
                            putExtra(ConfigReceiver.KEY_TRANSITION, selectedVal)
                        })
                    }
                }
            }
        }
    }

    @Composable
    private fun TransitionPreviewCard(transitionId: String, onReplayBroadcast: () -> Unit) {
        var replayKey by remember { mutableIntStateOf(0) }
        val anim = remember { Animatable(0f) }
        var showSecond by remember { mutableStateOf(false) }

        LaunchedEffect(transitionId, replayKey) {
            anim.snapTo(0f)
            showSecond = false
            delay(150)
            if (transitionId == "instant") {
                delay(300)
                showSecond = true
            } else {
                anim.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(
                        durationMillis = 650,
                        easing = FastOutSlowInEasing
                    )
                )
            }
        }

        val label = TRANSITION_OPTIONS.firstOrNull { it.id == transitionId }?.label ?: "Transition"

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF14171F))
                .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(12.dp))
                .clickable {
                    replayKey++
                    onReplayBroadcast()
                }
                .padding(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Live preview · $label",
                    color = PortalColors.TextMuted,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = "Tap to replay ↺",
                    color = PortalColors.Blue,
                    fontSize = 12.sp
                )
            }
            Spacer(Modifier.height(8.dp))
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(84.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.Black)
            ) {
                val boxWidthPx = constraints.maxWidth.toFloat()
                val progress = anim.value

                // Background / Slide 1
                val slide1TranslationX = if (transitionId == "push") -boxWidthPx * progress else 0f
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            translationX = slide1TranslationX
                        }
                        .background(
                            Brush.linearGradient(
                                colors = listOf(Color(0xFF1E3A8A), Color(0xFF0D9488))
                            )
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Text("Photo 1", color = Color.White.copy(alpha = 0.9f), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }

                // Foreground / Slide 2
                val slide2Alpha = when (transitionId) {
                    "crossfade" -> progress
                    "instant" -> if (showSecond) 1f else 0f
                    else -> 1f
                }
                val slide2TranslationX = when (transitionId) {
                    "slide", "push" -> boxWidthPx * (1f - progress)
                    else -> 0f
                }

                if (transitionId != "instant" || showSecond) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                alpha = slide2Alpha
                                translationX = slide2TranslationX
                            }
                            .background(
                                Brush.linearGradient(
                                    colors = listOf(Color(0xFF9333EA), Color(0xFFEA580C))
                                )
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("Photo 2", color = Color.White.copy(alpha = 0.9f), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }


    @Composable
    private fun NightClockStyleSelectorRow() {
        val selectedState = rememberPrefBoolean(ConfigReceiver.KEY_CLOCK_FLIP, ConfigReceiver.DEFAULT_CLOCK_FLIP)
        val selected = selectedState.value
        Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RowIcon(R.drawable.ic_night_clock, Color(0xFFE05B49))
                Text("Night clock style", color = PortalColors.Text, fontSize = 20.sp)
            }
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { prefs.edit().putBoolean(ConfigReceiver.KEY_CLOCK_FLIP, false).apply() }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = !selected,
                    onClick = null,
                    colors = RadioButtonDefaults.colors(
                        selectedColor = PortalColors.Blue,
                        unselectedColor = PortalColors.TextMuted,
                    ),
                )
                Text("Classic", color = PortalColors.Text, fontSize = 18.sp)
            }
            Spacer(Modifier.height(2.dp))
            Row(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { prefs.edit().putBoolean(ConfigReceiver.KEY_CLOCK_FLIP, true).apply() }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = selected,
                    onClick = null,
                    colors = RadioButtonDefaults.colors(
                        selectedColor = PortalColors.Blue,
                        unselectedColor = PortalColors.TextMuted,
                    ),
                )
                Text("Immortal Flip Clock", color = PortalColors.Text, fontSize = 18.sp)
            }
        }
    }

    @Composable
    private fun LivePreviewCard() {
        var now by remember { mutableStateOf(System.currentTimeMillis()) }
        val transitionState = rememberPrefString(ConfigReceiver.KEY_TRANSITION, ConfigReceiver.DEFAULT_TRANSITION)
        val transition = transitionState.value ?: ConfigReceiver.DEFAULT_TRANSITION
        
        val use24HourState = rememberPrefBoolean(ConfigReceiver.KEY_CLOCK_24H, false)
        val ctx = LocalContext.current
        val use24Hour = if (prefs.contains(ConfigReceiver.KEY_CLOCK_24H)) use24HourState.value else android.text.format.DateFormat.is24HourFormat(ctx)
        
        val tempFahrenheitState = rememberPrefBoolean(ConfigReceiver.KEY_WEATHER_FAHRENHEIT, ConfigReceiver.DEFAULT_WEATHER_FAHRENHEIT)
        val temp = if (tempFahrenheitState.value) "72°F" else "22°C"
        
        val timeFmt = remember(use24Hour) {
            SimpleDateFormat(if (use24Hour) "HH:mm" else "h:mm a", Locale.getDefault())
        }
        val dateFmt = remember { SimpleDateFormat("EEE, d MMM", Locale.getDefault()) }
        LaunchedEffect(use24Hour) {
            while (true) {
                now = System.currentTimeMillis()
                delay(1000)
            }
        }
        Card("Live preview") {
            Box(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(
                        Brush.radialGradient(
                            colors = listOf(Color(0xFF1D2E44), Color(0xFF0E131F)),
                            center = androidx.compose.ui.geometry.Offset(0.2f, 0.2f)
                        )
                    )
                    .padding(horizontal = 22.dp, vertical = 24.dp),
            ) {
                Column {
                    Text(
                        timeFmt.format(Date(now)),
                        color = Color.White,
                        fontSize = 46.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "${dateFmt.format(Date(now))}  $temp  ☁️ Cloudy",
                        color = PortalColors.Text.copy(alpha = 0.86f),
                        fontSize = 17.sp,
                    )
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PreviewChip("Transition: ${transitionLabel(transition)}")
                        PreviewChip(if (use24Hour) "24-hour clock" else "12-hour clock")
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Body("A quick look at the clock style, weather line, and current transition before you leave setup.")
        }
    }

    @Composable
    private fun PreviewChip(label: String) {
        Text(
            label,
            color = PortalColors.Text,
            fontSize = 13.sp,
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(Color(0x2AFFFFFF))
                .padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }

    @Composable
    private fun TextSizeSelectorRow(fontScaleState: MutableState<Float>) {
        val currentScale = fontScaleState.value
        val scales = listOf(
            1.0f to "Standard",
            1.15f to "Medium",
            1.30f to "Large",
            1.50f to "Extra Large",
        )

        Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                RowIcon(R.drawable.ic_captions, PortalColors.Indigo)
                Column(Modifier.weight(1f)) {
                    Text(
                        "Universal text size",
                        color = PortalColors.Text,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "Enlarges clock, photo captions, and settings for distant or elderly reading.",
                        color = PortalColors.TextMuted,
                        fontSize = 13.sp,
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(PortalColors.Field)
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                scales.forEach { (scale, label) ->
                    val selected = (currentScale - scale).let { it >= -0.05f && it <= 0.05f }
                    Box(
                        Modifier
                            .weight(1f)
                            .height(42.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (selected) PortalColors.Surface else Color.Transparent)
                            .then(if (selected) Modifier.border(1.dp, PortalColors.Hairline, RoundedCornerShape(8.dp)) else Modifier)
                            .clickable {
                                prefs.edit().putFloat(ConfigReceiver.KEY_FONT_SCALE, scale).apply()
                                fontScaleState.value = scale
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            label,
                            color = if (selected) PortalColors.Blue else PortalColors.TextMuted,
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        )
                    }
                }
            }
        }
    }

    /**
     * "Time per photo": a slider that snaps across [DELAY_PRESETS] (4 sec … 1 day). The slider value
     * is the preset INDEX (a plain linear ms slider can't span that range). The label updates live
     * while dragging; the pref is committed on release so we don't thrash prefs every tick.
     */
    @Composable
    private fun OpacitySliderRow(
        iconRes: Int = 0,
        iconBg: Color = Color.Gray,
        onChanged: (() -> Unit)? = null
    ) {
        var opacityVal by rememberPrefInt(ConfigReceiver.KEY_NOW_PLAYING_OPACITY, ConfigReceiver.DEFAULT_NOW_PLAYING_OPACITY)
        var sliderVal by remember(opacityVal) {
            mutableStateOf(opacityVal.toFloat())
        }
        Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                RowIcon(iconRes, iconBg)
                Column(modifier = Modifier.weight(1f)) {
                    Text("Widget Transparency & Opacity", color = PortalColors.Text, fontSize = 18.sp)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Controls how transparent or solid the floating media pill appears over your photos.",
                        color = PortalColors.Text.copy(alpha = 0.5f),
                        fontSize = 14.sp,
                        lineHeight = 18.sp
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        "${sliderVal.toInt()}%",
                        color = PortalColors.Blue,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        "${100 - sliderVal.toInt()}% trans.",
                        color = PortalColors.TextMuted,
                        fontSize = 11.sp,
                    )
                }
            }
            Slider(
                value = sliderVal,
                onValueChange = { sliderVal = it },
                valueRange = 2f..100f,
                onValueChangeFinished = {
                    val finalVal = sliderVal.toInt().coerceIn(2, 100)
                    opacityVal = finalVal
                    prefs.edit().putInt(ConfigReceiver.KEY_NOW_PLAYING_OPACITY, finalVal).apply()
                    sendBroadcast(Intent(ConfigReceiver.ACTION_RELOAD_SETTINGS).apply {
                        setPackage(packageName)
                    })
                    onChanged?.invoke()
                },
                colors = SliderDefaults.colors(
                    thumbColor = PortalColors.Blue,
                    activeTrackColor = PortalColors.Blue,
                    inactiveTrackColor = PortalColors.Text.copy(alpha = 0.18f),
                ),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("2% (Glass)", color = PortalColors.TextMuted, fontSize = 12.sp)
                Text("72% (Default)", color = PortalColors.Blue, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Text("100% (Solid)", color = PortalColors.TextMuted, fontSize = 12.sp)
            }
        }
    }

    @Composable
    private fun BlurSliderRow(
        iconRes: Int = 0,
        iconBg: Color = Color.Gray,
        onChanged: (() -> Unit)? = null
    ) {
        var blurVal by rememberPrefInt(ConfigReceiver.KEY_NOW_PLAYING_BLUR, ConfigReceiver.DEFAULT_NOW_PLAYING_BLUR)
        var sliderVal by remember(blurVal) {
            mutableStateOf(blurVal.toFloat())
        }
        Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                RowIcon(iconRes, iconBg)
                Column(modifier = Modifier.weight(1f)) {
                    Text("Backdrop Glass Blur", color = PortalColors.Text, fontSize = 18.sp)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Controls the frosted blur intensity of the background behind the widget.",
                        color = PortalColors.Text.copy(alpha = 0.5f),
                        fontSize = 14.sp,
                        lineHeight = 18.sp
                    )
                }
                Text(
                    "${sliderVal.toInt()} px",
                    color = PortalColors.Blue,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
            Slider(
                value = sliderVal,
                onValueChange = { sliderVal = it },
                valueRange = 0f..40f,
                onValueChangeFinished = {
                    val finalVal = sliderVal.toInt().coerceIn(0, 40)
                    blurVal = finalVal
                    prefs.edit().putInt(ConfigReceiver.KEY_NOW_PLAYING_BLUR, finalVal).apply()
                    sendBroadcast(Intent(ConfigReceiver.ACTION_RELOAD_SETTINGS).apply {
                        setPackage(packageName)
                    })
                    onChanged?.invoke()
                },
                colors = SliderDefaults.colors(
                    thumbColor = PortalColors.Blue,
                    activeTrackColor = PortalColors.Blue,
                    inactiveTrackColor = PortalColors.Text.copy(alpha = 0.18f),
                ),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("0 px (Clear)", color = PortalColors.TextMuted, fontSize = 12.sp)
                Text("24 px (Default Frosted)", color = PortalColors.Blue, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Text("40 px (Heavy)", color = PortalColors.TextMuted, fontSize = 12.sp)
            }
        }
    }

    @Composable
    private fun PhotoFillBlurSliderRow(
        iconRes: Int = 0,
        iconBg: Color = Color.Gray,
    ) {
        var blurVal by rememberPrefInt(ConfigReceiver.KEY_BLUR_RADIUS, ConfigReceiver.DEFAULT_BLUR_RADIUS)
        var sliderVal by remember(blurVal) {
            mutableStateOf(blurVal.toFloat())
        }
        Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                RowIcon(iconRes, iconBg)
                Column(modifier = Modifier.weight(1f)) {
                    Text("Background Fill Blur", color = PortalColors.Text, fontSize = 18.sp)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Controls the blur radius on side/top margins when photos don't fill the screen.",
                        color = PortalColors.Text.copy(alpha = 0.5f),
                        fontSize = 14.sp,
                        lineHeight = 18.sp
                    )
                }
                Text(
                    "Radius ${sliderVal.toInt()}",
                    color = PortalColors.Blue,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
            Slider(
                value = sliderVal,
                onValueChange = { sliderVal = it },
                valueRange = 1f..8f,
                steps = 6,
                onValueChangeFinished = {
                    val finalVal = sliderVal.toInt().coerceIn(1, 8)
                    blurVal = finalVal
                    prefs.edit().putInt(ConfigReceiver.KEY_BLUR_RADIUS, finalVal).apply()
                },
                colors = SliderDefaults.colors(
                    thumbColor = PortalColors.Blue,
                    activeTrackColor = PortalColors.Blue,
                    inactiveTrackColor = PortalColors.Text.copy(alpha = 0.18f),
                ),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("1 (Subtle)", color = PortalColors.TextMuted, fontSize = 12.sp)
                Text("3 (Default)", color = PortalColors.Blue, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Text("8 (Dreamy Soft)", color = PortalColors.TextMuted, fontSize = 12.sp)
            }
        }
    }

    @Composable
    private fun DurationSliderRow(
        iconRes: Int = 0,
        iconBg: Color = Color.Gray,
        onChanged: (() -> Unit)? = null
    ) {
        var delayMs by rememberPrefLong(ConfigReceiver.KEY_DELAY_MS, ConfigReceiver.DEFAULT_DELAY_MS)
        var idx by remember(delayMs) {
            mutableIntStateOf(nearestPresetIndex(delayMs))
        }
        Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                RowIcon(iconRes, iconBg)
                Text("Time per photo", color = PortalColors.Text, fontSize = 18.sp, modifier = Modifier.weight(1f))
                Text(
                    fmtDelay(DELAY_PRESETS[idx]),
                    color = PortalColors.Blue, fontSize = 18.sp, fontWeight = FontWeight.Medium,
                )
            }
            Slider(
                value = idx.toFloat(),
                onValueChange = { idx = it.roundToInt() },
                valueRange = 0f..(DELAY_PRESETS.size - 1).toFloat(),
                steps = DELAY_PRESETS.size - 2,
                onValueChangeFinished = {
                    delayMs = DELAY_PRESETS[idx]
                    onChanged?.invoke()
                },
                colors = SliderDefaults.colors(
                    thumbColor = PortalColors.Blue,
                    activeTrackColor = PortalColors.Blue,
                    inactiveTrackColor = PortalColors.Text.copy(alpha = 0.18f),
                    activeTickColor = Color.Transparent,
                    inactiveTickColor = Color.Transparent,
                ),
            )
            // Muted range endpoints so the span (seconds → a day) is legible at a glance.
            Row(Modifier.fillMaxWidth()) {
                Text(
                    fmtDelay(DELAY_PRESETS.first()),
                    color = PortalColors.TextMuted, fontSize = 12.sp, modifier = Modifier.weight(1f),
                )
                Text(fmtDelay(DELAY_PRESETS.last()), color = PortalColors.TextMuted, fontSize = 12.sp)
            }
        }
    }



    // ----------------------------------------------------------------- prefs/helpers

    private fun getLong(key: String, def: Long) = prefs.getLong(key, def)
    private fun setLong(key: String, v: Long) = prefs.edit().putLong(key, v).apply()
    private fun getInt(key: String, def: Int) = prefs.getInt(key, def)
    private fun setInt(key: String, v: Int) = prefs.edit().putInt(key, v).apply()
    private fun clock24HourEnabled(): Boolean =
        if (prefs.contains(ConfigReceiver.KEY_CLOCK_24H)) {
            prefs.getBoolean(ConfigReceiver.KEY_CLOCK_24H, ConfigReceiver.DEFAULT_CLOCK_24H)
        } else {
            android.text.format.DateFormat.is24HourFormat(this)
        }

    @Composable
    private fun TimeSliderRow(
        label: String,
        key: String,
        def: Int,
        iconRes: Int = 0,
        iconBg: Color = Color.Gray,
        onChanged: (() -> Unit)? = null
    ) {
        var minute by rememberPrefInt(key, def)
        Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                RowIcon(iconRes, iconBg)
                Text(
                    text = label,
                    color = PortalColors.Text,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = fmtTimeOfDay(minute),
                    color = PortalColors.Blue,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            Slider(
                value = (minute / TIME_STEP_MINUTES).toFloat(),
                onValueChange = { minute = it.roundToInt() * TIME_STEP_MINUTES },
                valueRange = 0f..((24 * 60 / TIME_STEP_MINUTES) - 1).toFloat(),
                steps = (24 * 60 / TIME_STEP_MINUTES) - 2,
                onValueChangeFinished = {
                    setInt(key, minute)
                    onChanged?.invoke()
                },
                colors = SliderDefaults.colors(
                    thumbColor = PortalColors.Blue,
                    activeTrackColor = PortalColors.Blue,
                    inactiveTrackColor = PortalColors.Text.copy(alpha = 0.18f),
                    activeTickColor = Color.Transparent,
                    inactiveTickColor = Color.Transparent,
                ),
            )
            Row(Modifier.fillMaxWidth()) {
                Text("12:00 AM", color = PortalColors.TextMuted, fontSize = 12.sp, modifier = Modifier.weight(1f))
                Text("11:45 PM", color = PortalColors.TextMuted, fontSize = 12.sp)
            }
        }
    }

    companion object {
        private const val PREVIEW_W = 720 // 16:9 thumbnail decode size for the album preview
        private const val PREVIEW_H = 405
        private const val UPDATE_CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
        private const val TIME_STEP_MINUTES = 15

        // "Time per photo" presets the slider snaps across (4 sec … 1 day, ms). Keeps the old
        // values (4s/6s/10s/30s/60s) so previously-saved delays still land on a stop.
        private val DELAY_PRESETS = longArrayOf(
            4_000, 6_000, 10_000, 30_000, // seconds
            60_000, 300_000, 600_000, 1_800_000, // 1m, 5m, 10m, 30m
            3_600_000, 10_800_000, 21_600_000, 43_200_000, // 1h, 3h, 6h, 12h
            86_400_000, // 1 day
        )

        private val TRANSITION_OPTIONS = listOf(
            TransitionOption("crossfade", "Crossfade"),
            TransitionOption("slide", "Slide"),
            TransitionOption("instant", "Instant"),
            TransitionOption("push", "Push"),
        )
        private val FADE_CHOICES = longArrayOf(2000, 1200, 500)
        private val FADE_LABELS = arrayOf("Slow", "Normal", "Fast")


        private fun cycle(choices: LongArray, cur: Long, fallback: Int): Long {
            for (i in choices.indices) if (choices[i] == cur) return choices[(i + 1) % choices.size]
            return choices[fallback]
        }

        private fun fadeLabel(ms: Long): String {
            for (i in FADE_CHOICES.indices) if (FADE_CHOICES[i] == ms) return FADE_LABELS[i]
            return "Normal"
        }

        /** Index of the preset closest to [ms] (so a legacy/odd saved value still maps to a stop). */
        private fun nearestPresetIndex(ms: Long): Int {
            var best = 0
            for (i in DELAY_PRESETS.indices) {
                if (Math.abs(DELAY_PRESETS[i] - ms) < Math.abs(DELAY_PRESETS[best] - ms)) best = i
            }
            return best
        }

        private fun fmtDelay(ms: Long): String = when {
            ms >= 86_400_000 -> plural(ms / 86_400_000, "day")
            ms >= 3_600_000 -> plural(ms / 3_600_000, "hour")
            ms >= 60_000 -> "${ms / 60_000} min"
            else -> "${ms / 1000} sec"
        }

        private fun fmtTimeOfDay(minute: Int): String {
            val normalized = ((minute % (24 * 60)) + (24 * 60)) % (24 * 60)
            val hour24 = normalized / 60
            val mins = normalized % 60
            val hour12 = when (val h = hour24 % 12) {
                0 -> 12
                else -> h
            }
            val ampm = if (hour24 < 12) "AM" else "PM"
            return String.format(java.util.Locale.getDefault(), "%d:%02d %s", hour12, mins, ampm)
        }

        private fun plural(n: Long, unit: String): String = "$n $unit" + if (n == 1L) "" else "s"

        private fun transitionLabel(id: String): String =
            TRANSITION_OPTIONS.firstOrNull { it.id == id }?.label ?: "Crossfade"

        private fun albumPlaybackLabel(id: String): String = when (id) {
            "album_priority" -> "Album priority"
            else -> "Shuffled merge"
        }

        private data class TransitionOption(val id: String, val label: String)
    }
}
