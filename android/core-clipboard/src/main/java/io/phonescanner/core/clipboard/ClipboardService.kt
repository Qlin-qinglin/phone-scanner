package io.phonescanner.core.clipboard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Verbatim Android ClipboardManager wrapper (never reads existing clipboard, never modifies
 * case/spaces/leading zeros, never blocks main thread).
 */
class ClipboardService(private val context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    fun copyVerbatim(rawText: String): Result<Unit> {
        return try {
            val clip = ClipData.newPlainText("PhoneScanner", rawText)
            if (Looper.myLooper() == Looper.getMainLooper()) {
                clipboard.setPrimaryClip(clip)
            } else {
                val latch = CountDownLatch(1)
                var err: Throwable? = null
                mainHandler.post {
                    try {
                        clipboard.setPrimaryClip(clip)
                    } catch (t: Throwable) {
                        err = t
                    } finally {
                        latch.countDown()
                    }
                }
                latch.await(1000, TimeUnit.MILLISECONDS)
                err?.let { return Result.failure(it) }
            }
            Log.i(TAG, "COPIED_TO_CLIPBOARD len=${rawText.length}")
            Result.success(Unit)
        } catch (t: Throwable) {
            Log.e(TAG, "Clipboard copy failed", t)
            Result.failure(t)
        }
    }

    fun triggerFeedback(vibrate: Boolean, sound: Boolean) {
        if (vibrate) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                    vm.defaultVibrator.vibrate(VibrationEffect.createOneShot(45, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    val v = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                    v.vibrate(VibrationEffect.createOneShot(45, VibrationEffect.DEFAULT_AMPLITUDE))
                }
            } catch (_: Throwable) {
            }
        }
        if (sound) {
            try {
                val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)
                tone.startTone(ToneGenerator.TONE_PROP_BEEP, 80)
                mainHandler.postDelayed({ tone.release() }, 150)
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private const val TAG = "PhoneScannerClipboard"
    }
}
