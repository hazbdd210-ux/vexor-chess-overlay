package com.vexor.chessoverlay

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

object ScreenCapture {

    data class Result(val bitmap: Bitmap?, val error: String?)

    fun capture(service: AccessibilityService, timeoutMs: Long = 2000): Result {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return Result(null, "Screen capture needs Android 11+")
        }
        val ref = AtomicReference<Result>(Result(null, "timeout"))
        val latch = CountDownLatch(1)
        try {
            service.takeScreenshot(0, service.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                    try {
                        val hw = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                        if (hw == null) {
                            ref.set(Result(null, "wrapHardwareBuffer returned null"))
                        } else {
                            // copy to software bitmap for pixel access
                            val soft = hw.copy(Bitmap.Config.ARGB_8888, false)
                            hw.recycle()
                            screenshot.hardwareBuffer.close()
                            ref.set(Result(soft, null))
                        }
                    } catch (e: Exception) {
                        ref.set(Result(null, "screenshot decode: ${e.message}"))
                    } finally {
                        latch.countDown()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    ref.set(Result(null, "takeScreenshot failed: $errorCode"))
                    latch.countDown()
                }
            })
        } catch (e: Exception) {
            return Result(null, "takeScreenshot exception: ${e.message}")
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return ref.get()
    }
}
