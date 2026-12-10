package com.alk.simswitch

import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/** Set text without hint animation so the floating label doesn't overlap the value. */
fun TextInputLayout.setTextInstantly(value: CharSequence?) {
    val edit = editText ?: return
    val wasAnimated = isHintAnimationEnabled
    isHintAnimationEnabled = false
    edit.setText(value)
    // Force hint into the floated state when there is content.
    if (!value.isNullOrEmpty()) {
        isHintEnabled = true
        edit.setSelection(edit.text?.length ?: 0)
    }
    isHintAnimationEnabled = wasAnimated
}

fun TextInputEditText.setTextInstantly(layout: TextInputLayout, value: CharSequence?) {
    layout.setTextInstantly(value)
}
