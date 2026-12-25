package com.braycep.mhyscanner

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView

object Ui {
    val background = Color.rgb(16, 16, 20)
    val card = Color.rgb(28, 28, 34)
    val cardStroke = Color.rgb(52, 52, 62)
    val textColor = Color.rgb(238, 238, 242)
    val muted = Color.rgb(165, 165, 178)
    val accent = Color.rgb(99, 226, 183)
    val accentDark = Color.rgb(20, 80, 64)
    val warning = Color.rgb(245, 166, 35)
    val danger = Color.rgb(255, 107, 107)

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    fun rounded(color: Int, radiusDp: Int, context: Context, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = dp(context, radiusDp).toFloat()
            if (stroke != null) setStroke(dp(context, 1), stroke)
        }

    fun textView(
        context: Context,
        textValue: String,
        sizeSp: Float = 15f,
        color: Int = textColor,
        bold: Boolean = false
    ): TextView = TextView(context).apply {
        text = textValue
        textSize = sizeSp
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setLineSpacing(0f, 1.15f)
    }

    fun button(
        context: Context,
        textValue: String,
        primary: Boolean = false,
        dangerButton: Boolean = false,
        onClick: () -> Unit
    ): Button = Button(context).apply {
        text = textValue
        isAllCaps = false
        textSize = 14f
        setTextColor(
            when {
                primary -> Color.rgb(8, 35, 27)
                dangerButton -> danger
                else -> textColor
            }
        )
        background = rounded(
            when {
                primary -> accent
                dangerButton -> Color.rgb(52, 28, 32)
                else -> Color.rgb(42, 42, 50)
            },
            10,
            context,
            if (primary) null else cardStroke
        )
        minHeight = dp(context, 44)
        setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 8))
        setOnClickListener { onClick() }
    }

    fun editText(
        context: Context,
        hintValue: String,
        value: String = "",
        password: Boolean = false,
        multiline: Boolean = false,
        numeric: Boolean = false
    ): EditText = EditText(context).apply {
        hint = hintValue
        setText(value)
        setTextColor(textColor)
        setHintTextColor(muted)
        textSize = 15f
        background = rounded(Color.rgb(20, 20, 25), 10, context, cardStroke)
        setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
        inputType = when {
            password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            numeric -> InputType.TYPE_CLASS_NUMBER
            multiline -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            else -> InputType.TYPE_CLASS_TEXT
        }
        if (multiline) {
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
        } else {
            isSingleLine = true
        }
    }

    fun cardLayout(context: Context, title: String? = null): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(card, 14, context, cardStroke)
            setPadding(dp(context, 16), dp(context, 14), dp(context, 16), dp(context, 14))
            if (title != null) {
                addView(textView(context, title, 17f, textColor, true))
                addSpace(context, 10)
            }
        }

    fun LinearLayout.addSpace(context: Context, heightDp: Int) {
        addView(View(context), LinearLayout.LayoutParams(1, dp(context, heightDp)))
    }

    fun row(context: Context): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    fun switchRow(
        context: Context,
        label: String,
        description: String,
        checked: Boolean,
        onChanged: (Boolean) -> Unit
    ): View {
        val layout = row(context).apply {
            background = rounded(Color.rgb(22, 22, 28), 10, context, cardStroke)
            setPadding(dp(context, 12), dp(context, 8), dp(context, 8), dp(context, 8))
        }
        val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(textView(context, label, 15f, textColor, true))
        if (description.isNotBlank()) {
            texts.addView(textView(context, description, 12.5f, muted))
        }
        layout.addView(
            texts,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        val switch = Switch(context).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, value -> onChanged(value) }
        }
        layout.addView(switch)
        return layout
    }

    fun Activity.toast(message: String) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
    }
}
