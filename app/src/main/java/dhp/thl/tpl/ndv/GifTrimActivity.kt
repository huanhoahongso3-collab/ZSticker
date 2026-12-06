package dhp.thl.tpl.ndv

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.SeekBar
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.material.slider.RangeSlider
import dhp.thl.tpl.ndv.databinding.ActivityGifTrimBinding
import dhp.thl.tpl.ndv.gif.GifPreview
import dhp.thl.tpl.ndv.gif.GifProcessor
import dhp.thl.tpl.ndv.ui.EdgeToEdgeCompat
import dhp.thl.tpl.ndv.ui.theme.ExpressiveMotion
import dhp.thl.tpl.ndv.ui.theme.ExpressivePalette
import dhp.thl.tpl.ndv.ui.theme.ExpressiveThemeManager
import java.io.File
import kotlin.concurrent.thread

/**
 * Trims an existing GIF sticker by time range: plays the selected loop in real time with a
 * Material 3 RangeSlider for start/end bounds and a timeline scrubber, then saves the trimmed
 * frames as a new GIF sticker.
 */
class GifTrimActivity : BaseActivity() {

    private lateinit var binding: ActivityGifTrimBinding
    private lateinit var source: File
    private var preview: GifPreview? = null

    private val handler = Handler(Looper.getMainLooper())
    private var index = 0
    private var playing = false
    private var wasPlayingBeforePause = false
    private var resumeAfterScrub = false

    private var startMs = 0
    private var endMs = 0
    private var startIndex = 0
    private var endIndex = 0

    private val tick = object : Runnable {
        override fun run() {
            val p = preview ?: return
            if (!playing) return
            val next = index + 1
            index = if (next > endIndex || next < startIndex) startIndex else next
            showFrame(index, updateSeek = true)
            handler.postDelayed(this, p.delaysMs[index].coerceAtLeast(20).toLong())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        EdgeToEdgeCompat.enable(this)
        binding = ActivityGifTrimBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.trimRoot) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            insets
        }

        val name = intent.getStringExtra(EXTRA_GIF_NAME)
        source = File(filesDir, name ?: "")
        if (name == null || !source.exists()) {
            finish()
            return
        }

        applyStyle()
        ExpressiveMotion.attachPressSpring(binding.btnBack, 0.90f)
        binding.btnBack.setOnClickListener { finish() }
        binding.btnPlay.setOnClickListener { if (playing) pause() else play() }
        binding.btnSave.setOnClickListener { save() }

