package com.bettercast.receiver.video

import android.hardware.HardwareBuffer
import android.os.Build

/**
 * Whether this device can present video through front-buffer layers.
 *
 * Needs API 33 for the usage constants used here, plus a GPU/display combination that
 * accepts RGBA_8888 buffers flagged [HardwareBuffer.USAGE_FRONT_BUFFER]. Where this is
 * false the receiver has to use the plain SurfaceView path and there is no choice to
 * offer, so the display-mode setting is hidden entirely.
 */
fun frontBufferSupported(): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
    val usage = HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or
        HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or
        HardwareBuffer.USAGE_FRONT_BUFFER
    return HardwareBuffer.isSupported(
        16, 16, HardwareBuffer.RGBA_8888, 1, usage
    )
}
