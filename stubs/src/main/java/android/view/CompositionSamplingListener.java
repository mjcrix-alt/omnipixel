package android.view;

import android.graphics.Rect;
import java.util.concurrent.Executor;

/**
 * Stub of the hidden {@code android.view.CompositionSamplingListener} (SurfaceFlinger region
 * sampling, used by SystemUI for the navigation handle's luminance). Signatures checked against
 * the Android 17 QPR3 Beta 4 framework.jar. Compile-only: the real class is used at runtime.
 */
public abstract class CompositionSamplingListener {
    public CompositionSamplingListener(Executor executor) { throw new RuntimeException("Stub"); }

    public void destroy() { throw new RuntimeException("Stub"); }

    /** Median luma (0..1) of the sampling area, composited from the layers below the stop layer. */
    public abstract void onSampleCollected(float medianLuma);

    public static void register(CompositionSamplingListener listener, int displayId,
            SurfaceControl stopLayer, Rect samplingArea) { throw new RuntimeException("Stub"); }

    public static void unregister(CompositionSamplingListener listener) { throw new RuntimeException("Stub"); }
}
