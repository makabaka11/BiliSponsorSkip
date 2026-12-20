package com.retrsoft.bilisponsorskip

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.divider.MaterialDivider
import com.google.android.material.materialswitch.MaterialSwitch

internal data class MaterialSettingsPalette(
    val surface: Int,
    val onSurface: Int,
    val onSurfaceVariant: Int,
    val primary: Int,
    val onPrimary: Int,
    val surfaceVariant: Int,
    val outline: Int,
    val outlineVariant: Int,
    val error: Int,
    val success: Int,
    val dark: Boolean,
)

internal fun materialSettingsPalette(context: Context): MaterialSettingsPalette {
    fun color(attr: Int, fallback: Int): Int = MaterialColors.getColor(context, attr, fallback)
    val surface = color(com.google.android.material.R.attr.colorSurface, 0xFFFFFBFE.toInt())
    return MaterialSettingsPalette(
        surface = surface,
        onSurface = color(com.google.android.material.R.attr.colorOnSurface, 0xFF1C1B1F.toInt()),
        onSurfaceVariant = color(com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF49454F.toInt()),
        primary = color(com.google.android.material.R.attr.colorPrimary, 0xFF6750A4.toInt()),
        onPrimary = color(com.google.android.material.R.attr.colorOnPrimary, 0xFFFFFFFF.toInt()),
        surfaceVariant = color(com.google.android.material.R.attr.colorSurfaceVariant, 0xFFE7E0EC.toInt()),
        outline = color(com.google.android.material.R.attr.colorOutline, 0xFF79747E.toInt()),
        outlineVariant = color(com.google.android.material.R.attr.colorOutlineVariant, 0xFFCAC4D0.toInt()),
        error = color(com.google.android.material.R.attr.colorError, 0xFFB3261E.toInt()),
        success = if (isDarkColor(surface)) 0xFF81C784.toInt() else 0xFF2E7D32.toInt(),
        dark = isDarkColor(surface),
    )
}

internal fun MaterialSettingsPalette.statusColor(status: HookHealthStatus): Int = when (status) {
    HookHealthStatus.PASSED -> success
    HookHealthStatus.FAILED -> error
    HookHealthStatus.PENDING -> onSurfaceVariant
}

internal fun materialSectionHeader(context: Context, title: String): TextView = TextView(context).apply {
    text = title
    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
    setTextColor(materialSettingsPalette(context).primary)
    setTypeface(typeface, Typeface.BOLD)
    setPadding(context.colorDp(4), context.colorDp(18), context.colorDp(4), context.colorDp(8))
}

internal fun materialCard(context: Context, palette: MaterialSettingsPalette, clickable: Boolean = false): MaterialCardView =
    MaterialCardView(context).apply {
        radius = context.colorDp(16).toFloat()
        strokeWidth = context.colorDp(1)
        strokeColor = palette.outlineVariant
        cardElevation = 0f
        setCardBackgroundColor(palette.surface)
        isClickable = clickable
        isFocusable = clickable
        if (clickable) {
            isFocusableInTouchMode = false
            rippleColor = ColorStateList.valueOf((palette.primary and 0x00FFFFFF) or 0x33000000)
        }
    }

internal fun LinearLayout.addMaterialCard(view: View, bottomMarginDp: Int = 8) {
    addView(view, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = view.context.colorDp(bottomMarginDp) })
}

internal data class MaterialSettingRow(
    val card: MaterialCardView,
    val title: TextView,
    val summary: TextView,
)

internal data class MaterialToggleRow(
    val card: MaterialCardView,
    val switch: MaterialSwitch,
)

internal fun materialSettingRow(
    context: Context,
    title: String,
    summary: String,
    palette: MaterialSettingsPalette = materialSettingsPalette(context),
    showChevron: Boolean = true,
): MaterialSettingRow {
    val card = materialCard(context, palette, clickable = true)
    val content = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.colorDp(16), context.colorDp(14), context.colorDp(16), context.colorDp(14))
    }
    val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val titleView = TextView(context).apply {
        text = title
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium)
        setTextColor(palette.onSurface)
    }
    val summaryView = TextView(context).apply {
        text = summary
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
        setTextColor(palette.onSurfaceVariant)
        setPadding(0, context.colorDp(3), 0, 0)
    }
    texts.addView(titleView)
    texts.addView(summaryView)
    content.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
    if (showChevron) {
        content.addView(TextView(context).apply {
            text = "›"
            textSize = 22f
            setTextColor(palette.onSurfaceVariant)
            setPadding(context.colorDp(10), 0, 0, 0)
        })
    }
    card.addView(content)
    return MaterialSettingRow(card, titleView, summaryView)
}

internal fun materialToggleRow(
    context: Context,
    title: String,
    summary: String,
    checked: Boolean,
    palette: MaterialSettingsPalette = materialSettingsPalette(context),
    onCheckedChange: (Boolean) -> Unit,
): MaterialToggleRow {
    val card = materialCard(context, palette, clickable = true)
    val content = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.colorDp(16), context.colorDp(10), context.colorDp(12), context.colorDp(10))
    }
    val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    texts.addView(TextView(context).apply {
        text = title
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium)
        setTextColor(palette.onSurface)
    })
    texts.addView(TextView(context).apply {
        text = summary
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
        setTextColor(palette.onSurfaceVariant)
        setPadding(0, context.colorDp(3), context.colorDp(6), 0)
    })
    val toggle = MaterialSwitch(context).apply {
        isChecked = checked
        gravity = Gravity.CENTER_VERTICAL
        contentDescription = title
        setOnCheckedChangeListener { _, value -> onCheckedChange(value) }
    }
    content.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
    content.addView(toggle)
    card.setOnClickListener { toggle.toggle() }
    card.addView(content)
    return MaterialToggleRow(card, toggle)
}

