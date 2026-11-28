package dhp.thl.tpl.ndv.ui.recents

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.graphics.shapes.CornerRounding
import androidx.graphics.shapes.RoundedPolygon
import androidx.graphics.shapes.star
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import com.kieronquinn.monetcompat.extensions.views.enableStretchOverscroll
import dhp.thl.tpl.ndv.BaseActivity
import dhp.thl.tpl.ndv.PolygonDrawable
import dhp.thl.tpl.ndv.R
import dhp.thl.tpl.ndv.StickerAdapter
import dhp.thl.tpl.ndv.data.StickerListItem
import dhp.thl.tpl.ndv.data.StickerRepository
import dhp.thl.tpl.ndv.databinding.FragmentRecentsBinding
import dhp.thl.tpl.ndv.domain.BatchActions
import dhp.thl.tpl.ndv.ui.theme.ExpressiveMotion
import dhp.thl.tpl.ndv.ui.theme.ExpressivePalette
import dhp.thl.tpl.ndv.ui.theme.ExpressiveThemeManager
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.io.File

/**
 * Dedicated Recents Screen Fragment displaying chronological date-grouped sticker history
 * alongside a 12-sided scalloped M3 Expressive empty state and multi-select Export/Delete.
 */
class RecentsFragment : Fragment() {

    private var _binding: FragmentRecentsBinding? = null
    private val binding get() = _binding!!

    private lateinit var recentsAdapter: StickerAdapter
    private lateinit var batch: BatchActions

    private var selecting = false
    private val selected = LinkedHashSet<String>()

    private val sunny12Sided = RoundedPolygon.star(
        numVerticesPerRadius = 12,
        innerRadius = 0.84f,
        rounding = CornerRounding(0.18f)
    )

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentRecentsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val listener = requireActivity() as StickerAdapter.StickerListener
        recentsAdapter = StickerAdapter(listener)
        recentsAdapter.onToggleSelect = { file -> toggleSelection(file) }
        batch = BatchActions(requireActivity() as BaseActivity)

