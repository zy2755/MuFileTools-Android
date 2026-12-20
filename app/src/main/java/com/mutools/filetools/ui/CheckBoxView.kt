package com.mutools.filetools.ui

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.CompoundButton
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.content.ContextCompat
import com.mutools.filetools.R

/**
 * 统一的复选框控件：未选中是描边圆角方框，选中是强调色实心方框 + 白色对勾。
 * 默认整行可点切换；布局里显式写 android:clickable="false" 时只作状态角标展示。
 */
class CheckBoxView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatTextView(context, attrs, defStyleAttr) {
    private var checkedState = false
    private var changeListener: CompoundButton.OnCheckedChangeListener? = null

    var isChecked: Boolean
        get() = checkedState
        set(value) {
            if (checkedState == value) return
            checkedState = value
            refreshDrawable()
            changeListener?.onCheckedChanged(null, value)
        }

    init {
        val a = context.obtainStyledAttributes(attrs, intArrayOf(android.R.attr.checked))
        checkedState = a.getBoolean(0, false)
        a.recycle()

        val clickableByDefault = attrs?.getAttributeBooleanValue(ANDROID_NS, "clickable", true) ?: true
        val focusableByDefault = attrs?.getAttributeBooleanValue(ANDROID_NS, "focusable", true) ?: true
        gravity = Gravity.CENTER_VERTICAL
        setCompoundDrawablePadding(dp(8))
        if (clickableByDefault) {
            minHeight = dp(36)
            setPadding(paddingLeft, dp(4), paddingRight, dp(4))
            isClickable = true
            isFocusable = focusableByDefault
            setOnClickListener { isChecked = !checkedState }
        } else {
            isClickable = false
            isFocusable = false
        }
        refreshDrawable()
    }

    fun setOnCheckedChangeListener(listener: CompoundButton.OnCheckedChangeListener?) {
        changeListener = listener
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        alpha = if (enabled) 1f else 0.45f
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isCheckable = true
        info.isChecked = checkedState
    }

    private fun refreshDrawable() {
        val d = ContextCompat.getDrawable(
            context,
            if (checkedState) R.drawable.ic_checkbox_on else R.drawable.ic_checkbox_off
        ) ?: return
        val size = dp(20)
        d.setBounds(0, 0, size, size)
        setCompoundDrawablesRelative(d, null, null, null)
    }

    private fun dp(v: Int): Int =
        (v * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    companion object {
        private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    }
}
