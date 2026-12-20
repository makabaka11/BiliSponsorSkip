package com.retrsoft.bilisponsorskip

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

internal data class ServerDialogPalette(
    val surface: Int,
    val primaryText: Int,
    val secondaryText: Int,
    val accent: Int,
    val onAccent: Int,
    val presetBackground: Int,
    val presetText: Int,
    val presetBorder: Int,
) {
    companion object {
        fun fromDarkMode(dark: Boolean): ServerDialogPalette {
            val base = embeddedSettingsColors(dark)
            return ServerDialogPalette(
                surface = base.surface,
                primaryText = base.primaryText,
                secondaryText = base.secondaryText,
                accent = base.accent,
                onAccent = CategoryColors.foreground(base.accent),
                presetBackground = base.popupSurface,
                presetText = base.primaryText,
                presetBorder = 0x66000000 or (base.secondaryText and 0x00FFFFFF),
            )
        }
    }
}

/**
 * Host-style dialog used only by the injected Bilibili settings menu. Like the standalone MD3
 * dialog it avoids a ScrollView and keeps every control on screen by using compact single-line rows.
 */
internal fun showServerConnectionDialog(activity: Activity, current: String, onSave: (String) -> Unit) {
    val palette = ServerDialogPalette.fromDarkMode(isDarkDialogTheme(activity))
    val density = activity.resources.displayMetrics.density
    fun dp(value: Int): Int = (value * density + 0.5f).toInt()
    val body = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(palette.surface)
        setPadding(dp(20), dp(2), dp(20), dp(4))
    }
    body.addView(TextView(activity).apply {
        text = "选择预置地址或填写自定义服务器地址。可测试本机实际 HTTP API 请求耗时。"
        setTextColor(palette.primaryText)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setLineSpacing(0f, 1.05f)
        setPadding(0, 0, 0, dp(8))
    }, LinearLayout.LayoutParams(-1, -2))

    val input = EditText(activity).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        hint = "服务器地址"
        contentDescription = "服务器地址"
        setSingleLine(true)
        setText(ServerConnection.resolve(current))
        setTextColor(palette.primaryText)
        setHintTextColor(palette.secondaryText)
        backgroundTintList = ColorStateList.valueOf(palette.accent)
        setPadding(dp(4), dp(10), dp(4), dp(10))
    }
    val status = TextView(activity).apply {
        visibility = View.GONE
        setTextColor(palette.secondaryText)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(dp(4), dp(4), dp(4), 0)
    }
    fun compactButton(label: String): Button = Button(activity).apply {
        text = label
        isAllCaps = false
        maxLines = 1
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setTextColor(palette.presetText)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        if (Build.VERSION.SDK_INT >= 26) {
            setAutoSizeTextTypeUniformWithConfiguration(9, 14, 1, TypedValue.COMPLEX_UNIT_SP)
        } else {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        setTypeface(typeface, Typeface.NORMAL)
        includeFontPadding = false
        minHeight = dp(48)
        minimumHeight = dp(48)
        setPadding(dp(16), 0, dp(16), 0)
        stateListAnimator = null
        background = presetButtonBackground(palette, density)
    }
    ServerConnection.presets.forEach { (name, url) ->
        val preset = compactButton("$name · ${compactServerEndpoint(url)}").apply {
            setOnClickListener { input.setText(url) }
        }
        body.addView(preset, LinearLayout.LayoutParams(-1, dp(48)).apply { bottomMargin = dp(6) })
    }
    body.addView(input, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
    body.addView(status, LinearLayout.LayoutParams(-1, -2))

    var revision = 0
    input.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            revision++
            status.visibility = View.GONE
            status.text = ""
        }
        override fun afterTextChanged(s: Editable?) = Unit
    })

    val actions = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val reset = compactButton("恢复默认").apply {
        gravity = Gravity.CENTER
        minimumWidth = 0
        minWidth = 0
        setOnClickListener { input.setText(ServerConnection.DEFAULT_URL) }
    }
    val test = Button(activity).apply {
        text = "测试连通性与延迟"
        isAllCaps = false
        maxLines = 1
        gravity = Gravity.CENTER
        setTextColor(palette.onAccent)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        if (Build.VERSION.SDK_INT >= 26) {
            setAutoSizeTextTypeUniformWithConfiguration(9, 13, 1, TypedValue.COMPLEX_UNIT_SP)
        } else {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        setTypeface(typeface, Typeface.NORMAL)
        includeFontPadding = false
        backgroundTintList = ColorStateList.valueOf(palette.accent)
        minHeight = dp(48)
        minimumHeight = dp(48)
        setPadding(dp(12), 0, dp(12), 0)
        setOnClickListener { handleProbe(activity, input, status, this) { revision } }
    }
    actions.addView(reset, LinearLayout.LayoutParams(-2, dp(48)))
    actions.addView(test, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(8) })
    body.addView(actions, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(8) })

    val dialog = AlertDialog.Builder(activity)
        .setTitle("服务器连接")
        .setView(body)
        .setPositiveButton("保存", null)
        .setNegativeButton("取消", null)
        .create()
    dialog.setOnShowListener {
        styleServerDialogChrome(dialog, palette)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { dialog.dismiss() }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val raw = input.text.toString()
            if (ServerConnection.isRetiredPreset(raw)) {
                input.error = "该地址已停用，请改用地址 A 或地址 B"
                return@setOnClickListener
            }
            val normalized = ServerConnection.normalize(raw)
            if (normalized == null) input.error = "请输入有效的 HTTP/HTTPS 根地址，不含账号、查询参数或片段"
            else {
                onSave(normalized)
                dialog.dismiss()
            }
        }
    }
    dialog.show()
}

