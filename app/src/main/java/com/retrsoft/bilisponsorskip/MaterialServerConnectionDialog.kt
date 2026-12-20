package com.retrsoft.bilisponsorskip

import android.app.Activity
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.TextViewCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/** Short endpoint label for compact preset buttons (the full URL is still written to the field). */
internal fun compactServerEndpoint(url: String): String = url.substringAfter("://", url).trimEnd('/')

/**
 * Standalone settings dialog built exclusively from Material 3 fields and buttons.
 * The content is deliberately compact and has no ScrollView: all presets, the custom address,
 * probe action and dialog confirmation buttons stay visible together on a phone screen.
 */
internal fun showMaterialServerConnectionDialog(activity: Activity, current: String, onSave: (String) -> Unit) {
    val palette = materialSettingsPalette(activity)
    val body = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(activity.colorDp(20), activity.colorDp(2), activity.colorDp(20), activity.colorDp(4))
    }
    body.addView(TextView(activity).apply {
        text = "选择预置地址或填写自定义服务器地址。可测试本机实际 HTTP API 请求耗时。"
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
        setTextColor(palette.onSurfaceVariant)
        setLineSpacing(0f, 1.05f)
        setPadding(0, 0, 0, activity.colorDp(8))
    })
    val inputLayout = TextInputLayout(activity).apply {
        hint = "服务器地址"
        setPadding(0, activity.colorDp(2), 0, 0)
    }
    val input = TextInputEditText(inputLayout.context).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        contentDescription = "服务器地址"
        isSingleLine = true
        setText(ServerConnection.resolve(current))
    }
    inputLayout.addView(input)
    ServerConnection.presets.forEach { (name, url) ->
        val preset = materialOutlinedButton(activity, "$name · ${compactServerEndpoint(url)}").apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setTextColor(palette.primary)
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 9, 14, 1, TypedValue.COMPLEX_UNIT_SP)
            isAllCaps = false
            maxLines = 1
            includeFontPadding = false
            minHeight = activity.colorDp(48)
            minimumHeight = activity.colorDp(48)
            setPadding(activity.colorDp(16), 0, activity.colorDp(16), 0)
            setOnClickListener {
                input.setText(url)
                inputLayout.error = null
            }
        }
        body.addView(preset, LinearLayout.LayoutParams(-1, activity.colorDp(48)).apply {
            bottomMargin = activity.colorDp(6)
        })
    }
    body.addView(inputLayout, LinearLayout.LayoutParams(-1, -2).apply {
        topMargin = activity.colorDp(2)
    })
    val status = TextView(activity).apply {
        visibility = View.GONE
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
        setTextColor(palette.onSurfaceVariant)
        setPadding(activity.colorDp(4), activity.colorDp(4), activity.colorDp(4), 0)
    }
    body.addView(status, LinearLayout.LayoutParams(-1, -2))

    var revision = 0
    input.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            revision++
            status.visibility = View.GONE
            status.text = ""
            inputLayout.error = null
        }
        override fun afterTextChanged(s: Editable?) = Unit
    })

    val actions = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val reset = materialOutlinedButton(activity, "恢复默认").apply {
        maxLines = 1
        TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 9, 13, 1, TypedValue.COMPLEX_UNIT_SP)
        minWidth = 0
        minimumWidth = 0
        setPadding(activity.colorDp(12), 0, activity.colorDp(12), 0)
        setOnClickListener {
            input.setText(ServerConnection.DEFAULT_URL)
            inputLayout.error = null
        }
    }
    val test = materialFilledButton(activity, "测试连通性与延迟").apply {
        maxLines = 1
        TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 9, 13, 1, TypedValue.COMPLEX_UNIT_SP)
        setOnClickListener { handleMaterialProbe(activity, input, inputLayout, status, this) { revision } }
    }
    actions.addView(reset, LinearLayout.LayoutParams(-2, activity.colorDp(48)))
    actions.addView(test, LinearLayout.LayoutParams(0, activity.colorDp(48), 1f).apply {
        marginStart = activity.colorDp(8)
    })
    body.addView(actions, LinearLayout.LayoutParams(-1, activity.colorDp(48)).apply {
        topMargin = activity.colorDp(8)
    })

    val dialog = MaterialAlertDialogBuilder(activity)
        .setTitle("服务器连接")
        .setView(body)
        .setPositiveButton("保存", null)
        .setNegativeButton("取消", null)
        .create()
    dialog.setOnShowListener {
        dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).setOnClickListener { dialog.dismiss() }
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val raw = input.text?.toString().orEmpty()
            when {
                ServerConnection.isRetiredPreset(raw) -> inputLayout.error = "该地址已停用，请改用地址 A 或地址 B"
                ServerConnection.normalize(raw) == null ->
                    inputLayout.error = "请输入有效的 HTTP/HTTPS 根地址，不含账号、查询参数或片段"
                else -> {
                    onSave(ServerConnection.normalize(raw)!!)
                    dialog.dismiss()
                }
            }
        }
    }
    dialog.show()
}

private fun handleMaterialProbe(
    activity: Activity,
    input: TextInputEditText,
    inputLayout: TextInputLayout,
    status: TextView,
    test: com.google.android.material.button.MaterialButton,
    currentRevision: () -> Int,
) {
    val url = ServerConnection.normalize(input.text?.toString().orEmpty())
    if (url == null) {
        inputLayout.error = "请输入有效的 HTTP/HTTPS 地址"
        return
    }
    inputLayout.error = null
    val palette = materialSettingsPalette(activity)
    val testedRevision = currentRevision()
    test.isEnabled = false
    status.visibility = View.VISIBLE
    status.setTextColor(palette.onSurfaceVariant)
    status.text = "正在请求 API…"
    Thread({
        val result = ServerConnection.probe(url)
        activity.runOnUiThread {
            if (!test.isAttachedToWindow || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
            test.isEnabled = true
            if (currentRevision() == testedRevision) {
                status.visibility = View.VISIBLE
                status.text = if (result.available) "可用 · ${result.elapsedMs} ms（完整 HTTP 请求）"
                else "不可用 · ${result.message.take(160)}（耗时 ${result.elapsedMs} ms）"
                status.setTextColor(if (result.available) palette.success else palette.error)
            }
        }
    }, "BiliSponsorSkip-server-test").apply { isDaemon = true }.start()
}
