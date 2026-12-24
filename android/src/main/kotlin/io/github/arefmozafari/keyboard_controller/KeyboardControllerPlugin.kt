package io.github.arefmozafari.keyboard_controller

import android.app.Activity
import android.graphics.Insets
import android.os.Build
import android.os.CancellationSignal
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import android.view.WindowInsetsAnimationControlListener
import android.view.WindowInsetsAnimationController
import android.view.animation.LinearInterpolator
import androidx.annotation.RequiresApi
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.MethodChannel.MethodCallHandler
import io.flutter.plugin.common.MethodChannel.Result
import kotlin.math.roundToInt

/**
 * Drives the Android keyboard for interactive dismiss and reports where it is heading.
 *
 * Position during a drag comes from Dart, which asks for each inset; the engine already reflects
 * controlled insets in `viewInsets`. Target heights come from a 0×0 view's insets listeners, so
 * the FlutterView's own are never replaced.
 */
class KeyboardControllerPlugin : FlutterPlugin, MethodCallHandler, ActivityAware {
    private lateinit var channel: MethodChannel
    private var activity: Activity? = null
    private var tracker: View? = null
    private var controller: WindowInsetsAnimationController? = null
    private var controlPending = false

    // Pixels between the content's bottom and the window's: controller insets count from the window, Flutter's from
    // the content, so they differ when the app does not draw behind the navigation bar.
    private var controlledInsetOffset = 0

    // The last target sent to Dart, in pixels.
    private var reportedHeight = 0