private fun styleServerDialogChrome(dialog: AlertDialog, palette: ServerDialogPalette) {
    val resources = dialog.context.resources
    listOf("parentPanel", "topPanel", "contentPanel", "customPanel", "buttonPanel").forEach { name ->
        val id = resources.getIdentifier(name, "id", "android")
        if (id != 0) dialog.findViewById<View>(id)?.setBackgroundColor(palette.surface)
    }
    val titleId = resources.getIdentifier("alertTitle", "id", "android")
    if (titleId != 0) dialog.findViewById<TextView>(titleId)?.setTextColor(palette.primaryText)
    listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL).forEach { which ->
        dialog.getButton(which)?.apply {
            setTextColor(palette.accent)
            isAllCaps = false
        }
    }
}

private fun presetButtonBackground(palette: ServerDialogPalette, density: Float): GradientDrawable = GradientDrawable().apply {
    shape = GradientDrawable.RECTANGLE
    cornerRadius = 12f * density
    setColor(palette.presetBackground)
    setStroke((1f * density + 0.5f).toInt().coerceAtLeast(1), palette.presetBorder)
}

private fun handleProbe(
    activity: Activity,
    input: EditText,
    status: TextView,
    test: Button,
    currentRevision: () -> Int,
) {
    val url = ServerConnection.normalize(input.text.toString())
    if (url == null) {
        input.error = "请输入有效的 HTTP/HTTPS 地址"
        return
    }
    input.error = null
    val testedRevision = currentRevision()
    test.isEnabled = false
    test.alpha = 0.55f
    status.visibility = View.VISIBLE
    status.setTextColor(paletteSecondary(activity))
    status.text = "正在请求 API…"
    Thread({
        val result = ServerConnection.probe(url)
        activity.runOnUiThread {
            if (!test.isAttachedToWindow || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
            test.isEnabled = true
            test.alpha = 1f
            if (currentRevision() == testedRevision) {
                val palette = ServerDialogPalette.fromDarkMode(isDarkDialogTheme(activity))
                status.visibility = View.VISIBLE
                status.text = if (result.available) "可用 · ${result.elapsedMs} ms（完整 HTTP 请求）"
                else "不可用 · ${result.message.take(160)}（耗时 ${result.elapsedMs} ms）"
                status.setTextColor(if (result.available) palette.accent else palette.primaryText)
            }
        }
    }, "BiliSponsorSkip-server-test").apply { isDaemon = true }.start()
}

private fun paletteSecondary(activity: Activity): Int =
    ServerDialogPalette.fromDarkMode(isDarkDialogTheme(activity)).secondaryText
