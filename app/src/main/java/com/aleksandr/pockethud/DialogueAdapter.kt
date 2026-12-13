package com.aleksandr.pockethud

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal object HudPalette {
    val Canvas = 0xFFF6F5F0.toInt()
    val Paper = 0xFFFFFFFF.toInt()
    val Cream = 0xFFFAF8F1.toInt()
    val NeutralTint = 0xFFEAEAE2.toInt()
    val Mint = 0xFFEFF7F2.toInt()
    val MintPill = 0xFFD8EDE1.toInt()
    val Border = 0xFFE3E5DC.toInt()
    val LiveBorder = 0xFF9BC5B0.toInt()
    val Divider = 0xFFEFECE2.toInt()
    val Ink = 0xFF133B33.toInt()
    val OrigInk = 0xFF46544E.toInt()
    val Muted = 0xFF5C6E66.toInt()
    val WarmMeta = 0xFF7D6A52.toInt()
    val Forest = 0xFF17564C.toInt()
    val SoftGreenBtn = 0xFFEDF3EF.toInt()
    val LiveDot = 0xFF1FA866.toInt()
    val StopRed = 0xFFC93B32.toInt()
    val ErrorTint = 0xFFFAEAE5.toInt()
    val OnDark = 0xFFFFFFFF.toInt()
    val WarnInk = 0xFF8A4826.toInt()
}

internal fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
internal fun Context.dpF(value: Float): Float = value * resources.displayMetrics.density

internal fun Context.roundedDrawable(
    bgColor: Int,
    strokeColor: Int = 0,
    strokeWidthDp: Int = 0,
    cornerRadiusDp: Float = 16f
): GradientDrawable = GradientDrawable().apply {
    shape = GradientDrawable.RECTANGLE
    cornerRadius = dpF(cornerRadiusDp)
    setColor(bgColor)
    if (strokeWidthDp > 0 && strokeColor != 0) {
        setStroke(dp(strokeWidthDp), strokeColor)
    }
}