        val widthDp = resources.configuration.screenWidthDp.takeIf { it > 0 }
            ?: (resources.displayMetrics.widthPixels / resources.displayMetrics.density).toInt()
        val columns = (widthDp / 116f).toInt().coerceAtLeast(3)
        binding.recyclerRecents.layoutManager = GridLayoutManager(requireContext(), columns).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int {
                    return if (recentsAdapter.getItemViewType(position) == StickerAdapter.VIEW_TYPE_HEADER) {
                        columns
                    } else {
                        1
                    }
                }
            }
        }
        binding.recyclerRecents.adapter = recentsAdapter
        binding.recyclerRecents.itemAnimator = null
        binding.recyclerRecents.enableStretchOverscroll()

        if (savedInstanceState != null) {
            selecting = savedInstanceState.getBoolean("recents_selecting", false)
            savedInstanceState.getStringArrayList("recents_selected")?.let {
                selected.clear()
                selected.addAll(it)
            }
            if (selecting) applySelectionState()
        }

        setupSelectionActions()
        ViewCompat.setOnApplyWindowInsetsListener(binding.selectionActions) { v, insets ->
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            val lp = v.layoutParams as FrameLayout.LayoutParams
            val targetBottom = navBottom + (16 * resources.displayMetrics.density).toInt()
            if (lp.bottomMargin != targetBottom) {
                lp.bottomMargin = targetBottom
                v.layoutParams = lp
            }
            insets
        }
        applyPalette(ExpressiveThemeManager.resolvePalette(requireContext()))

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(
                        StickerRepository.recentItems,
                        StickerRepository.isRecentsLoaded
                    ) { items, isLoaded -> items to isLoaded }
                        .collect { (items, isLoaded) ->
                            recentsAdapter.submitList(items)
                            dropSelectionOfMissing(items)
                            val showEmpty = isLoaded && items.isEmpty()
                            val wasVisible = binding.emptyRecentsLayout.visibility == View.VISIBLE
                            binding.emptyRecentsLayout.visibility = if (showEmpty) View.VISIBLE else View.GONE
                            if (showEmpty && !wasVisible) {
                                ExpressiveMotion.springPopIn(binding.imgEmptyRecents, initialScale = 0.80f)
                            }
                        }
                }
                launch {
                    StickerRepository.bottomScrollPaddingPx.collect { bottomPad ->
                        if (bottomPad > 0) {
                            binding.recyclerRecents.updatePadding(bottom = bottomPad)
                        }
                    }
                }
            }
        }
    }

    fun isSelecting(): Boolean = selecting

    fun startSelectionMode() {
        selecting = true
        selected.clear()
        applySelectionState()
    }

    fun exitSelection() {
        selecting = false
        selected.clear()
        applySelectionState()
    }

    private fun toggleSelection(file: File) {
        if (!selected.remove(file.absolutePath)) selected.add(file.absolutePath)
        applySelectionState()
    }

    private fun dropSelectionOfMissing(items: List<StickerListItem>) {
        if (!selecting) return
        val present = items.filterIsInstance<StickerListItem.Sticker>().map { it.file.absolutePath }.toSet()
        if (selected.retainAll(present)) {
            applySelectionState()
        }
    }

    private fun selectedFiles(): List<File> =
        selected.map { File(it) }.filter { it.exists() }

    private fun setupSelectionActions() {
        val b = binding
        b.btnSelectClose.setOnClickListener { exitSelection() }
        b.btnSelectAll.setOnClickListener {
            val all = recentsAdapter.currentList
                .filterIsInstance<StickerListItem.Sticker>()
                .map { it.file.absolutePath }
            selected.addAll(all)
            applySelectionState()
        }
        b.actExport.setOnClickListener {
            val files = selectedFiles()
            if (files.isEmpty()) return@setOnClickListener
            batch.exportToGallery(files) { exitSelection() }
        }
        b.actDelete.setOnClickListener {
            val files = selectedFiles()
            if (files.isEmpty()) return@setOnClickListener
            batch.delete(files) { exitSelection() }
        }
    }

    private fun applySelectionState() {
        val b = _binding ?: return
        val selectedNames = selected.map { File(it).name }.toSet()
        recentsAdapter.setSelection(selecting, selectedNames)
        b.selectionBar.visibility = if (selecting) View.VISIBLE else View.GONE
        b.selectionActions.visibility = if (selecting) View.VISIBLE else View.GONE
        b.selectionActions.alpha = if (selected.isEmpty()) 0.55f else 1f
        b.txtSelectionCount.text = getString(R.string.selection_count, selected.size)
        b.recyclerRecents.updatePadding(
            top = if (selecting) (62 * resources.displayMetrics.density).toInt() else (4 * resources.displayMetrics.density).toInt()
        )

        activity?.findViewById<View>(R.id.floatingBottomRow)?.visibility =
            if (selecting) View.INVISIBLE else View.VISIBLE
        activity?.findViewById<View>(R.id.btnChoose)?.visibility =
            if (!selecting && StickerRepository.recentCount.value > 0) View.VISIBLE else View.GONE
    }

    fun applyPalette(palette: ExpressivePalette) {
        val b = _binding ?: return
        recentsAdapter.updatePalette(palette)

        b.imgEmptyRecents.background = PolygonDrawable(sunny12Sided, palette.secondaryContainer)
        b.imgEmptyRecents.setColorFilter(palette.onSecondaryContainer)
        b.txtEmptyRecentsTitle.setTextColor(palette.onSurface)
        b.txtEmptyRecentsSubtitle.setTextColor(palette.onSurfaceVariant)

        b.selectionBar.setCardBackgroundColor(palette.surfaceContainerHigh)
        b.btnSelectClose.setColorFilter(palette.onSurface)
        b.txtSelectionCount.setTextColor(palette.onSurface)
        b.btnSelectAll.setTextColor(palette.primary)
        b.selectionActions.setCardBackgroundColor(palette.surfaceContainerHigh)
        b.imgActExport.setColorFilter(palette.onSurface)
        b.txtActExport.setTextColor(palette.onSurface)
        b.imgActDelete.setColorFilter(palette.error)
        b.txtActDelete.setTextColor(palette.error)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("recents_selecting", selecting)
        if (selected.isNotEmpty()) {
            outState.putStringArrayList("recents_selected", ArrayList(selected))
        }
    }

    override fun onDestroyView() {
        if (selecting) {
            activity?.findViewById<View>(R.id.floatingBottomRow)?.visibility = View.VISIBLE
        }
        super.onDestroyView()
        _binding = null
    }
}
