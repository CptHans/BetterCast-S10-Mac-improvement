package com.bettercast.receiver.ui

import android.content.Context
import android.content.pm.ActivityInfo

/**
 * Orientation for the screens shown while nothing is streaming.
 *
 * On a phone the setup text and QR read best upright, so those screens stay portrait.
 * A tablet is usually docked or held in landscape next to the Mac, and forcing it
 * upright just to show a waiting screen made the receiver impossible to use sideways,
 * so tablets follow the device (and the user's rotation lock) instead.
 */
fun idleOrientation(context: Context): Int =
    if (context.resources.configuration.smallestScreenWidthDp >= 600) {
        ActivityInfo.SCREEN_ORIENTATION_FULL_USER
    } else {
        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }
