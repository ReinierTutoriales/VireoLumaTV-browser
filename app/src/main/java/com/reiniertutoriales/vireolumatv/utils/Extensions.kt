package com.reiniertutoriales.vireolumatv.utils

import android.view.animation.Animation

/** Runs [action] when the animation ends; start and repeat are ignored. */
fun Animation.onAnimationEnd(action: () -> Unit) {
    setAnimationListener(object : Animation.AnimationListener {
        override fun onAnimationStart(animation: Animation) = Unit
        override fun onAnimationEnd(animation: Animation) = action()
        override fun onAnimationRepeat(animation: Animation) = Unit
    })
}
