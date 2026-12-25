package com.swiftcam.vivo.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.format.Formatter
import android.util.Size
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import com.swiftcam.vivo.R
import com.swiftcam.vivo.SwiftCamApp
import com.swiftcam.vivo.camera.CameraProfile
import com.swiftcam.vivo.camera.DeviceProfiler
import com.swiftcam.vivo.data.CameraPrefs
import com.swiftcam.vivo.data.GalleryAppOption
import com.swiftcam.vivo.data.HdrEngine
import com.swiftcam.vivo.data.QualityProfile
import com.swiftcam.vivo.data.VideoCodecOption
import com.swiftcam.vivo.data.VolumeKeyAction
import com.swiftcam.vivo.storage.MediaStorage
import java.util.concurrent.Executors
import kotlin.math.roundToInt

interface SettingsChangeCallbacks {
    fun onSessionConfigChanged()
    fun onOverlayPrefsChanged()
    fun onCameraListChanged()
    fun onStatusToast(message: String)
}

/**
 * Populates SwiftCam's minimal AMOLED settings sheet dynamically using framework Views
 * (zero Material / AppCompat dependencies to keep APK tiny and cold-start instant).
 */
class SettingsSheetBuilder(
    private val context: Context,
    private val prefs: CameraPrefs,
    private val profiler: DeviceProfiler,
    private val callbacks: SettingsChangeCallbacks
) {

    private val density = context.resources.displayMetrics.density
    private val bgExecutor = Executors.newSingleThreadExecutor()

    private fun dp(v: Int): Int = (v * density).roundToInt()

    fun populate(container: LinearLayout, activeProfile: CameraProfile?) {
        container.removeAllViews()

        // 1. PHOTO SHUTTER & HDR
        addSectionHeader(container, "PHOTO & FAST SHUTTER")

        addToggleRow(
            container = container,
            title = "Auto Night Processing (MFNR)",
            subtitle = "Automatically aligns & merges multi-frame bursts in low light (AUTO Photo only; never runs in FAST mode).",
            checked = prefs.nightMfnrEnabled
        ) { enabled ->
            prefs.nightMfnrEnabled = enabled
            callbacks.onSessionConfigChanged()
            callbacks.onOverlayPrefsChanged()
        }

        addChipSelectorRow(
            container = container,
            title = "Night Auto-Trigger ISO",
            subtitle = "Automatically enables multi-frame noise cleanup & night tone boost above this ISO.",
            options = listOf(
                400 to "ISO 400+",
                600 to "ISO 600+",
                800 to "ISO 800+",
                1200 to "ISO 1200+"
            ),
            selected = prefs.nightMfnrIsoThreshold
        ) { iso ->
            prefs.nightMfnrIsoThreshold = iso
            callbacks.onOverlayPrefsChanged()
        }

        addChipSelectorRow(
            container = container,
            title = "Night Burst Frame Count",
            subtitle = "5 frames cuts noise ~2.2x with fast capture; 6 frames yields cleanest dark shadows.",
            options = listOf(
                4 to "4 Frames (Fast)",
                5 to "5 Frames",
                6 to "6 Frames (Cleanest)"
            ),
            selected = prefs.nightMfnrFrames
        ) { count ->
            prefs.nightMfnrFrames = count
        }

        addToggleRow(
            container = container,
            title = "HDR Mode",
            subtitle = "Off by default for instant zero-lag shots. Uses 3-frame fusion or HAL HDR when enabled.",
            checked = prefs.hdrEnabled
        ) { enabled ->
            prefs.hdrEnabled = enabled
            callbacks.onSessionConfigChanged()
            callbacks.onOverlayPrefsChanged()
        }

        addChipSelectorRow(
            container = container,
            title = "HDR Engine",
            subtitle = "Hardware HAL HDR vs SwiftCam 3-frame deghosted exposure fusion.",
            options = listOf(
                HdrEngine.AUTO_BEST to "Auto Best",
                HdrEngine.FUSION_3FRAME to "3-Frame Fusion"
            ),
            selected = prefs.hdrEngine
        ) { selected ->
            prefs.hdrEngine = selected
            callbacks.onStatusToast(selected.label)
        }

        addChipSelectorRow(
            container = container,
            title = "Fast Mode Shutter Ceiling",
            subtitle = "Max exposure time in FAST mode before boosting ISO to freeze motion.",
            options = listOf(
                8_000_000L to "1/125s",
                5_000_000L to "1/200s",
                3_125_000L to "1/320s",
                2_000_000L to "1/500s"
            ),
            selected = prefs.fastShutterCeilingNs
        ) { ns ->
            prefs.fastShutterCeilingNs = ns
            callbacks.onOverlayPrefsChanged()
        }

        addChipSelectorRow(
            container = container,
            title = "Fast Mode Max ISO",
            subtitle = "Caps noise in dim rooms; relaxes shutter slightly only if light drops below max ISO.",
            options = listOf(
                800 to "ISO 800",
                1600 to "ISO 1600",
                3200 to "ISO 3200"
            ),
            selected = prefs.fastMaxIso
        ) { iso ->
            prefs.fastMaxIso = iso
            callbacks.onOverlayPrefsChanged()
        }

        addChipSelectorRow(
            container = container,
            title = "ISP Processing Profile",
            subtitle = "Natural adapts NR in night light; Clean NR smooths dark shadows; Minimal NR keeps raw grain.",
            options = listOf(
                QualityProfile.CRISP_NATURAL to "Natural",
                QualityProfile.HIGH_DENOISE to "Clean NR",
                QualityProfile.RAW_GRAIN to "Minimal NR"
            ),
            selected = prefs.qualityProfile
        ) { q ->
            prefs.qualityProfile = q
            callbacks.onStatusToast(q.label)
        }

        val sizeOptions = buildPhotoSizeOptions(activeProfile)
        val currentSizeKey = if (sizeOptions.any { it.first == prefs.photoSizeKey }) {
            prefs.photoSizeKey
        } else {
            "AUTO_BINNED"
        }
        val hasYuvHd = activeProfile?.getHighResYuvFallbackSize() != null
        addChipSelectorRow(
            container = container,
            title = "Photo Resolution",
            subtitle = if (hasYuvHd) {
                "Binned JPEG gives instant zero-lag capture; YUV HD unlocks higher native YUV sensor pixels."
            } else {
                "Native 4:3 binned readout gives optimal speed, dynamic range & low-light SNR."
            },
            options = sizeOptions,
            selected = currentSizeKey
        ) { key ->
            prefs.photoSizeKey = key
            callbacks.onSessionConfigChanged()
        }

        val rawSupported = activeProfile?.supportsRaw == true
        addToggleRow(
            container = container,
            title = "Save RAW DNG + JPEG",
            subtitle = if (rawSupported) {
                "Saves uncompressed 10-bit Bayer DNG alongside JPEG when HDR is off."
            } else {
                "Active sensor HAL does not expose RAW capability."
            },
            checked = prefs.saveRawDng && rawSupported,
            enabled = rawSupported
        ) { enabled ->
            prefs.saveRawDng = enabled
            callbacks.onSessionConfigChanged()
        }

        // 2. VIDEO RECORDER
        addSectionHeader(container, "VIDEO RECORDER (ZERO-LAG)")

        val videoResOptions = buildVideoSizeOptions(activeProfile)
        val currentVideoKey = "${prefs.videoWidth}x${prefs.videoHeight}"
        val matchedVideoKey = if (videoResOptions.any { it.first == currentVideoKey }) {
            currentVideoKey
        } else {
            videoResOptions.first().first
        }
        addChipSelectorRow(
            container = container,
            title = "Video Resolution",
            subtitle = "Direct Hardware MediaCodec Surface streaming via pre-warmed persistent surface.",
            options = videoResOptions,
            selected = matchedVideoKey
        ) { key ->
            val parts = key.split("x")
            if (parts.size == 2) {
                val w = parts[0].toIntOrNull()
                val h = parts[1].toIntOrNull()
                if (w != null && h != null) {
                    prefs.videoWidth = w
                    prefs.videoHeight = h
                    callbacks.onSessionConfigChanged()
                }
            }
        }

        val fpsOptions = mutableListOf(30 to "30 fps")
        if (activeProfile?.best60FpsRange != null) {
            fpsOptions.add(60 to "60 fps")
        } else {
            fpsOptions.add(60 to "60 fps (HAL N/A)")
        }
        addChipSelectorRow(
            container = container,
            title = "Target Frame Rate",
            subtitle = if (activeProfile?.best60FpsRange != null) {
                "Steady frame-rate lock to eliminate indoor exposure frame drops."
            } else {
                "This sensor HAL exposes up to 30 fps for continuous recording."
            },
            options = fpsOptions,
            selected = if (activeProfile?.best60FpsRange != null) prefs.videoFps else 30,
            optionEnabledPredicate = { fps -> fps == 30 || activeProfile?.best60FpsRange != null }
        ) { fps ->
            if (fps == 60 && activeProfile?.best60FpsRange == null) {
                callbacks.onStatusToast("Sensor HAL supports up to 30 fps")
            } else {
                prefs.videoFps = fps
                callbacks.onSessionConfigChanged()
            }
        }

        addChipSelectorRow(
            container = container,
            title = "Video Codec",
            subtitle = "H.264 AVC maximizes gallery compatibility; HEVC saves ~35% storage.",
            options = listOf(
                VideoCodecOption.H264 to "H.264",
                VideoCodecOption.HEVC to "H.265 HEVC"
            ),
            selected = prefs.videoCodec
        ) { codec ->
            prefs.videoCodec = codec
            callbacks.onSessionConfigChanged()
        }

        addChipSelectorRow(
            container = container,
            title = "Video Bitrate",
            subtitle = "Higher bitrate preserves foliage & motion detail at 1080p.",
            options = listOf(
                12 to "12 Mbps",
                16 to "16 Mbps",
                24 to "24 Mbps"
            ),
            selected = prefs.videoBitrateMbps
        ) { mbps ->
            prefs.videoBitrateMbps = mbps
            callbacks.onSessionConfigChanged()
        }

        val eisSupported = activeProfile?.let {
            it.supportsVideoStabilization || it.supportsPreviewStabilization
        } ?: false
        addToggleRow(
            container = container,
            title = if (eisSupported) "Gyro Video Stabilization (EIS)" else "Gyro Video Stabilization (HAL N/A)",
            subtitle = if (eisSupported) {
                "Hardware gyro-based electronic stabilization during video recording."
            } else {
                "Sensor HAL on this device does not expose Camera2 EIS to 3rd-party apps."
            },
            checked = prefs.eisEnabled && eisSupported,
            enabled = eisSupported
        ) { enabled ->
            prefs.eisEnabled = enabled
            callbacks.onSessionConfigChanged()
        }

        addToggleRow(
            container = container,
            title = "Record Audio",
            subtitle = "AAC 48kHz / 192kbps camcorder mic capture.",
            checked = prefs.recordAudio
        ) { enabled ->
            prefs.recordAudio = enabled
            callbacks.onSessionConfigChanged()
        }

        // 3. VIEWFINDER & CONTROLS
        addSectionHeader(container, "VIEWFINDER & CONTROLS")

        val galleryOptions = buildGalleryOptions()
        val selectedGallery = if (galleryOptions.any { it.first == prefs.galleryApp }) {
            prefs.galleryApp
        } else {
            GalleryAppOption.AUTO
        }
        addChipSelectorRow(
            container = container,
            title = "Preferred Gallery App",
            subtitle = "Pin Google Photos or Vivo Album directly so opening captures skips 'Open with' prompts.",
            options = galleryOptions,
            selected = selectedGallery
        ) { chosen ->
            prefs.galleryApp = chosen
            callbacks.onStatusToast("Viewer: ${chosen.label}")
        }

        addToggleRow(
            container = container,
            title = "3x3 Composition Grid",
            subtitle = "Rule-of-thirds overlay guides.",
            checked = prefs.gridEnabled
        ) { enabled ->
            prefs.gridEnabled = enabled
            callbacks.onOverlayPrefsChanged()
        }

        addToggleRow(
            container = container,
            title = "Horizon Tilt Level",
            subtitle = "Uses hardware gravity sensor when toggled on (zero idle drain when off).",
            checked = prefs.levelEnabled
        ) { enabled ->
            prefs.levelEnabled = enabled
            callbacks.onOverlayPrefsChanged()
        }

        addToggleRow(
            container = container,
            title = "Live Exposure Telemetry",
            subtitle = "Shows active Shutter Speed, ISO & resolution pill.",
            checked = prefs.telemetryEnabled
        ) { enabled ->
            prefs.telemetryEnabled = enabled
            callbacks.onOverlayPrefsChanged()
        }

        addToggleRow(
            container = container,
            title = "Shutter Sound",
            subtitle = "Play crisp system shutter click on capture.",
            checked = prefs.shutterSound
        ) { enabled ->
            prefs.shutterSound = enabled
        }

        if (profiler.getRearCameraCount() > 1) {
            addToggleRow(
                container = container,
                title = "Include Auxiliary Rear Lenses",
                subtitle = "Keep off to flip directly between Main & Front cameras.",
                checked = prefs.showExtraLenses
            ) { enabled ->
                prefs.showExtraLenses = enabled
                callbacks.onCameraListChanged()
            }
        }

        addChipSelectorRow(
            container = container,
            title = "Volume Buttons",
            subtitle = "Hardware button shortcut while camera is active.",
            options = listOf(
                VolumeKeyAction.SHUTTER to "Shutter",
                VolumeKeyAction.ZOOM to "Zoom",
                VolumeKeyAction.SYSTEM to "Volume"
            ),
            selected = prefs.volumeKeyAction
        ) { action ->
            prefs.volumeKeyAction = action
        }

        // 4. ZERO-CACHE STORAGE HYGIENE
        addSectionHeader(container, "ZERO-CACHE ENGINE")
        addCacheStatusCard(container)

        // 5. CAMERA2 HAL DIAGNOSTICS
        addSectionHeader(container, "CAMERA2 HAL DIAGNOSTICS")
        addDiagnosticsCard(container)
    }

    private fun buildGalleryOptions(): List<Pair<GalleryAppOption, String>> {
        val list = mutableListOf<Pair<GalleryAppOption, String>>()
        list.add(GalleryAppOption.AUTO to GalleryAppOption.AUTO.label)
        GalleryAppOption.entries.forEach { opt ->
            val pkg = opt.packageName ?: return@forEach
            val installed = runCatching {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(pkg, 0)
                true
            }.getOrDefault(false)
            if (installed) {
                list.add(opt to opt.label)
            }
        }
        return list
    }

    private fun buildPhotoSizeOptions(profile: CameraProfile?): List<Pair<String, String>> {
        val list = mutableListOf<Pair<String, String>>()
        val binned = profile?.defaultBinnedPhotoSize ?: Size(4000, 3000)
        val binnedMp = ((binned.width * binned.height) / 1_000_000.0).roundToInt()
        list.add("AUTO_BINNED" to "${binnedMp}MP Fast (4:3)")

        val sizes = profile?.jpegSizes ?: return list
        val maxRes = sizes.firstOrNull()
        if (maxRes != null && maxRes.width * maxRes.height > binned.width * binned.height * 1.6) {
            val mp = ((maxRes.width * maxRes.height) / 1_000_000.0).roundToInt()
            list.add("${maxRes.width}x${maxRes.height}" to "${mp}MP Full")
        }

        val yuvHd = profile.getHighResYuvFallbackSize()
        if (yuvHd != null) {
            val yuvMp = ((yuvHd.width * yuvHd.height) / 1_000_000.0).roundToInt()
            list.add("YUV_${yuvHd.width}x${yuvHd.height}" to "${yuvMp}MP YUV HD")
        }

        val wide16x9 = sizes.firstOrNull { s ->
            val ratio = s.width.toDouble() / s.height.toDouble()
            kotlin.math.abs(ratio - (16.0 / 9.0)) < 0.08 && s.width <= 4608
        }
        if (wide16x9 != null) {
            val mp = ((wide16x9.width * wide16x9.height) / 1_000_000.0).roundToInt().coerceAtLeast(1)
            val key = "${wide16x9.width}x${wide16x9.height}"
            if (list.none { it.first == key }) {
                list.add(key to "${mp}MP 16:9")
            }
        }
        return list
    }

    private fun buildVideoSizeOptions(profile: CameraProfile?): List<Pair<String, String>> {
        val sizes = profile?.videoSizes.orEmpty()
        val list = mutableListOf<Pair<String, String>>()
        val fhd = sizes.firstOrNull { it.width == 1920 && it.height == 1080 }
        val hd = sizes.firstOrNull { it.width == 1280 && it.height == 720 }
        if (fhd != null || sizes.isEmpty()) list.add("1920x1080" to "1080p FHD")
        if (hd != null || sizes.isEmpty()) list.add("1280x720" to "720p HD")
        sizes.take(2).forEach { s ->
            val key = "${s.width}x${s.height}"
            if (list.none { it.first == key }) {
                list.add(key to "${s.height}p")
            }
        }
        return list
    }

    private fun addSectionHeader(parent: LinearLayout, text: String) {
        val tv = TextView(context).apply {
            this.text = text
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(context.getColor(R.color.accent_amber))
            letterSpacing = 0.08f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(16)
                bottomMargin = dp(6)
            }
        }
        parent.addView(tv)
    }

    private fun createCardLayout(): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
        }
    }

    private fun addToggleRow(
        container: LinearLayout,
        title: String,
        subtitle: String,
        checked: Boolean,
        enabled: Boolean = true,
        onChanged: (Boolean) -> Unit
    ) {
        val card = createCardLayout().apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            alpha = if (enabled) 1f else 0.5f
        }

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12)
            }
        }

        textCol.addView(TextView(context).apply {
            text = title
            textSize = 14.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(context.getColor(R.color.text_primary))
        })

        textCol.addView(TextView(context).apply {
            text = subtitle
            textSize = 12f
            setTextColor(context.getColor(R.color.text_secondary))
            setPadding(0, dp(2), 0, 0)
        })

        @Suppress("UseSwitchCompatOrMaterialCode")
        val sw = Switch(context).apply {
            isChecked = checked
            isEnabled = enabled
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(context.getColor(R.color.accent_amber), Color.parseColor("#B0B0BA"))
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Color.parseColor("#66FFB300"), Color.parseColor("#33FFFFFF"))
            )
            setOnCheckedChangeListener { _, isChecked ->
                onChanged(isChecked)
            }
        }

        card.addView(textCol)
        card.addView(sw)
        card.setOnClickListener {
            if (enabled) sw.toggle()
        }
        container.addView(card)
    }

    private fun <T> addChipSelectorRow(
        container: LinearLayout,
        title: String,
        subtitle: String,
        options: List<Pair<T, String>>,
        selected: T,
        optionEnabledPredicate: (T) -> Boolean = { true },
        onSelected: (T) -> Unit
    ) {
        val card = createCardLayout()

        card.addView(TextView(context).apply {
            text = title
            textSize = 14.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(context.getColor(R.color.text_primary))
        })

        card.addView(TextView(context).apply {
            text = subtitle
            textSize = 12f
            setTextColor(context.getColor(R.color.text_secondary))
            setPadding(0, dp(2), 0, dp(10))
        })

        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        var currentSelected = selected
        val chipViews = mutableListOf<Pair<T, TextView>>()

        fun refreshChips() {
            chipViews.forEach { (value, tv) ->
                val isSel = value == currentSelected
                val isOptEnabled = optionEnabledPredicate(value)
                tv.setTextColor(
                    when {
                        !isOptEnabled -> Color.parseColor("#55A6A6B0")
                        isSel -> Color.BLACK
                        else -> context.getColor(R.color.text_primary)
                    }
                )
                if (isSel) {
                    tv.background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(16).toFloat()
                        setColor(context.getColor(R.color.accent_amber))
                    }
                } else {
                    tv.setBackgroundResource(R.drawable.bg_pill)
                }
            }
        }

        options.forEach { (value, label) ->
            val tv = TextView(context).apply {
                text = label
                textSize = 12.5f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(7), dp(12), dp(7))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = dp(8)
                }
                setOnClickListener {
                    if (!optionEnabledPredicate(value)) {
                        onSelected(value)
                        return@setOnClickListener
                    }
                    if (currentSelected != value) {
                        currentSelected = value
                        refreshChips()
                        onSelected(value)
                    }
                }
            }
            chipViews.add(value to tv)
            row.addView(tv)
        }

        refreshChips()
        scroll.addView(row)
        card.addView(scroll)
        container.addView(card)
    }

    private fun addCacheStatusCard(container: LinearLayout) {
        val card = createCardLayout()
        val app = context.applicationContext as? SwiftCamApp

        val txtSize = TextView(context).apply {
            val bytes = app?.computeAppCacheBytes() ?: 0L
            text = "Current App Cache: ${Formatter.formatShortFileSize(context, bytes)}"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(context.getColor(R.color.accent_green))
        }

        val txtDesc = TextView(context).apply {
            text = "Media streams directly into DCIM/SwiftCam via MediaStore with zero temporary disk buffers or thumbnail caches."
            textSize = 12f
            setTextColor(context.getColor(R.color.text_secondary))
            setPadding(0, dp(4), 0, dp(10))
        }

        val btnClear = Button(context).apply {
            text = "Purge Residual Cache & Orphan Pending Media"
            textSize = 12.5f
            isAllCaps = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(context.getColor(R.color.accent_amber))
            setBackgroundResource(R.drawable.bg_pill)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener {
                bgExecutor.execute {
                    val freed = app?.clearTransientCaches() ?: 0L
                    MediaStorage.sweepOrphanPendingMedia(context)
                    val remaining = app?.computeAppCacheBytes() ?: 0L
                    post {
                        txtSize.text = "Current App Cache: ${Formatter.formatShortFileSize(context, remaining)}"
                        val label = Formatter.formatShortFileSize(context, freed)
                        callbacks.onStatusToast("Zero-cache verified ($label freed)")
                    }
                }
            }
        }

        card.addView(txtSize)
        card.addView(txtDesc)
        card.addView(btnClear)
        container.addView(card)
    }

    private fun addDiagnosticsCard(container: LinearLayout) {
        val card = createCardLayout()
        val tv = TextView(context).apply {
            text = profiler.buildDiagnosticsSummary()
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#D6D6DF"))
            setLineSpacing(dp(2).toFloat(), 1.0f)
        }
        card.addView(tv)
        container.addView(card)
    }
}