        binding.seekTimeline.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser && preview != null) {
                    index = progress
                    showFrame(index, updateSeek = false)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {
                resumeAfterScrub = playing
                pause()
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                if (resumeAfterScrub) play()
            }
        })

        binding.rangeSlider.addOnSliderTouchListener(object : RangeSlider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: RangeSlider) {
                resumeAfterScrub = playing
                pause()
            }

            override fun onStopTrackingTouch(slider: RangeSlider) {
                if (resumeAfterScrub) play()
            }
        })

        binding.rangeSlider.addOnChangeListener { slider, value, fromUser ->
            if (!fromUser) return@addOnChangeListener
            val p = preview ?: return@addOnChangeListener
            val values = slider.values
            if (values.size < 2) return@addOnChangeListener

            val newStart = values[0].toInt().coerceIn(0, p.totalMs)
            val newEnd = values[1].toInt().coerceIn(newStart, p.totalMs)
            val movedStart = kotlin.math.abs(value - values[0]) <= kotlin.math.abs(value - values[1])

            startMs = newStart
            endMs = newEnd
            updateIndexBounds(p)
            updateRangeLabels(p)

            index = if (movedStart) startIndex else endIndex
            showFrame(index, updateSeek = true)
        }

        thread {
            val loaded = GifPreview.load(source)
            runOnUiThread {
                if (isDestroyed) {
                    loaded?.recycle()
                    return@runOnUiThread
                }
                if (loaded == null) {
                    ToastUtils.showToast(this, getString(R.string.crop_load_failed))
                    finish()
                } else {
                    onPreviewLoaded(loaded)
                }
            }
        }
    }

    private fun onPreviewLoaded(loaded: GifPreview) {
        preview = loaded
        binding.loading.visibility = View.GONE
        binding.seekTimeline.max = loaded.frames.size - 1
        binding.seekTimeline.isEnabled = loaded.frames.size > 1
        setPlayEnabled(loaded.frames.size > 1)
        binding.btnSave.isEnabled = true

        startMs = 0
        endMs = loaded.totalMs
        startIndex = 0
        endIndex = loaded.frames.lastIndex

        val maxMs = loaded.totalMs.coerceAtLeast(100).toFloat()
        binding.rangeSlider.valueFrom = 0f
        binding.rangeSlider.valueTo = maxMs
        binding.rangeSlider.setMinSeparationValue(0f)
        binding.rangeSlider.values = listOf(0f, maxMs)
        binding.rangeSlider.setMinSeparationValue(if (maxMs >= 200f) 100f else 0f)
        binding.rangeSlider.isEnabled = loaded.frames.size > 1

        updateRangeLabels(loaded)
        showFrame(0, updateSeek = true)
        if (loaded.frames.size > 1) play()
    }

    private fun updateIndexBounds(p: GifPreview) {
        var sIdx = 0
        var eIdx = p.frames.lastIndex
        for (i in p.frames.indices) {
            val fStart = p.startOf(i)
            val fEnd = fStart + p.delaysMs[i]
            if (fEnd > startMs) {
                sIdx = i
                break
            }
        }
        for (i in p.frames.indices.reversed()) {
            val fStart = p.startOf(i)
            if (fStart < endMs) {
                eIdx = i
                break
            }
        }
        startIndex = sIdx.coerceIn(0, p.frames.lastIndex)
        endIndex = eIdx.coerceIn(startIndex, p.frames.lastIndex)
    }

    private fun updateRangeLabels(p: GifPreview) {
        binding.txtRange.text = String.format("%.1fs — %.1fs", startMs / 1000f, endMs / 1000f)
        val clipMs = (endMs - startMs).coerceAtLeast(0)
        binding.txtClipDuration.text = String.format("%.1fs / %.1fs", clipMs / 1000f, p.totalMs / 1000f)
    }

    private fun setPlayEnabled(enabled: Boolean) {
        binding.btnPlay.isEnabled = enabled
        binding.btnPlay.isClickable = enabled
        binding.btnPlay.alpha = if (enabled) 1f else 0.4f
    }

    private fun showFrame(i: Int, updateSeek: Boolean) {
        val p = preview ?: return
        val clamped = i.coerceIn(0, p.frames.lastIndex)
        binding.imgPreview.setImageBitmap(p.frames[clamped])
        if (updateSeek) binding.seekTimeline.progress = clamped
        binding.txtTime.text = String.format(
            "%.1f / %.1f s", p.startOf(clamped) / 1000f, p.totalMs / 1000f
        )
    }

    private fun play() {
        val p = preview ?: return
        if (playing || p.frames.size <= 1) return
        if (index < startIndex || index > endIndex) index = startIndex
        playing = true
        binding.imgPlay.setImageResource(R.drawable.ic_pause)
        binding.btnPlay.contentDescription = getString(R.string.crop_pause)
        handler.postDelayed(tick, p.delaysMs[index].coerceAtLeast(20).toLong())
    }

    private fun pause() {
        playing = false
        handler.removeCallbacks(tick)
        binding.imgPlay.setImageResource(R.drawable.ic_play)
        binding.btnPlay.contentDescription = getString(R.string.crop_play)
    }

    private fun save() {
        val p = preview ?: return
        pause()
        val progressDialog = ProgressDialog.newInstance(getString(R.string.crop_saving))
        progressDialog.showSafe(supportFragmentManager, "gif_trim_save")
        binding.btnSave.isEnabled = false

        val trimStart = if (startMs <= 20) 0 else startMs
        val trimEnd = if (endMs >= p.totalMs - 20) Int.MAX_VALUE else endMs

        thread {
            val target = File(filesDir, "zsticker_${System.currentTimeMillis()}.gif")
            val ok = GifProcessor.transform(
                src = source,
                dst = target,
                maxSide = MAX_OUTPUT_SIDE,
                crop = null,
                frameStep = 1,
                quality = 10,
                trimStartMs = trimStart,
                trimEndMs = trimEnd
            ) { progress -> runOnUiThread { progressDialog.updateProgress(progress) } }
            if (!ok) target.delete()
            runOnUiThread {
                progressDialog.dismissSafe()
                if (ok) {
                    setResult(RESULT_OK, Intent().putExtra(GifCropActivity.EXTRA_SAVED, true))
                    finish()
                } else {
                    binding.btnSave.isEnabled = true
                    ToastUtils.showToast(this, getString(R.string.failed))
                }
            }
        }
    }

    private fun applyStyle() {
        val palette: ExpressivePalette = ExpressiveThemeManager.resolvePalette(this)
        val insets = WindowCompat.getInsetsController(window, window.decorView)
        insets.isAppearanceLightStatusBars = !palette.isDark
        insets.isAppearanceLightNavigationBars = !palette.isDark

        binding.trimRoot.setBackgroundColor(palette.surface)
        binding.btnBack.setCardBackgroundColor(palette.secondaryContainer)
        binding.btnBack.strokeWidth = 0
        binding.imgBack.setColorFilter(palette.onSecondaryContainer)
        binding.txtHeaderTitle.setTextColor(palette.onSurface)

        binding.btnSave.backgroundTintList = ColorStateList.valueOf(palette.primary)
        binding.btnSave.setTextColor(palette.onPrimary)
        binding.btnSave.iconTint = ColorStateList.valueOf(palette.onPrimary)

        binding.btnPlay.setCardBackgroundColor(palette.primary)
        binding.imgPlay.setColorFilter(palette.onPrimary)
        setPlayEnabled(false)

        binding.seekTimeline.progressTintList = ColorStateList.valueOf(palette.primary)
        binding.seekTimeline.thumbTintList = ColorStateList.valueOf(palette.primary)
        binding.txtTime.setTextColor(palette.onSurfaceVariant)
        binding.txtRange.setTextColor(palette.onSurface)

        val badgeBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 999f
            setColor(ColorUtils.setAlphaComponent(palette.primary, 32))
        }
        binding.txtClipDuration.background = badgeBg
        binding.txtClipDuration.setTextColor(palette.primary)

        binding.rangeSlider.trackActiveTintList = ColorStateList.valueOf(palette.primary)
        binding.rangeSlider.trackInactiveTintList =
            ColorStateList.valueOf(ColorUtils.setAlphaComponent(palette.primary, 48))
        binding.rangeSlider.thumbTintList = ColorStateList.valueOf(palette.primary)
        binding.rangeSlider.haloTintList =
            ColorStateList.valueOf(ColorUtils.setAlphaComponent(palette.primary, 56))

        binding.loading.setIndicatorColor(palette.primary)
    }

    override fun onPause() {
        super.onPause()
        wasPlayingBeforePause = playing
        if (playing) pause()
    }

    override fun onResume() {
        super.onResume()
        if (wasPlayingBeforePause) {
            wasPlayingBeforePause = false
            play()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        preview?.recycle()
        preview = null
        super.onDestroy()
    }

    companion object {
        private const val MAX_OUTPUT_SIDE = 1024
        const val EXTRA_GIF_NAME = "gif_name"
    }
}
