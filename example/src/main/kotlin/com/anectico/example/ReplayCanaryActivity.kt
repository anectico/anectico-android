@file:OptIn(com.anectico.sdk.ExperimentalReplayApi::class)

package com.anectico.example

import android.app.Activity
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.anectico.sdk.Anectico
import com.anectico.sdk.ReplayViewObservation
import com.anectico.sdk.ReplayViewTreatment

class ReplayCanaryActivity : Activity() {
    lateinit var content: LinearLayout
        private set
    lateinit var editor: EditText
        private set
    lateinit var secure: EditText
        private set
    lateinit var action: Button
        private set
    lateinit var scroll: ScrollView
        private set
    private var observation: ReplayViewObservation? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        editor =
            EditText(this).apply {
                setText("EDITABLE_CANARY_731")
                contentDescription = "ACCESSIBILITY_CANARY_731"
            }
        secure =
            EditText(this).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setText("SECURE_CANARY_731")
            }
        action = Button(this).apply { text = "BUTTON_TEXT_CANARY_731" }
        val masked =
            LinearLayout(this).apply {
                addView(
                    TextView(this@ReplayCanaryActivity).apply {
                        text =
                            "MASKED_CANARY_731"
                    },
                )
            }
        val blocked =
            LinearLayout(this).apply {
                addView(
                    TextView(this@ReplayCanaryActivity).apply {
                        text =
                            "BLOCKED_CANARY_731"
                    },
                )
            }
        val image = ImageView(this).apply { contentDescription = "https://IMAGE_CANARY_731.invalid/" }
        listOf(editor, secure, action, masked, blocked, image, object : View(this) {}).forEach {
            content.addView(it, LinearLayout.LayoutParams(600, 120))
        }
        scroll =
            ScrollView(this).apply {
                addView(View(this@ReplayCanaryActivity), LinearLayout.LayoutParams(300, 1600))
            }
        content.addView(scroll, LinearLayout.LayoutParams(600, 120))
        setContentView(ScrollView(this).apply { addView(content) })
        Anectico.replay?.let { replay ->
            replay.configureReplayView(masked, "masked", ReplayViewTreatment.MASK)
            replay.configureReplayView(blocked, "blocked", ReplayViewTreatment.BLOCK)
            replay.configureReplayView(action, "continue", actionLabelKey = "checkout.continue")
            action.setOnClickListener { replay.recordReplayTap(action) }
            editor.addTextChangedListener(
                object : TextWatcher {
                    override fun beforeTextChanged(
                        s: CharSequence?,
                        start: Int,
                        count: Int,
                        after: Int,
                    ) = Unit

                    override fun onTextChanged(
                        s: CharSequence?,
                        start: Int,
                        before: Int,
                        count: Int,
                    ) {
                        replay.recordReplayInputChange(editor)
                    }

                    override fun afterTextChanged(s: Editable?) = Unit
                },
            )
            scroll.viewTreeObserver.addOnScrollChangedListener { replay.recordReplayScroll(scroll) }
        }
    }

    fun observeConsentedContent() {
        observation?.close()
        observation = Anectico.replay?.observeReplayView(findViewById(android.R.id.content), "native_replay_canary")
    }

    override fun onPause() {
        observation?.close()
        observation = null
        super.onPause()
    }
}