    private val density: Float
        get() = activity?.resources?.displayMetrics?.density ?: 1f

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel = MethodChannel(binding.binaryMessenger, "keyboard_controller")
        channel.setMethodCallHandler(this)
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel.setMethodCallHandler(null)
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        activity = binding.activity
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) attachTracker(binding.activity)
    }

    override fun onDetachedFromActivity() {
        detachTracker()
        // A drag interrupted by detach must not leave the keyboard half open.
        val finishing = controller
        controller = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) finishing?.finish(true)
        activity = null
    }

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) =
        onAttachedToActivity(binding)

    override fun onDetachedFromActivityForConfigChanges() = onDetachedFromActivity()

    /**
     * How far the controlled keyboard is from open (0) to closed (1) at [pixels] above the content's bottom.
     *
     * Flutter 3.52 and later place `viewInsets` by this fraction, not by the inset.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun closedFraction(controller: WindowInsetsAnimationController, pixels: Int): Float {
        val open = controller.shownStateInsets.bottom - controlledInsetOffset
        return if (open > 0) (1f - pixels.toFloat() / open).coerceIn(0f, 1f) else 0f
    }

    override fun onMethodCall(call: MethodCall, result: Result) {
        when (call.method) {
            // Inset control, and so interactive dismiss, needs API 30.
            "install" -> result.success(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            // iOS only: on Android dismiss regions are tracked in Dart.
            "setRegion", "removeRegion" -> result.success(null)
            "startControl" -> startControl(result)
            "setControlledInset" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val height = call.argument<Number>("height")?.toFloat() ?: 0f
                    val pixels = (height * density).roundToInt()
                    controller?.let {
                        it.setInsetsAndAlpha(
                            Insets.of(0, 0, 0, if (pixels > 0) pixels + controlledInsetOffset else 0),
                            1f,
                            closedFraction(it, pixels),
                        )
                    }
                }
                result.success(null)
            }
            "finishControl" -> {
                // Cleared before finishing, so onFinished can tell this release from the system
                // taking control back.
                val finishing = controller
                controller = null
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    finishing?.finish(call.argument<Boolean>("show") ?: true)
                }
                result.success(null)
            }
            else -> result.notImplemented()
        }
    }

    private fun startControl(result: Result) {
        val window = activity?.window
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || window == null || controlPending) {
            result.success(null)
            return
        }
        controlPending = true
        var replied = false
        window.insetsController?.controlWindowInsetsAnimation(
            WindowInsets.Type.ime(),
            -1,
            LinearInterpolator(),
            CancellationSignal(),
            object : WindowInsetsAnimationControlListener {
                override fun onReady(animationController: WindowInsetsAnimationController, types: Int) {
                    controller = animationController
                    controlPending = false
                    val shown = animationController.shownStateInsets.bottom
                    controlledInsetOffset = contentGapToWindowBottom()
                    if (!replied) {
                        replied = true
                        result.success((shown - controlledInsetOffset) / density.toDouble())
                    }
                }

                override fun onFinished(animationController: WindowInsetsAnimationController) {
                    // Still ours means Dart never released it: the system took it back.
                    if (controller == animationController) {
                        controller = null
                        channel.invokeMethod("controlEnded", null)
                    }
                }

                override fun onCancelled(animationController: WindowInsetsAnimationController?) {
                    controller = null
                    controlPending = false
                    if (!replied) {
                        replied = true
                        result.success(null)
                    } else {
                        // Cancelled after Dart started dragging, for example when focus moved.
                        channel.invokeMethod("controlEnded", null)
                    }
                }
            },
        ) ?: run {
            controlPending = false
            result.success(null)
        }
    }

    private fun contentGapToWindowBottom(): Int {
        val window = activity?.window ?: return 0
        val content = window.findViewById<View>(android.R.id.content) ?: return 0
        val location = IntArray(2)
        content.getLocationInWindow(location)
        return (window.decorView.height - (location[1] + content.height)).coerceAtLeast(0)
    }

    /** Returns the height the keyboard rests at in pixels above the content's bottom, or 0 when hidden. */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun restingKeyboardHeight(view: View): Int {
        val insets = view.rootWindowInsets ?: return 0
        if (!insets.isVisible(WindowInsets.Type.ime())) return 0
        // Root insets count from the window's bottom too.
        return (insets.getInsets(WindowInsets.Type.ime()).bottom - contentGapToWindowBottom()).coerceAtLeast(0)
    }

    private fun reportTarget(height: Int, durationMs: Long) {
        reportedHeight = height
        channel.invokeMethod(
            "keyboardWillChange",
            mapOf("height" to height / density.toDouble(), "durationMs" to durationMs),
        )
    }

    /** Reports an open keyboard that changed height in place, which starts no insets animation. */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun reportUnanimatedChange(view: View) {
        if (controller != null || controlPending || reportedHeight == 0) return
        val height = restingKeyboardHeight(view)
        // Hiding is always left to the animation: a controlled finish passes through a stray 0.
        if (height > 0 && height != reportedHeight) reportTarget(height, 0)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun attachTracker(activity: Activity) {
        detachTracker()
        // Not the content view: FlutterActivity calls setContentView after plugins attach, which empties it.
        val decor = activity.window.decorView as? ViewGroup ?: return
        val view = View(activity)
        view.setWindowInsetsAnimationCallback(
            object : WindowInsetsAnimation.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                override fun onProgress(
                    insets: WindowInsets,
                    runningAnimations: MutableList<WindowInsetsAnimation>,
                ): WindowInsets = insets

                override fun onStart(
                    animation: WindowInsetsAnimation,
                    bounds: WindowInsetsAnimation.Bounds,
                ): WindowInsetsAnimation.Bounds {
                    val isIme = animation.typeMask and WindowInsets.Type.ime() != 0
                    // A controlled animation is driven from Dart, which already knows its target.
                    if (isIme && controller == null && !controlPending) {
                        // In onStart the root insets already hold the animation's end state.
                        reportTarget(restingKeyboardHeight(view), animation.durationMillis)
                    }
                    return bounds
                }
            },
        )
        view.setOnApplyWindowInsetsListener { _, insets ->
            // Posted, because the content is laid out for the new insets only after they are dispatched.
            view.post { reportUnanimatedChange(view) }
            insets
        }
        decor.addView(view, ViewGroup.LayoutParams(0, 0))
        tracker = view
    }

    private fun detachTracker() {
        val view = tracker ?: return
        (view.parent as? ViewGroup)?.removeView(view)
        tracker = null
        reportedHeight = 0
    }
}