internal class DialogueAdapter(
    private val context: Context
) : RecyclerView.Adapter<DialogueAdapter.TurnVH>() {

    private val items = mutableListOf<DialogueTurn>()
    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

    var screenMode: ScreenMode = ScreenMode.DIALOGUE
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = items[position].id

    override fun getItemCount(): Int = items.size

    fun replaceAll(turns: List<DialogueTurn>) {
        items.clear()
        items.addAll(turns)
        notifyDataSetChanged()
    }

    fun upsertTurn(turnIndex: Int, turn: DialogueTurn, isNew: Boolean) {
        if (isNew || turnIndex < 0 || turnIndex >= items.size) {
            val existingIdx = items.indexOfFirst { it.id == turn.id }
            if (existingIdx >= 0) {
                items[existingIdx] = turn
                notifyItemChanged(existingIdx)
            } else {
                items.add(turn)
                notifyItemInserted(items.size - 1)
                while (items.size > 200) {
                    items.removeAt(0)
                    notifyItemRemoved(0)
                }
            }
        } else {
            items[turnIndex] = turn
            notifyItemChanged(turnIndex)
        }
    }

    class TurnVH(
        val card: LinearLayout,
        val origSection: LinearLayout,
        val langTag: TextView,
        val timeOrLiveTag: TextView,
        val origText: TextView,
        val divider: View,
        val ruSection: LinearLayout,
        val ruText: TextView
    ) : RecyclerView.ViewHolder(card)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TurnVH {
        val ctx = parent.context
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            clipToOutline = true
            layoutParams = RecyclerView.LayoutParams(
                RecyclerView.LayoutParams.MATCH_PARENT,
                RecyclerView.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, 0, 0, ctx.dp(10))
            }
        }

        val origSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(HudPalette.Cream)
            setPadding(ctx.dp(14), ctx.dp(10), ctx.dp(14), ctx.dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val metaRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, ctx.dp(4)) }
        }

        val langTag = TextView(ctx).apply {
            text = "IT / EN · РЕЧЬ"
            textSize = 10f
            setTextColor(HudPalette.WarmMeta)
            setTypeface(null, Typeface.BOLD)
            letterSpacing = 0.04f
        }
        metaRow.addView(langTag)

        metaRow.addView(View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })

        val timeOrLiveTag = TextView(ctx).apply {
            textSize = 10f
            setTextColor(HudPalette.Muted)
            setPadding(ctx.dp(6), ctx.dp(2), ctx.dp(6), ctx.dp(2))
        }
        metaRow.addView(timeOrLiveTag)
        origSection.addView(metaRow)

        val origText = TextView(ctx).apply {
            textSize = 14.5f
            setTextColor(HudPalette.OrigInk)
            setLineSpacing(ctx.dpF(3f), 1.2f)
            setTextIsSelectable(true)
        }
        origSection.addView(origText)
        card.addView(origSection)

        val divider = View(ctx).apply {
            setBackgroundColor(HudPalette.Divider)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                ctx.dp(1)
            )
        }
        card.addView(divider)

        val ruSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(HudPalette.Paper)
            setPadding(ctx.dp(14), ctx.dp(10), ctx.dp(14), ctx.dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val ruText = TextView(ctx).apply {
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(HudPalette.Ink)
            setLineSpacing(ctx.dpF(4f), 1.24f)
            setTextIsSelectable(true)
        }
        ruSection.addView(ruText)
        card.addView(ruSection)

        return TurnVH(card, origSection, langTag, timeOrLiveTag, origText, divider, ruSection, ruText)
    }

    override fun onBindViewHolder(holder: TurnVH, position: Int) {
        val turn = items[position]
        val isLive = !turn.isFinalized
        val timeStr = timeFormat.format(Date(turn.timestamp))

        holder.card.background = context.roundedDrawable(
            bgColor = HudPalette.Paper,
            strokeColor = if (isLive) HudPalette.LiveBorder else HudPalette.Border,
            strokeWidthDp = 1,
            cornerRadiusDp = 18f
        )

        if (isLive) {
            holder.timeOrLiveTag.text = "● В эфире"
            holder.timeOrLiveTag.setTextColor(HudPalette.Forest)
            holder.timeOrLiveTag.setTypeface(null, Typeface.BOLD)
            holder.timeOrLiveTag.background = context.roundedDrawable(HudPalette.MintPill, cornerRadiusDp = 99f)
        } else {
            holder.timeOrLiveTag.text = timeStr
            holder.timeOrLiveTag.setTextColor(HudPalette.Muted)
            holder.timeOrLiveTag.setTypeface(null, Typeface.NORMAL)
            holder.timeOrLiveTag.background = null
        }

        val hasOrig = turn.italianText.isNotBlank()
        val hasRu = turn.russianText.isNotBlank()

        when (screenMode) {
            ScreenMode.DIALOGUE -> {
                holder.origSection.visibility = View.VISIBLE
                holder.divider.visibility = View.VISIBLE
                holder.ruSection.visibility = View.VISIBLE

                holder.origSection.setBackgroundColor(HudPalette.Cream)
                holder.ruSection.setBackgroundColor(if (isLive) HudPalette.Mint else HudPalette.Paper)
                holder.origText.textSize = 14.5f
                holder.origText.text = if (hasOrig) turn.italianText else "Слушаю речь..."
                holder.origText.setTextColor(if (hasOrig) HudPalette.OrigInk else HudPalette.Muted)

                holder.ruText.textSize = 17f
                holder.ruText.text = when {
                    hasRu -> turn.russianText
                    turn.isFinalized -> "Перевод не получен (шум / пауза)"
                    else -> "Перевод..."
                }
                holder.ruText.setTextColor(when {
                    hasRu -> HudPalette.Ink
                    turn.isFinalized -> HudPalette.WarnInk
                    else -> HudPalette.Muted
                })
            }

            ScreenMode.TRANSLATION -> {
                holder.origSection.visibility = View.GONE
                holder.divider.visibility = View.GONE
                holder.ruSection.visibility = View.VISIBLE

                holder.ruSection.setBackgroundColor(if (isLive) HudPalette.Mint else HudPalette.Paper)
                holder.ruText.textSize = 20f
                holder.ruText.text = when {
                    hasRu -> turn.russianText
                    turn.isFinalized -> "Перевод не получен"
                    else -> "Перевод..."
                }
                holder.ruText.setTextColor(when {
                    hasRu -> HudPalette.Ink
                    turn.isFinalized -> HudPalette.WarnInk
                    else -> HudPalette.Muted
                })
            }

            ScreenMode.ORIGINAL -> {
                holder.origSection.visibility = View.VISIBLE
                holder.divider.visibility = View.GONE
                holder.ruSection.visibility = View.GONE

                holder.origSection.setBackgroundColor(if (isLive) HudPalette.Mint else HudPalette.Paper)
                holder.origText.textSize = 19f
                holder.origText.text = if (hasOrig) turn.italianText else "Слушаю речь..."
                holder.origText.setTextColor(if (hasOrig) HudPalette.Ink else HudPalette.Muted)
            }
        }
    }
}