internal fun materialOutlinedButton(context: Context, text: String): MaterialButton =
    MaterialButton(
        context,
        null,
        com.google.android.material.R.attr.materialButtonOutlinedStyle,
    ).apply {
        this.text = text
        isAllCaps = false
        minHeight = context.colorDp(48)
    }

internal fun materialFilledButton(context: Context, text: String): MaterialButton =
    MaterialButton(
        context,
        null,
        com.google.android.material.R.attr.materialButtonStyle,
    ).apply {
        this.text = text
        isAllCaps = false
        minHeight = context.colorDp(48)
    }

internal fun showMaterialHookHealthDialog(context: Context, overview: HookHealthOverview) {
    val palette = materialSettingsPalette(context)
    val body = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.colorDp(20), context.colorDp(4), context.colorDp(20), context.colorDp(12))
    }
    if (!overview.hasData) {
        body.addView(TextView(context).apply {
            text = "暂无客户端上报 Hook 状态。\n\n请确认已在 LSPosed 中启用本模块并勾选对应 B 站客户端，然后强制停止并重新打开客户端。状态会自动上报到这里。"
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyLarge)
            setTextColor(palette.onSurfaceVariant)
        })
    } else {
        overview.snapshots.forEachIndexed { hostIndex, snapshot ->
            if (hostIndex > 0) {
                body.addView(MaterialDivider(context), LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = context.colorDp(18)
                    bottomMargin = context.colorDp(4)
                })
            }
            body.addView(TextView(context).apply {
                text = "${hostDisplayName(snapshot.hostPackage)} ${snapshot.hostVersionName}"
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleLarge)
                setTextColor(palette.onSurface)
            })
            body.addView(TextView(context).apply {
                text = "${snapshot.percent}% · ${snapshot.passed}/${snapshot.total} 项通过" +
                    when {
                        snapshot.fullyHealthy -> " · 全部功能正常"
                        snapshot.pending > 0 -> " · ${snapshot.pending} 项检查中"
                        else -> " · ${snapshot.failed} 项失败"
                    }
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium)
                setTextColor(if (snapshot.fullyHealthy) palette.primary else palette.error)
                setPadding(0, context.colorDp(4), 0, context.colorDp(10))
            })
            HookHealthGroup.entries.forEach { group ->
                val items = snapshot.itemsIn(group)
                if (items.isEmpty()) return@forEach
                val groupCard = materialCard(context, palette)
                val groupContent = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                groupContent.addView(TextView(context).apply {
                    text = group.title
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
                    setTextColor(palette.primary)
                    setTypeface(typeface, Typeface.BOLD)
                    setPadding(context.colorDp(16), context.colorDp(12), context.colorDp(16), context.colorDp(4))
                })
                items.forEachIndexed { index, item ->
                    if (index > 0) {
                        groupContent.addView(MaterialDivider(context), LinearLayout.LayoutParams(-1, -2).apply {
                            leftMargin = context.colorDp(16)
                            rightMargin = context.colorDp(16)
                        })
                    }
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(context.colorDp(16), context.colorDp(10), context.colorDp(12), context.colorDp(10))
                    }
                    val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                    texts.addView(TextView(context).apply {
                        text = item.definition.title
                        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyLarge)
                        setTextColor(palette.onSurface)
                    })
                    texts.addView(TextView(context).apply {
                        text = item.definition.description
                        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                        setTextColor(palette.onSurfaceVariant)
                        setPadding(0, context.colorDp(2), 0, 0)
                    })
                    if (item.status == HookHealthStatus.FAILED && !item.detail.isNullOrBlank()) {
                        texts.addView(TextView(context).apply {
                            text = item.detail
                            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                            setTextColor(palette.error)
                            setPadding(0, context.colorDp(3), 0, 0)
                        })
                    }
                    row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
                    row.addView(TextView(context).apply {
                        text = item.status.symbol
                        textSize = 24f
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(palette.statusColor(item.status))
                        gravity = Gravity.CENTER
                        contentDescription = item.status.label
                        minWidth = context.colorDp(40)
                        gravity = Gravity.END or Gravity.CENTER_VERTICAL
                    })
                    groupContent.addView(row)
                }
                groupCard.addView(groupContent)
                body.addMaterialCard(groupCard, 8)
            }
        }
        body.addView(TextView(context).apply {
            text = "仅统计 Hook 与播放器接口的真实安装结果，100% 代表原则上功能全部正常。"
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
            setTextColor(palette.onSurfaceVariant)
            setPadding(context.colorDp(4), context.colorDp(4), context.colorDp(4), 0)
        })
    }
    MaterialAlertDialogBuilder(context)
        .setTitle("Hook 率统计")
        .setView(ScrollView(context).apply { addView(body) })
        .setPositiveButton("关闭", null)
        .show()
}
