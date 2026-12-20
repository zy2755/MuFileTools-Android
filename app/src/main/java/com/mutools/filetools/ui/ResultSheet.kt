package com.mutools.filetools.ui

import android.content.res.ColorStateList
import android.net.Uri
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.mutools.filetools.R
import com.mutools.filetools.databinding.ViewResultSheetBinding

/** 五个工具页共用的「处理完成」底部面板控制器。 */
class ResultSheet(
    private val activity: AppCompatActivity,
    private val binding: ViewResultSheetBinding,
    private val onShare: (List<Pair<Uri, String>>) -> Unit,
) {
    private var outputs: List<Pair<Uri, String>> = emptyList()

    init {
        binding.viewResultScrim.setOnClickListener { dismiss() }
        binding.btnResultContinue.setOnClickListener { dismiss() }
        binding.btnResultShare.setOnClickListener {
            if (outputs.isNotEmpty()) onShare(outputs)
        }
    }

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    fun show(subtitle: String, items: List<Pair<Uri, String>>, outDir: String?) {
        if (items.isEmpty()) return
        outputs = items
        binding.txtResultSubtitle.text = subtitle
        binding.listResultOutputs.removeAllViews()
        val maxRows = 5
        items.take(maxRows).forEachIndexed { i, item ->
            if (i > 0) {
                binding.listResultOutputs.addView(View(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, dp(1)
                    )
                    setBackgroundColor(ContextCompat.getColor(activity, R.color.border))
                })
            }
            binding.listResultOutputs.addView(fileRow(item.second))
        }
        if (items.size > maxRows) {
            binding.txtResultMore.text =
                activity.getString(R.string.pdf_sheet_more, items.size - maxRows)
            binding.txtResultMore.visibility = View.VISIBLE
        } else {
            binding.txtResultMore.visibility = View.GONE
        }
        if (outDir.isNullOrBlank()) {
            binding.rowResultOutDir.visibility = View.GONE
        } else {
            binding.rowResultOutDir.visibility = View.VISIBLE
            binding.txtResultOutDir.text = outDir
        }
        binding.viewResultScrim.visibility = View.VISIBLE
        binding.sheetResult.visibility = View.VISIBLE
    }

    fun dismiss(): Boolean {
        if (binding.sheetResult.visibility != View.VISIBLE) return false
        binding.sheetResult.visibility = View.GONE
        binding.viewResultScrim.visibility = View.GONE
        return true
    }

    private fun fileRow(name: String): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(7), 0, dp(7))
        }
        val wrap = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
            background = ContextCompat.getDrawable(activity, R.drawable.bg_tile_small)
        }
        wrap.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_file)
            imageTintList = ColorStateList.valueOf(ContextCompat.getColor(activity, R.color.tile_red))
            layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
        })
        row.addView(wrap)
        row.addView(TextView(activity).apply {
            text = name
            setTextColor(ContextCompat.getColor(activity, R.color.text))
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(10) }
        })
        return row
    }
}
